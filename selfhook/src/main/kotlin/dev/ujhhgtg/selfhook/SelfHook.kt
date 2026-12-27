package dev.ujhhgtg.selfhook

import android.util.Log
import dev.ujhhgtg.selfhook.internal.HookBridge
import dev.ujhhgtg.selfhook.internal.SelfHookBuilder
import dev.ujhhgtg.selfhook.internal.SelfHookCtorInvoker
import dev.ujhhgtg.selfhook.internal.SelfHookMethodInvoker
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * In-process Android ART hooking framework with a libxposed API 102-compatible API.
 *
 * Call [init] once before installing hooks, then use `SelfHook` just like a standard libxposed
 * `XposedModule`:
 * ```kotlin
 * SelfHook.init()
 * val handle = SelfHook.hook(method)
 *     .setPriority(SelfHook.PRIORITY_HIGHEST)
 *     .intercept { chain -> chain.proceed() }
 * ```
 */
object SelfHook : SelfHookInterface {
    const val API_101: Int = 101
    const val API_102: Int = 102
    const val LIB_API: Int = API_102

    const val PRIORITY_DEFAULT: Int = 50
    const val PRIORITY_LOWEST: Int = Int.MIN_VALUE
    const val PRIORITY_HIGHEST: Int = Int.MAX_VALUE

    private const val DEFAULT_TAG = "SelfHook"
    private const val NATIVE_LIB_NAME = "selfhook"

    private val initLock = Any()

    @Volatile private var initialized: Boolean = false

    @Volatile private var defaultExceptionMode: ExceptionMode = ExceptionMode.PROTECTIVE

    /** Whether [init] has completed successfully and the native ART hook engine is active. */
    val isInitialized: Boolean
        get() = initialized

    /**
     * Initializes the native LSPlant hook engine. Safe to call multiple times (idempotent and
     * thread-safe).
     *
     * @param defaultExceptionMode Mode resolved when a hook uses [ExceptionMode.DEFAULT]. Defaults
     *   to [ExceptionMode.PROTECTIVE]. Passing [ExceptionMode.DEFAULT] also resolves to
     *   [ExceptionMode.PROTECTIVE].
     * @return `true` if initialization succeeded, `false` otherwise (for example, on an unsupported
     *   ABI or incompatible ART build).
     */
    @JvmStatic
    @JvmOverloads
    fun init(defaultExceptionMode: ExceptionMode = ExceptionMode.PROTECTIVE): Boolean {
        if (initialized) return true
        synchronized(initLock) {
            if (initialized) return true
            this.defaultExceptionMode =
                if (defaultExceptionMode == ExceptionMode.DEFAULT) {
                    ExceptionMode.PROTECTIVE
                } else {
                    defaultExceptionMode
                }
            val loaded =
                try {
                    System.loadLibrary(NATIVE_LIB_NAME)
                    HookBridge.isInitialized()
                } catch (t: Throwable) {
                    Log.e(DEFAULT_TAG, "Failed to initialize SelfHook native library", t)
                    false
                }
            initialized = loaded
            return loaded
        }
    }

    override val frameworkName: String = "SelfHook"

    override val frameworkVersion: String = BuildConfig.FRAMEWORK_VERSION

    override val frameworkVersionCode: Long = BuildConfig.FRAMEWORK_VERSION_CODE

    override val frameworkProperties: Long = 0L

    override fun hook(origin: Executable): HookBuilder {
        ensureInitialized()
        return SelfHookBuilder(origin, defaultExceptionMode)
    }

    override fun hookClassInitializer(origin: Class<*>): HookBuilder {
        ensureInitialized()
        val clinit =
            findStaticInitializer(origin)
                ?: throw IllegalArgumentException("Class ${origin.name} has no static initializer")
        return SelfHookBuilder(clinit, defaultExceptionMode)
    }

    override fun deoptimize(executable: Executable): Boolean {
        ensureInitialized()
        return HookBridge.deoptimizeMethod(executable)
    }

    override fun getInvoker(method: Method): Invoker<*, Method> {
        ensureInitialized()
        return SelfHookMethodInvoker(method)
    }

    override fun <T : Any> getInvoker(constructor: Constructor<T>): CtorInvoker<T> {
        ensureInitialized()
        return SelfHookCtorInvoker(constructor)
    }

    private fun ensureInitialized() {
        check(initialized) { "SelfHook is not initialized. Call SelfHook.init() first." }
    }

    private val artMethodSize: Long by lazy {
        runCatching {
                strideOf(
                    Any::class
                        .java
                        .declaredMethods
                        .map { HookBridge.getArtMethod(it) }
                        .toLongArray(),
                )
            }
            .getOrDefault(0L)
    }

    private fun strideOf(addresses: LongArray): Long {
        val sorted = addresses.sorted()
        var stride = Long.MAX_VALUE
        for (i in 1 until sorted.size) {
            val delta = sorted[i] - sorted[i - 1]
            if (delta in 1 until stride) stride = delta
        }
        return if (stride == Long.MAX_VALUE) 0L else stride
    }

    private fun findStaticInitializer(origin: Class<*>): Executable? = runCatching {
        val members = ArrayList<Executable>()
        members.addAll(origin.declaredConstructors)
        members.addAll(origin.declaredMethods)
        val addresses = LongArray(members.size) { HookBridge.getArtMethod(members[it]) }
        val stride = strideOf(addresses).takeIf { it > 0 } ?: artMethodSize
        HookBridge.findStaticInitializer(origin, addresses, stride)
    }
        .onFailure {
            Log.w(DEFAULT_TAG, "Static initializer lookup failed for ${origin.name}", it)
        }
        .getOrNull()

    /** Invoker for a method or constructor. Invocations through invokers bypass access checks. */
    interface Invoker<T : Invoker<T, U>, U : Executable> {
        /** Type of the invoker, determining which portion of the hook chain is executed. */
        sealed interface Type {
            /** Invokes the original executable, skipping all hooks. */
            data object Origin : Type

            /**
             * Invokes the executable starting from the middle of the hook chain, skipping all hooks
             * with priority strictly higher than [maxPriority].
             */
            data class Chain(val maxPriority: Int) : Type {
                companion object {
                    /** Invokes the executable through the full hook chain. */
                    @JvmField val FULL: Chain = Chain(PRIORITY_HIGHEST)
                }
            }

            companion object {
                /** Convenience constant for [Origin]. */
                @JvmField val ORIGIN: Origin = Origin
            }
        }

        /** Sets the type of the invoker and returns `this` for chaining. */
        fun setType(type: Type): T

        /** Invokes the method (or constructor as a method) according to the configured [Type]. */
        @Throws(
            InvocationTargetException::class,
            IllegalArgumentException::class,
            IllegalAccessException::class,
        )
        fun invoke(thisObject: Any?, vararg args: Any?): Any?

        /**
         * Invokes the method (or constructor as a method) non-virtually on [thisObject], bypassing
         * any subclass overrides (similar to JNI `CallNonvirtual<Type>Method`).
         */
        @Throws(
            InvocationTargetException::class,
            IllegalArgumentException::class,
            IllegalAccessException::class,
        )
        fun invokeSpecial(thisObject: Any, vararg args: Any?): Any?
    }

    /** Invoker for a constructor. */
    interface CtorInvoker<T : Any> : Invoker<CtorInvoker<T>, Constructor<T>> {
        /** Allocates and initializes a new instance through the configured hook chain. */
        @Throws(
            InvocationTargetException::class,
            IllegalArgumentException::class,
            IllegalAccessException::class,
            InstantiationException::class,
        )
        fun newInstance(vararg args: Any?): T

        /**
         * Allocates a new instance of [subClass] and initializes it using this parent constructor
         * without running [subClass]'s own constructor.
         */
        @Throws(
            InvocationTargetException::class,
            IllegalArgumentException::class,
            IllegalAccessException::class,
            InstantiationException::class,
        )
        fun <U : Any> newInstanceSpecial(subClass: Class<U>, vararg args: Any?): U
    }

    /**
     * Interceptor chain for a hooked call. Do not share across threads or reuse after
     * [Hooker.intercept] returns.
     */
    interface Chain {
        /** The hooked method or constructor. */
        val executable: Executable

        /** The `this` receiver for instance calls, or `null` for static methods. */
        val thisObject: Any?

        /** Immutable list of arguments for this call. */
        val args: List<Any?>

        /** Returns the argument at [index]. */
        @Throws(IndexOutOfBoundsException::class, ClassCastException::class)
        fun getArg(index: Int): Any?

        /**
         * Proceeds to the next interceptor (or original executable) with the same receiver/args.
         */
        @Throws(Throwable::class) fun proceed(): Any?

        /** Proceeds with replacement [args] and the same receiver. */
        @Throws(Throwable::class) fun proceed(args: Array<Any?>): Any?

        /** Proceeds with a replacement [thisObject] and the same arguments. */
        @Throws(Throwable::class) fun proceedWith(thisObject: Any): Any?

        /** Proceeds with a replacement [thisObject] and replacement [args]. */
        @Throws(Throwable::class) fun proceedWith(thisObject: Any, args: Array<Any?>): Any?
    }

    /** Interceptor for a hooked method or constructor. */
    fun interface Hooker {
        /**
         * Intercepts a method or constructor invocation. Call [Chain.proceed] to invoke downstream
         * interceptors and the original executable.
         */
        @Throws(Throwable::class) fun intercept(chain: Chain): Any?
    }

    /** Handle for an installed hook. */
    interface HookHandle {
        /** The hooked method or constructor. */
        val executable: Executable

        /** Unique hook ID if assigned via [HookBuilder.setId], or `null`. */
        val id: String?

        /** Cancels the hook. Safe to call multiple times (idempotent). */
        fun unhook()

        /**
         * Atomically replaces this hook with [hooker], keeping its executable, priority, exception
         * mode, and id. Invalidates this handle and returns the new handle.
         */
        fun replaceHook(hooker: Hooker): HookHandle
    }

    /** Exception handling policy for exceptions thrown by a [Hooker]. */
    enum class ExceptionMode {
        /** Uses the default mode configured in [SelfHook.init] (defaults to [PROTECTIVE]). */
        DEFAULT,

        /**
         * Catches and logs exceptions thrown by the hooker itself, continuing the chain (if thrown
         * before `proceed()`) or restoring the downstream result/exception (if thrown after
         * `proceed()`). Exceptions thrown by `proceed()` always propagate.
         */
        PROTECTIVE,

        /** Propagates all exceptions thrown by the hooker directly to the caller. */
        PASSTHROUGH,
    }

    /** Builder for configuring and installing a hook. */
    interface HookBuilder {
        /** Sets the hook priority (higher runs first). Default is [PRIORITY_DEFAULT]. */
        fun setPriority(priority: Int): HookBuilder

        /** Sets the exception mode. Default is [ExceptionMode.DEFAULT]. */
        fun setExceptionMode(mode: ExceptionMode): HookBuilder

        /**
         * Sets an optional unique id scoped per executable. Installing a new hook with the same id
         * on the same executable atomically replaces the existing hook and invalidates its handle.
         */
        fun setId(id: String?): HookBuilder

        /** Installs [hooker] and returns its [HookHandle]. */
        fun intercept(hooker: Hooker): HookHandle
    }
}
