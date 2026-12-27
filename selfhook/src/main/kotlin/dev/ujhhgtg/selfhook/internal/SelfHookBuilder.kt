package dev.ujhhgtg.selfhook.internal

import android.util.Log
import androidx.annotation.Keep
import dev.ujhhgtg.selfhook.SelfHook
import dev.ujhhgtg.selfhook.SelfHook.ExceptionMode
import dev.ujhhgtg.selfhook.SelfHook.HookBuilder
import dev.ujhhgtg.selfhook.SelfHook.HookHandle
import dev.ujhhgtg.selfhook.SelfHook.Hooker
import dev.ujhhgtg.selfhook.SelfHookInterface
import dev.ujhhgtg.selfhook.error.HookFailedError
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy

internal class SelfHookBuilder(
    private val origin: Executable,
    private val defaultExceptionMode: ExceptionMode = ExceptionMode.PROTECTIVE,
) : HookBuilder {
    private var priority: Int = SelfHook.PRIORITY_DEFAULT
    private var exceptionMode: ExceptionMode = ExceptionMode.DEFAULT
    private var id: String? = null

    override fun setPriority(priority: Int): HookBuilder = apply { this.priority = priority }

    override fun setExceptionMode(mode: ExceptionMode): HookBuilder = apply {
        this.exceptionMode = mode
    }

    override fun setId(id: String?): HookBuilder = apply { this.id = id }

    override fun intercept(hooker: Hooker): HookHandle {
        @Suppress("SENSELESS_COMPARISON")
        if (hooker == null) throw IllegalArgumentException("hooker is null")

        validateHookTarget(origin)

        val resolvedMode =
            if (exceptionMode == ExceptionMode.DEFAULT) defaultExceptionMode else exceptionMode
        val hookId = this.id
        val record = SelfHookRecord(hooker, priority, resolvedMode, hookId)

        synchronized(SelfHookRegistry.lock) {
            if (hookId != null) {
                SelfHookRegistry.findId(origin, hookId)
                    ?.takeIf { it.isLive }
                    ?.let {
                        return it.swapLocked(record)
                    }
            }
            if (
                !HookBridge.hookMethod(
                    origin,
                    SelfHookNativeHooker::class.java,
                    record.priority,
                    record,
                )
            ) {
                throw HookFailedError("Cannot hook $origin")
            }
            val handle = SelfHookHandle(origin, record)
            if (hookId != null) {
                SelfHookRegistry.claimId(origin, hookId, handle)
            }
            return handle
        }
    }

    companion object {
        internal fun validateHookTarget(origin: Executable) {
            if (Modifier.isAbstract(origin.modifiers)) {
                throw IllegalArgumentException(
                    "$origin is abstract: it has no body to hook. Hook the concrete override instead.",
                )
            }
            val declaring = origin.declaringClass
            if (isFrameworkInternalClass(declaring)) {
                throw IllegalArgumentException(
                    "$origin belongs to SelfHook itself. Hooking the framework would recurse.",
                )
            }
            if (origin is Constructor<*> && Proxy.isProxyClass(declaring)) {
                throw IllegalArgumentException(
                    "Generated proxy constructor $origin cannot be hooked.",
                )
            }
            if (origin is Method && declaring == Method::class.java && origin.name == "invoke") {
                throw IllegalArgumentException(
                    "Method.invoke cannot be hooked: SelfHook uses it to invoke hooked originals.",
                )
            }
            if (
                origin is Method &&
                    declaring == Constructor::class.java &&
                    origin.name == "newInstance"
            ) {
                throw IllegalArgumentException("Constructor.newInstance cannot be hooked.")
            }
            if (origin is Method && declaring == Any::class.java && origin.name == "getClass") {
                throw IllegalArgumentException(
                    "Object.getClass cannot be hooked: runtime null checks invoke it during hook dispatch.",
                )
            }
        }

        private fun isFrameworkInternalClass(clazz: Class<*>): Boolean {
            val name = clazz.name
            if (name.startsWith("dev.ujhhgtg.selfhook.internal.")) return true
            if (name.startsWith("dev.ujhhgtg.selfhook.error.")) return true
            if (clazz == SelfHook::class.java || clazz == SelfHookInterface::class.java) return true
            return name.startsWith("dev.ujhhgtg.selfhook.SelfHook$")
        }
    }
}

/** Native callback entrypoint instantiated by [HookBridge] when a hooked executable is entered. */
@Keep
internal class SelfHookNativeHooker<T : Executable>(private val method: T) {
    private val isStatic: Boolean = Modifier.isStatic(method.modifiers)
    private val returnType: Class<*>? = if (method is Method) method.returnType else null

    @Keep
    fun callback(args: Array<Any?>): Any? {
        val thisObject = if (isStatic) null else args[0]
        val actualArgs = if (isStatic) args else args.sliceArray(1 until args.size)

        @Suppress("UNCHECKED_CAST")
        val hooks =
            HookBridge.callbackSnapshot(SelfHookRecord::class.java, method)
                as? Array<SelfHookRecord> ?: return invokeOriginalSafely(thisObject, actualArgs)

        if (hooks.isEmpty()) {
            return invokeOriginalSafely(thisObject, actualArgs)
        }

        val rootChain =
            SelfHookChain(
                executable = method,
                thisObject = thisObject,
                rawArgs = actualArgs,
                hooks = hooks,
                hookIndex = 0,
                terminal = ::invokeOriginalSafely,
            )

        val result = rootChain.proceed()

        if (returnType != null && returnType != Void.TYPE) {
            if (result == null) {
                if (returnType.isPrimitive) {
                    throw NullPointerException(
                        "Hook returned null for a primitive return type: $method",
                    )
                }
            } else if (
                !HookBridge.instanceOf(result, returnType) &&
                    !isBoxingCompatible(result, returnType)
            ) {
                Log.d(
                    "SelfHook",
                    "Hook return type mismatch. Expected ${returnType.name}, got ${result.javaClass.name}",
                )
            }
        }

        return result
    }

    private fun isBoxingCompatible(obj: Any, targetType: Class<*>): Boolean {
        if (!targetType.isPrimitive) return false
        return when (targetType) {
            Int::class.javaPrimitiveType -> obj is Int
            Long::class.javaPrimitiveType -> obj is Long
            Boolean::class.javaPrimitiveType -> obj is Boolean
            Double::class.javaPrimitiveType -> obj is Double
            Float::class.javaPrimitiveType -> obj is Float
            Byte::class.javaPrimitiveType -> obj is Byte
            Char::class.javaPrimitiveType -> obj is Char
            Short::class.javaPrimitiveType -> obj is Short
            else -> false
        }
    }

    private fun invokeOriginalSafely(tObj: Any?, tArgs: Array<Any?>): Any? {
        return try {
            HookBridge.invokeOriginalMethod(method, tObj, *tArgs)
        } catch (ite: InvocationTargetException) {
            throw ite.cause ?: ite
        }
    }
}
