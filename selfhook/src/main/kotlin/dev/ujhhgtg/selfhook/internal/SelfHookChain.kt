package dev.ujhhgtg.selfhook.internal

import android.util.Log
import androidx.annotation.Keep
import dev.ujhhgtg.selfhook.SelfHook.Chain
import dev.ujhhgtg.selfhook.SelfHook.ExceptionMode
import dev.ujhhgtg.selfhook.SelfHook.Hooker
import java.lang.reflect.Executable
import java.util.Collections

/**
 * Immutable hook registration stored natively by [HookBridge]. Swapping the whole record on
 * replacement makes in-flight snapshots immutable without extra allocations on the hot path.
 */
@Keep
internal class SelfHookRecord(
    val hooker: Hooker,
    val priority: Int,
    val exceptionMode: ExceptionMode,
    val id: String?,
)

/**
 * Core interceptor chain engine. Manages recursive hook execution and enforces [ExceptionMode]
 * semantics.
 */
internal class SelfHookChain(
    override val executable: Executable,
    override val thisObject: Any?,
    private val rawArgs: Array<Any?>,
    private val hooks: Array<SelfHookRecord>,
    private val hookIndex: Int,
    private val terminal: (thisObj: Any?, args: Array<Any?>) -> Any?,
    private val errorLogger: (String, Throwable) -> Unit = defaultErrorLogger,
) : Chain {
    internal var proceedCalled: Boolean = false
        private set

    internal var downstreamResult: Any? = null
    internal var downstreamThrowable: Throwable? = null

    override val args: List<Any?>
        get() = Collections.unmodifiableList(rawArgs.toMutableList())

    override fun getArg(index: Int): Any? = rawArgs[index]

    override fun proceed(): Any? = internalProceed(thisObject, rawArgs)

    override fun proceed(args: Array<Any?>): Any? = internalProceed(thisObject, args)

    override fun proceedWith(thisObject: Any): Any? = internalProceed(thisObject, rawArgs)

    override fun proceedWith(thisObject: Any, args: Array<Any?>): Any? =
        internalProceed(thisObject, args)

    private fun internalProceed(currentThis: Any?, currentArgs: Array<Any?>): Any? {
        proceedCalled = true

        if (hookIndex >= hooks.size) {
            return executeDownstream { terminal(currentThis, currentArgs) }
        }

        val record = hooks[hookIndex]
        val hooker = record.hooker
        val exceptionMode = record.exceptionMode
        val nextChain =
            SelfHookChain(
                executable = executable,
                thisObject = currentThis,
                rawArgs = currentArgs,
                hooks = hooks,
                hookIndex = hookIndex + 1,
                terminal = terminal,
                errorLogger = errorLogger,
            )

        return try {
            executeDownstream { hooker.intercept(nextChain) }
        } catch (t: Throwable) {
            executeDownstream {
                handleInterceptorException(
                    t = t,
                    hooker = hooker,
                    exceptionMode = exceptionMode,
                    nextChain = nextChain,
                    recoveryThis = currentThis,
                    recoveryArgs = currentArgs,
                )
            }
        }
    }

    private inline fun executeDownstream(block: () -> Any?): Any? {
        return try {
            val result = block()
            downstreamResult = result
            downstreamThrowable = null
            result
        } catch (t: Throwable) {
            downstreamResult = null
            downstreamThrowable = t
            throw t
        }
    }

    private fun handleInterceptorException(
        t: Throwable,
        hooker: Hooker,
        exceptionMode: ExceptionMode,
        nextChain: SelfHookChain,
        recoveryThis: Any?,
        recoveryArgs: Array<Any?>,
    ): Any? {
        if (nextChain.proceedCalled && t === nextChain.downstreamThrowable) {
            throw t
        }

        if (exceptionMode == ExceptionMode.PASSTHROUGH) {
            throw t
        }

        val hookerName = hooker.javaClass.name
        return if (!nextChain.proceedCalled) {
            errorLogger("Hooker [$hookerName] crashed before proceed. Skipping.", t)
            nextChain.internalProceed(recoveryThis, recoveryArgs)
        } else {
            errorLogger("Hooker [$hookerName] crashed after proceed. Restoring state.", t)
            nextChain.downstreamThrowable?.let { throw it }
            nextChain.downstreamResult
        }
    }

    companion object {
        private val defaultErrorLogger: (String, Throwable) -> Unit = { msg, tr ->
            Log.w("SelfHook", msg, tr)
        }
    }
}
