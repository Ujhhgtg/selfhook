#include <alloca.h>
#include <android/log.h>
#include <jni.h>
#include <lsplant.hpp>
#include <parallel_hashmap/phmap.h>
#include <sys/mman.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <exception>
#include <functional>
#include <limits>
#include <map>
#include <memory>
#include <shared_mutex>
#include <string>
#include <string_view>
#include <vector>

using ArtSymbolResolver = void *(*)(const char *, std::size_t, bool);
using InlineHook = void *(*)(void *, void *);
using InlineUnhook = bool (*)(void *);

namespace {

constexpr const char *kLogTag = "SelfHook";

struct JniMonitor {
    JNIEnv *env;
    jobject obj;
    bool locked;

    JniMonitor(JNIEnv *env, jobject obj) noexcept
        : env(env), obj(obj), locked(obj != nullptr && env->MonitorEnter(obj) == JNI_OK) {}

    ~JniMonitor() {
        if (locked) {
            env->MonitorExit(obj);
        }
    }

    JniMonitor(const JniMonitor &) = delete;
    JniMonitor &operator=(const JniMonitor &) = delete;
};

struct HookItem {
    std::multimap<jint, jobject, std::greater<>> callbacks;

private:
    std::atomic<jobject> backup{nullptr};
    static_assert(decltype(backup)::is_always_lock_free);
    inline static jobject const kFailed =
        reinterpret_cast<jobject>(std::numeric_limits<uintptr_t>::max());

public:
    jobject GetBackup() {
        backup.wait(nullptr, std::memory_order_acquire);
        jobject bk = backup.load(std::memory_order_relaxed);
        return bk != kFailed ? bk : nullptr;
    }

    void SetBackup(jobject new_backup) {
        jobject expected = nullptr;
        backup.compare_exchange_strong(expected, new_backup ? new_backup : kFailed,
                                       std::memory_order_acq_rel, std::memory_order_relaxed);
        backup.notify_all();
    }
};

template <class K, class V, class Hash = phmap::priv::hash_default_hash<K>,
          class Eq = phmap::priv::hash_default_eq<K>,
          class Alloc = phmap::priv::Allocator<phmap::priv::Pair<const K, V>>, size_t N = 4>
using SharedHashMap = phmap::parallel_flat_hash_map<K, V, Hash, Eq, Alloc, N, std::shared_mutex>;

SharedHashMap<jmethodID, std::unique_ptr<HookItem>> g_hooked_methods;
std::atomic<bool> g_initialized{false};
jclass g_cls_method = nullptr;
jmethodID g_method_invoke = nullptr;
jfieldID g_exec_art_method = nullptr;
jfieldID g_exec_access_flags = nullptr;
jfieldID g_exec_declaring_class = nullptr;
jfieldID g_exec_declaring_class_overridden = nullptr;
jfieldID g_exec_dex_method_index = nullptr;

struct PrimitiveWrapper {
    char shorty;
    jclass clazz;
    jmethodID unbox;
    jmethodID box;
};

constexpr size_t kWrapperCount = 8;

struct WrapperTable {
    PrimitiveWrapper entries[kWrapperCount];

    explicit WrapperTable(JNIEnv *env) {
        static constexpr struct {
            char shorty;
            const char *name;
            const char *accessor;
            const char *accessor_signature;
            const char *box_signature;
        } kSpecs[kWrapperCount] = {
            {'I', "java/lang/Integer", "intValue", "()I", "(I)Ljava/lang/Integer;"},
            {'Z', "java/lang/Boolean", "booleanValue", "()Z", "(Z)Ljava/lang/Boolean;"},
            {'J', "java/lang/Long", "longValue", "()J", "(J)Ljava/lang/Long;"},
            {'D', "java/lang/Double", "doubleValue", "()D", "(D)Ljava/lang/Double;"},
            {'F', "java/lang/Float", "floatValue", "()F", "(F)Ljava/lang/Float;"},
            {'C', "java/lang/Character", "charValue", "()C", "(C)Ljava/lang/Character;"},
            {'B', "java/lang/Byte", "byteValue", "()B", "(B)Ljava/lang/Byte;"},
            {'S', "java/lang/Short", "shortValue", "()S", "(S)Ljava/lang/Short;"},
        };

        for (size_t i = 0; i < kWrapperCount; ++i) {
            jclass local = env->FindClass(kSpecs[i].name);
            entries[i].shorty = kSpecs[i].shorty;
            entries[i].clazz = static_cast<jclass>(env->NewGlobalRef(local));
            entries[i].unbox =
                env->GetMethodID(local, kSpecs[i].accessor, kSpecs[i].accessor_signature);
            entries[i].box = env->GetStaticMethodID(local, "valueOf", kSpecs[i].box_signature);
            env->DeleteLocalRef(local);
        }
    }
};

const WrapperTable &Wrappers(JNIEnv *env) {
    static const WrapperTable table(env);
    return table;
}

const PrimitiveWrapper *WrapperOf(JNIEnv *env, jobject value) {
    jclass value_class = env->GetObjectClass(value);
    const PrimitiveWrapper *found = nullptr;
    for (const auto &entry : Wrappers(env).entries) {
        if (env->IsSameObject(value_class, entry.clazz) == JNI_TRUE) {
            found = &entry;
            break;
        }
    }
    env->DeleteLocalRef(value_class);
    return found;
}

const PrimitiveWrapper *WrapperFor(JNIEnv *env, char shorty) {
    for (const auto &entry : Wrappers(env).entries) {
        if (entry.shorty == shorty) return &entry;
    }
    return nullptr;
}

std::string PrettyName(JNIEnv *env, jclass cls) {
    static jclass cls_class =
        static_cast<jclass>(env->NewGlobalRef(env->FindClass("java/lang/Class")));
    static jmethodID const get_type_name =
        env->GetMethodID(cls_class, "getTypeName", "()Ljava/lang/String;");

    auto name = static_cast<jstring>(env->CallObjectMethod(cls, get_type_name));
    if (name == nullptr) {
        env->ExceptionClear();
        return "?";
    }
    std::string result = "?";
    if (const char *chars = env->GetStringUTFChars(name, nullptr); chars != nullptr) {
        result = chars;
        env->ReleaseStringUTFChars(name, chars);
    } else {
        env->ExceptionClear();
    }
    env->DeleteLocalRef(name);
    return result;
}

constexpr bool Widens(char from, char to) {
    if (from == to) return true;
    switch (from) {
    case 'B':
        return to == 'S' || to == 'I' || to == 'J' || to == 'F' || to == 'D';
    case 'S':
    case 'C':
        return to == 'I' || to == 'J' || to == 'F' || to == 'D';
    case 'I':
        return to == 'J' || to == 'F' || to == 'D';
    case 'J':
        return to == 'F' || to == 'D';
    case 'F':
        return to == 'D';
    default:
        return false;
    }
}

void StoreWidened(JNIEnv *env, const PrimitiveWrapper &from, char to, jobject value, jvalue &out) {
    if (from.shorty == 'Z') {
        out.z = env->CallBooleanMethod(value, from.unbox);
        return;
    }

    jlong integral = 0;
    jdouble floating = 0;
    switch (from.shorty) {
    case 'B':
        integral = env->CallByteMethod(value, from.unbox);
        break;
    case 'C':
        integral = env->CallCharMethod(value, from.unbox);
        break;
    case 'S':
        integral = env->CallShortMethod(value, from.unbox);
        break;
    case 'I':
        integral = env->CallIntMethod(value, from.unbox);
        break;
    case 'J':
        integral = env->CallLongMethod(value, from.unbox);
        break;
    case 'F':
        floating = env->CallFloatMethod(value, from.unbox);
        break;
    default:
        floating = env->CallDoubleMethod(value, from.unbox);
        break;
    }

    const bool from_floating = from.shorty == 'F' || from.shorty == 'D';
    switch (to) {
    case 'B':
        out.b = static_cast<jbyte>(integral);
        break;
    case 'C':
        out.c = static_cast<jchar>(integral);
        break;
    case 'S':
        out.s = static_cast<jshort>(integral);
        break;
    case 'I':
        out.i = static_cast<jint>(integral);
        break;
    case 'J':
        out.j = integral;
        break;
    case 'F':
        out.f = from_floating ? static_cast<jfloat>(floating) : static_cast<jfloat>(integral);
        break;
    default:
        out.d = from_floating ? floating : static_cast<jdouble>(integral);
        break;
    }
}

bool IsMapped(uintptr_t addr, size_t len) {
    static const size_t page = static_cast<size_t>(sysconf(_SC_PAGESIZE));
    if (page == 0) return false;
    const uintptr_t start = addr & ~(page - 1);
    const size_t span = ((addr + len) - start + page - 1) & ~(page - 1);
    return msync(reinterpret_cast<void *>(start), span, MS_ASYNC) == 0;
}

jboolean JNICALL HookBridge_isInitialized(JNIEnv *, jclass) {
    return g_initialized.load(std::memory_order_acquire) ? JNI_TRUE : JNI_FALSE;
}

jboolean JNICALL HookBridge_hookMethod(JNIEnv *env, jclass, jobject hook_method, jclass hooker,
                                       jint priority, jobject callback) {
    if (!g_initialized.load(std::memory_order_acquire) || !hook_method || !hooker || !callback) {
        return JNI_FALSE;
    }

    bool new_hook = false;
    jmethodID target = env->FromReflectedMethod(hook_method);
    if (!target) return JNI_FALSE;

    HookItem *hook_item = nullptr;
    g_hooked_methods.lazy_emplace_l(
        target,
        [&hook_item](auto &it) { hook_item = it.second.get(); },
        [&hook_item, &target, &new_hook](const auto &ctor) {
            auto ptr = std::make_unique<HookItem>();
            hook_item = ptr.get();
            ctor(target, std::move(ptr));
            new_hook = true;
        });

    if (new_hook) {
        jmethodID init = env->GetMethodID(hooker, "<init>", "(Ljava/lang/reflect/Executable;)V");
        jmethodID cb_mid =
            env->GetMethodID(hooker, "callback", "([Ljava/lang/Object;)Ljava/lang/Object;");
        if (!init || !cb_mid) {
            hook_item->SetBackup(nullptr);
            return JNI_FALSE;
        }
        jobject callback_method = env->ToReflectedMethod(hooker, cb_mid, JNI_FALSE);
        jobject hooker_object = env->NewObject(hooker, init, hook_method);
        jobject backup = nullptr;
        if (callback_method && hooker_object) {
            backup = lsplant::Hook(env, hook_method, hooker_object, callback_method);
        }
        hook_item->SetBackup(backup);
        if (hooker_object) env->DeleteLocalRef(hooker_object);
        if (callback_method) env->DeleteLocalRef(callback_method);
    }

    jobject backup = hook_item->GetBackup();
    if (!backup) return JNI_FALSE;

    JniMonitor monitor(env, backup);
    jobject global_cb = env->NewGlobalRef(callback);
    if (!global_cb) return JNI_FALSE;
    hook_item->callbacks.emplace(priority, global_cb);
    return JNI_TRUE;
}

jboolean JNICALL HookBridge_unhookMethod(JNIEnv *env, jclass, jobject hook_method,
                                         jobject callback) {
    if (!hook_method || !callback) return JNI_FALSE;
    jmethodID target = env->FromReflectedMethod(hook_method);
    HookItem *hook_item = nullptr;
    g_hooked_methods.if_contains(target,
                                 [&hook_item](const auto &it) { hook_item = it.second.get(); });
    if (!hook_item) return JNI_FALSE;

    jobject backup = hook_item->GetBackup();
    if (!backup) return JNI_FALSE;

    JniMonitor monitor(env, backup);
    auto &callbacks = hook_item->callbacks;
    for (auto it = callbacks.begin(); it != callbacks.end(); ++it) {
        if (env->IsSameObject(it->second, callback)) {
            env->DeleteGlobalRef(it->second);
            callbacks.erase(it);
            return JNI_TRUE;
        }
    }
    return JNI_FALSE;
}

jboolean JNICALL HookBridge_replaceCallback(JNIEnv *env, jclass, jobject hook_method,
                                            jobject old_callback, jobject new_callback,
                                            jint new_priority) {
    if (!hook_method || !old_callback || !new_callback) return JNI_FALSE;
    jmethodID target = env->FromReflectedMethod(hook_method);
    HookItem *hook_item = nullptr;
    g_hooked_methods.if_contains(target,
                                 [&hook_item](const auto &it) { hook_item = it.second.get(); });
    if (!hook_item) return JNI_FALSE;

    jobject backup = hook_item->GetBackup();
    if (!backup) return JNI_FALSE;

    JniMonitor monitor(env, backup);
    auto &callbacks = hook_item->callbacks;
    for (auto it = callbacks.begin(); it != callbacks.end(); ++it) {
        if (!env->IsSameObject(it->second, old_callback)) continue;

        jobject replacement = env->NewGlobalRef(new_callback);
        if (!replacement) return JNI_FALSE;

        env->DeleteGlobalRef(it->second);
        if (it->first == new_priority) {
            it->second = replacement;
        } else {
            callbacks.erase(it);
            callbacks.emplace(new_priority, replacement);
        }
        return JNI_TRUE;
    }
    return JNI_FALSE;
}

jboolean JNICALL HookBridge_deoptimizeMethod(JNIEnv *env, jclass, jobject hook_method) {
    if (!g_initialized.load(std::memory_order_acquire) || !hook_method) return JNI_FALSE;
    return lsplant::Deoptimize(env, hook_method) ? JNI_TRUE : JNI_FALSE;
}

jobject JNICALL HookBridge_invokeOriginalMethod(JNIEnv *env, jclass, jobject hook_method,
                                                jobject thiz, jobjectArray args) {
    if (!hook_method) return nullptr;
    jmethodID target = env->FromReflectedMethod(hook_method);
    HookItem *hook_item = nullptr;
    g_hooked_methods.if_contains(target,
                                 [&hook_item](const auto &it) { hook_item = it.second.get(); });

    jobject method_to_invoke = hook_item ? hook_item->GetBackup() : hook_method;
    if (!method_to_invoke) return nullptr;
    return env->CallObjectMethod(method_to_invoke, g_method_invoke, thiz, args);
}

jobject JNICALL HookBridge_allocateObject(JNIEnv *env, jclass, jclass cls) {
    static jclass cls_class =
        static_cast<jclass>(env->NewGlobalRef(env->FindClass("java/lang/Class")));
    static jmethodID const is_interface = env->GetMethodID(cls_class, "isInterface", "()Z");
    static jmethodID const is_array = env->GetMethodID(cls_class, "isArray", "()Z");
    static jmethodID const is_primitive = env->GetMethodID(cls_class, "isPrimitive", "()Z");
    static jmethodID const get_modifiers = env->GetMethodID(cls_class, "getModifiers", "()I");
    constexpr jint kAccAbstract = 0x0400;

    if (cls == nullptr || env->CallBooleanMethod(cls, is_interface) == JNI_TRUE ||
        env->CallBooleanMethod(cls, is_array) == JNI_TRUE ||
        env->CallBooleanMethod(cls, is_primitive) == JNI_TRUE ||
        (env->CallIntMethod(cls, get_modifiers) & kAccAbstract) != 0) {
        jclass error = env->FindClass("java/lang/InstantiationException");
        env->ThrowNew(error, "no instance of this class can be allocated");
        env->DeleteLocalRef(error);
        return nullptr;
    }
    return env->AllocObject(cls);
}

jobject JNICALL HookBridge_invokeOriginal(JNIEnv *env, jclass, jobject executable,
                                          jcharArray shorty, jobjectArray parameter_types,
                                          jclass declaring_class, jboolean is_static,
                                          jboolean non_virtual, jobject thiz, jobjectArray args) {
    static jclass cls_ite = static_cast<jclass>(
        env->NewGlobalRef(env->FindClass("java/lang/reflect/InvocationTargetException")));
    static jmethodID const ctor_ite =
        env->GetMethodID(cls_ite, "<init>", "(Ljava/lang/Throwable;)V");

    const auto raise = [env](const char *type, const char *message) -> jobject {
        jclass cls = env->FindClass(type);
        env->ThrowNew(cls, message);
        env->DeleteLocalRef(cls);
        return nullptr;
    };

    jmethodID target = env->FromReflectedMethod(executable);
    HookItem *hook_item = nullptr;
    g_hooked_methods.if_contains(target,
                                 [&hook_item](const auto &it) { hook_item = it.second.get(); });

    if (hook_item) {
        if (jobject backup = hook_item->GetBackup(); backup) {
            return env->CallObjectMethod(backup, g_method_invoke, thiz, args);
        }
    }

    if (is_static) {
        thiz = nullptr;
    } else if (thiz == nullptr) {
        return raise("java/lang/NullPointerException", "null receiver");
    } else if (env->IsInstanceOf(thiz, declaring_class) != JNI_TRUE) {
        jclass actual = env->GetObjectClass(thiz);
        std::string message = "Expected receiver of type " + PrettyName(env, declaring_class) +
                              ", but got " + PrettyName(env, actual);
        env->DeleteLocalRef(actual);
        return raise("java/lang/IllegalArgumentException", message.c_str());
    }

    const jint param_len = parameter_types != nullptr ? env->GetArrayLength(parameter_types) : 0;
    const jint args_len = args != nullptr ? env->GetArrayLength(args) : 0;
    if (args_len != param_len) {
        std::string message = "Wrong number of arguments; expected " + std::to_string(param_len) +
                              ", got " + std::to_string(args_len);
        return raise("java/lang/IllegalArgumentException", message.c_str());
    }
    if (param_len > 255 || env->GetArrayLength(shorty) != param_len + 1) {
        return raise("java/lang/IllegalArgumentException",
                     "parameter types and shorty do not describe the same executable");
    }

    jvalue *a = param_len > 0 ? static_cast<jvalue *>(alloca(param_len * sizeof(jvalue))) : nullptr;

    jchar *const shorty_char = env->GetCharArrayElements(shorty, nullptr);
    if (shorty_char == nullptr) {
        return nullptr;
    }
    const auto release = [&] { env->ReleaseCharArrayElements(shorty, shorty_char, JNI_ABORT); };

    for (jint i = 0; i != param_len; ++i) {
        jobject element = env->GetObjectArrayElement(args, i);
        if (env->ExceptionCheck()) {
            release();
            return nullptr;
        }

        const char declared = static_cast<char>(shorty_char[i + 1]);
        if (declared == 'L') {
            if (element != nullptr) {
                auto param = static_cast<jclass>(env->GetObjectArrayElement(parameter_types, i));
                const bool assignable = env->IsInstanceOf(element, param) == JNI_TRUE;
                env->DeleteLocalRef(param);
                if (!assignable) {
                    env->DeleteLocalRef(element);
                    release();
                    return raise("java/lang/IllegalArgumentException", "argument type mismatch");
                }
            }
            a[i].l = element;
            continue;
        }

        if (element == nullptr) {
            release();
            return raise("java/lang/IllegalArgumentException", "null primitive argument");
        }

        const PrimitiveWrapper *wrapper = WrapperOf(env, element);
        if (wrapper == nullptr || !Widens(wrapper->shorty, declared)) {
            env->DeleteLocalRef(element);
            release();
            return raise("java/lang/IllegalArgumentException", "argument type mismatch");
        }
        StoreWidened(env, *wrapper, declared, element, a[i]);
        env->DeleteLocalRef(element);
        if (env->ExceptionCheck()) {
            release();
            return nullptr;
        }
    }

    jvalue ret_val{};
    const char returns = static_cast<char>(shorty_char[0]);

#define SELFHOOK_DISPATCH(Kind, member)                                                            \
    ret_val.member =                                                                               \
        is_static     ? env->CallStatic##Kind##MethodA(declaring_class, target, a)                 \
        : non_virtual ? env->CallNonvirtual##Kind##MethodA(thiz, declaring_class, target, a)       \
                      : env->Call##Kind##MethodA(thiz, target, a)

    switch (returns) {
    case 'I':
        SELFHOOK_DISPATCH(Int, i);
        break;
    case 'D':
        SELFHOOK_DISPATCH(Double, d);
        break;
    case 'J':
        SELFHOOK_DISPATCH(Long, j);
        break;
    case 'F':
        SELFHOOK_DISPATCH(Float, f);
        break;
    case 'S':
        SELFHOOK_DISPATCH(Short, s);
        break;
    case 'B':
        SELFHOOK_DISPATCH(Byte, b);
        break;
    case 'C':
        SELFHOOK_DISPATCH(Char, c);
        break;
    case 'Z':
        SELFHOOK_DISPATCH(Boolean, z);
        break;
    case 'L':
        SELFHOOK_DISPATCH(Object, l);
        break;
    default:
        if (is_static) {
            env->CallStaticVoidMethodA(declaring_class, target, a);
        } else if (non_virtual) {
            env->CallNonvirtualVoidMethodA(thiz, declaring_class, target, a);
        } else {
            env->CallVoidMethodA(thiz, target, a);
        }
        break;
    }

#undef SELFHOOK_DISPATCH

    release();

    if (jthrowable thrown = env->ExceptionOccurred(); thrown) {
        env->ExceptionClear();
        jobject ite = env->NewObject(cls_ite, ctor_ite, thrown);
        env->DeleteLocalRef(thrown);
        if (ite) {
            env->Throw(static_cast<jthrowable>(ite));
            env->DeleteLocalRef(ite);
        }
        return nullptr;
    }

    jobject value = nullptr;
    if (returns == 'L') {
        value = ret_val.l;
    } else if (returns != 'V') {
        if (const PrimitiveWrapper *wrapper = WrapperFor(env, returns); wrapper != nullptr) {
            value = env->CallStaticObjectMethodA(wrapper->clazz, wrapper->box, &ret_val);
        }
    }
    return value;
}

jboolean JNICALL HookBridge_instanceOf(JNIEnv *env, jclass, jobject object,
                                       jclass expected_class) {
    if (!object || !expected_class) return JNI_FALSE;
    return env->IsInstanceOf(object, expected_class);
}

jobjectArray JNICALL HookBridge_callbackSnapshot(JNIEnv *env, jclass, jclass callback_class,
                                                 jobject method) {
    if (!callback_class || !method) return nullptr;
    jmethodID target = env->FromReflectedMethod(method);
    HookItem *hook_item = nullptr;
    g_hooked_methods.if_contains(target,
                                 [&hook_item](const auto &it) { hook_item = it.second.get(); });
    if (!hook_item) return nullptr;

    jobject backup = hook_item->GetBackup();
    if (!backup) return nullptr;

    JniMonitor monitor(env, backup);
    jobjectArray result =
        env->NewObjectArray(static_cast<jsize>(hook_item->callbacks.size()), callback_class,
                            nullptr);
    if (!result) return nullptr;

    jsize i = 0;
    for (const auto &entry : hook_item->callbacks) {
        env->SetObjectArrayElement(result, i++, entry.second);
    }
    return result;
}

jlong JNICALL HookBridge_getArtMethod(JNIEnv *env, jclass, jobject executable) {
    if (!executable || !g_exec_art_method) return 0;
    return env->GetLongField(executable, g_exec_art_method);
}

jobject AsSyntheticMethod(JNIEnv *env, jobject clinit) {
    if (!clinit || !g_cls_method || env->IsInstanceOf(clinit, g_cls_method) == JNI_TRUE) {
        return clinit;
    }
    if (!g_exec_art_method || !g_exec_access_flags || !g_exec_declaring_class ||
        !g_exec_declaring_class_overridden || !g_exec_dex_method_index) {
        return clinit;
    }
    jobject synthetic = env->AllocObject(g_cls_method);
    if (!synthetic) {
        env->ExceptionClear();
        return clinit;
    }
    env->SetLongField(synthetic, g_exec_art_method, env->GetLongField(clinit, g_exec_art_method));
    env->SetIntField(synthetic, g_exec_access_flags,
                     env->GetIntField(clinit, g_exec_access_flags));
    jobject decl = env->GetObjectField(clinit, g_exec_declaring_class);
    env->SetObjectField(synthetic, g_exec_declaring_class, decl);
    if (decl) env->DeleteLocalRef(decl);
    jobject decl_overridden = env->GetObjectField(clinit, g_exec_declaring_class_overridden);
    env->SetObjectField(synthetic, g_exec_declaring_class_overridden, decl_overridden);
    if (decl_overridden) env->DeleteLocalRef(decl_overridden);
    env->SetIntField(synthetic, g_exec_dex_method_index,
                     env->GetIntField(clinit, g_exec_dex_method_index));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        env->DeleteLocalRef(synthetic);
        return clinit;
    }
    env->DeleteLocalRef(clinit);
    return synthetic;
}

jobject JNICALL HookBridge_findStaticInitializer(JNIEnv *env, jclass, jclass target_class,
                                                 jlongArray art_methods, jlong art_method_size) {
    const jsize count = art_methods ? env->GetArrayLength(art_methods) : 0;
    if (count < 1) return nullptr;

    std::vector<uintptr_t> ids(static_cast<size_t>(count));
    {
        std::vector<jlong> raw(static_cast<size_t>(count));
        env->GetLongArrayRegion(art_methods, 0, count, raw.data());
        for (jsize i = 0; i < count; ++i) {
            auto id = static_cast<uintptr_t>(raw[static_cast<size_t>(i)]);
            if (id < 0x1000 || (id % alignof(void *)) != 0) return nullptr;
            ids[static_cast<size_t>(i)] = id;
        }
    }

    std::sort(ids.begin(), ids.end());
    const auto stride = static_cast<uintptr_t>(art_method_size);
    if (stride < 16 || stride > 128 || (stride % alignof(void *)) != 0) return nullptr;

    constexpr size_t kMaxCandidates = 64;
    std::vector<uintptr_t> candidates;
    for (size_t i = 1; i < ids.size(); ++i) {
        const uintptr_t delta = ids[i] - ids[i - 1];
        if (delta == 0 || (delta % stride) != 0) return nullptr;
        for (uintptr_t slot = ids[i - 1] + stride; slot < ids[i]; slot += stride) {
            if (candidates.size() >= kMaxCandidates) return nullptr;
            candidates.push_back(slot);
        }
    }
    const uintptr_t below = ids.front() - stride;
    if (IsMapped(below, 2 * sizeof(uint32_t))) candidates.push_back(below);

    const auto declaring_of = [](uintptr_t m) { return *reinterpret_cast<const uint32_t *>(m); };
    const auto flags_of = [](uintptr_t m) {
        return *reinterpret_cast<const uint32_t *>(m + sizeof(uint32_t));
    };

    constexpr uint32_t kAccStatic = 0x0008;
    constexpr uint32_t kAccConstructor = 0x00010000;
    const uint32_t declaring = declaring_of(ids.front());

    for (const uintptr_t candidate : candidates) {
        if (declaring_of(candidate) != declaring) continue;
        const uint32_t flags = flags_of(candidate);
        if ((flags & kAccStatic) == 0 || (flags & kAccConstructor) == 0) continue;
        jobject clinit = env->ToReflectedMethod(
            target_class, reinterpret_cast<jmethodID>(candidate), JNI_TRUE);
        return AsSyntheticMethod(env, clinit);
    }
    return nullptr;
}

bool RegisterHookBridgeNatives(JNIEnv *env) {
    jclass method_cls = env->FindClass("java/lang/reflect/Method");
    if (!method_cls) return false;
    g_cls_method = static_cast<jclass>(env->NewGlobalRef(method_cls));
    g_method_invoke =
        env->GetMethodID(method_cls, "invoke",
                         "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;");
    env->DeleteLocalRef(method_cls);
    if (!g_cls_method || !g_method_invoke) return false;

    if (jclass exec_cls = env->FindClass("java/lang/reflect/Executable")) {
        g_exec_art_method = env->GetFieldID(exec_cls, "artMethod", "J");
        g_exec_access_flags = env->GetFieldID(exec_cls, "accessFlags", "I");
        g_exec_declaring_class =
            env->GetFieldID(exec_cls, "declaringClass", "Ljava/lang/Class;");
        g_exec_declaring_class_overridden =
            env->GetFieldID(exec_cls, "declaringClassOfOverriddenMethod", "Ljava/lang/Class;");
        g_exec_dex_method_index = env->GetFieldID(exec_cls, "dexMethodIndex", "I");
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(exec_cls);
    } else {
        env->ExceptionClear();
    }

    jclass bridge_cls = env->FindClass("dev/ujhhgtg/selfhook/internal/HookBridge");
    if (!bridge_cls) {
        env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                            "Failed to find dev/ujhhgtg/selfhook/internal/HookBridge");
        return false;
    }

    static const JNINativeMethod kMethods[] = {
        {"isInitialized", "()Z", reinterpret_cast<void *>(HookBridge_isInitialized)},
        {"hookMethod",
         "(Ljava/lang/reflect/Executable;Ljava/lang/Class;ILjava/lang/Object;)Z",
         reinterpret_cast<void *>(HookBridge_hookMethod)},
        {"unhookMethod", "(Ljava/lang/reflect/Executable;Ljava/lang/Object;)Z",
         reinterpret_cast<void *>(HookBridge_unhookMethod)},
        {"replaceCallback",
         "(Ljava/lang/reflect/Executable;Ljava/lang/Object;Ljava/lang/Object;I)Z",
         reinterpret_cast<void *>(HookBridge_replaceCallback)},
        {"deoptimizeMethod", "(Ljava/lang/reflect/Executable;)Z",
         reinterpret_cast<void *>(HookBridge_deoptimizeMethod)},
        {"invokeOriginalMethod",
         "(Ljava/lang/reflect/Executable;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
         reinterpret_cast<void *>(HookBridge_invokeOriginalMethod)},
        {"invokeOriginal",
         "(Ljava/lang/reflect/Executable;[C[Ljava/lang/Class;Ljava/lang/Class;ZZLjava/lang/"
         "Object;[Ljava/lang/Object;)Ljava/lang/Object;",
         reinterpret_cast<void *>(HookBridge_invokeOriginal)},
        {"allocateObject", "(Ljava/lang/Class;)Ljava/lang/Object;",
         reinterpret_cast<void *>(HookBridge_allocateObject)},
        {"instanceOf", "(Ljava/lang/Object;Ljava/lang/Class;)Z",
         reinterpret_cast<void *>(HookBridge_instanceOf)},
        {"callbackSnapshot",
         "(Ljava/lang/Class;Ljava/lang/reflect/Executable;)[Ljava/lang/Object;",
         reinterpret_cast<void *>(HookBridge_callbackSnapshot)},
        {"getArtMethod", "(Ljava/lang/reflect/Executable;)J",
         reinterpret_cast<void *>(HookBridge_getArtMethod)},
        {"findStaticInitializer",
         "(Ljava/lang/Class;[JJ)Ljava/lang/reflect/Executable;",
         reinterpret_cast<void *>(HookBridge_findStaticInitializer)},
    };

    const jint rc = env->RegisterNatives(
        bridge_cls, kMethods, static_cast<jint>(sizeof(kMethods) / sizeof(kMethods[0])));
    env->DeleteLocalRef(bridge_cls);
    return rc == JNI_OK;
}

}  // namespace

extern "C" bool selfhook_bridge_init(JNIEnv *env, ArtSymbolResolver resolver, InlineHook hook,
                                     InlineUnhook unhook) noexcept {
    if (!env) return false;
    try {
        if (!RegisterHookBridgeNatives(env)) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Failed to register HookBridge JNI");
            return false;
        }
        if (!resolver || !hook || !unhook) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                                "Missing symbol resolver or inline hook callbacks");
            return false;
        }
        lsplant::InitInfo info{
            .inline_hooker = hook,
            .inline_unhooker = unhook,
            .art_symbol_resolver = [resolver](std::string_view name) {
                return resolver(name.data(), name.size(), false);
            },
            .art_symbol_prefix_resolver = [resolver](std::string_view name) {
                return resolver(name.data(), name.size(), true);
            },
            .generated_class_name = "SelfHooker_",
            .generated_source_name = "SelfHook",
            .generated_field_name = "hooker",
            .generated_method_name = "{target}",
            .executable_memory_allocator = {},
            .executable_memory_recycler = {},
        };
        const bool ok = lsplant::Init(env, info);
        g_initialized.store(ok, std::memory_order_release);
        return ok;
    } catch (const std::exception &error) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "LSPlant Init exception: %s", error.what());
    } catch (...) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "LSPlant Init unknown C++ exception");
    }
    g_initialized.store(false, std::memory_order_release);
    return false;
}
