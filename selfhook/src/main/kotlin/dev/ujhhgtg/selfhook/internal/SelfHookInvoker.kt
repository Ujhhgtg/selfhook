package dev.ujhhgtg.selfhook.internal

import android.util.Log
import dev.ujhhgtg.selfhook.SelfHook.CtorInvoker
import dev.ujhhgtg.selfhook.SelfHook.Invoker
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

internal abstract class BaseInvoker<T : Invoker<T, U>, U : Executable>(
    protected val executable: U,
) : InvokerEntry<T, U> {
    protected var type: Invoker.Type = Invoker.Type.Chain.FULL

    protected val parameterTypes: Array<Class<*>> = executable.parameterTypes
    private val shorty: CharArray = SelfHookInvocation.shortyOf(executable, parameterTypes)
    protected val declaringClass: Class<*> = executable.declaringClass
    private val isStatic: Boolean = Modifier.isStatic(executable.modifiers)

    @Suppress("UNCHECKED_CAST")
    override fun setType(type: Invoker.Type): T {
        this.type = type
        return this as T
    }

    @Throws(InvocationTargetException::class, IllegalArgumentException::class)
    protected fun proceedInvocation(
        thisObject: Any?,
        args: Array<out Any?>,
        nonVirtual: Boolean,
        type: Invoker.Type = this.type,
        onReceiver: (Any?) -> Unit = {},
    ): Any? {
        val receiver = SelfHookInvocation.checkReceiver(executable, isStatic, thisObject)
        val actualArgs = SelfHookInvocation.coerceArguments(executable, parameterTypes, args)

        fun dispatch(tObj: Any?, tArgs: Array<Any?>): Any? {
            onReceiver(tObj)
            return HookBridge.invokeOriginal(
                executable = executable,
                shorty = shorty,
                parameterTypes = parameterTypes,
                declaringClass = declaringClass,
                isStatic = isStatic,
                nonVirtual = nonVirtual,
                thisObject = tObj,
                args = tArgs,
            )
        }

        return when (val currentType = type) {
            is Invoker.Type.Origin -> dispatch(receiver, actualArgs)
            is Invoker.Type.Chain -> {
                @Suppress("UNCHECKED_CAST")
                val allHooks =
                    HookBridge.callbackSnapshot(SelfHookRecord::class.java, executable)
                        as? Array<SelfHookRecord> ?: return dispatch(receiver, actualArgs)

                val filteredHooks =
                    allHooks.filter { it.priority <= currentType.maxPriority }.toTypedArray()

                val runOriginal: (Any?, Array<Any?>) -> Any? = { tObj, tArgs ->
                    try {
                        dispatch(tObj, tArgs)
                    } catch (e: InvocationTargetException) {
                        throw e.cause ?: e
                    }
                }

                val chain =
                    SelfHookChain(
                        executable = executable,
                        thisObject = receiver,
                        rawArgs = actualArgs,
                        hooks = filteredHooks,
                        hookIndex = 0,
                        terminal = runOriginal,
                    )
                try {
                    chain.proceed()
                } catch (t: Throwable) {
                    throw InvocationTargetException(t)
                }
            }
        }
    }
}

internal class SelfHookMethodInvoker(method: Method) :
    BaseInvoker<SelfHookMethodInvoker, Method>(method) {

    private class Resolution(val receiverClass: Class<*>, val target: SelfHookMethodInvoker)

    private val overridable: Boolean = SelfHookInvocation.canBeOverridden(method)

    @Volatile private var resolved: Resolution? = null

    @Throws(InvocationTargetException::class, IllegalArgumentException::class)
    override fun invokeWith(thisObject: Any?, args: Array<Any?>): Any? =
        virtualTarget(thisObject).runChain(thisObject, args, type)

    @Throws(InvocationTargetException::class, IllegalArgumentException::class)
    override fun invokeSpecialWith(thisObject: Any?, args: Array<Any?>): Any? =
        proceedInvocation(thisObject, args, nonVirtual = true)

    @Throws(InvocationTargetException::class, IllegalArgumentException::class)
    private fun runChain(thisObject: Any?, args: Array<Any?>, type: Invoker.Type): Any? =
        proceedInvocation(thisObject, args, nonVirtual = false, type = type)

    private fun virtualTarget(thisObject: Any?): SelfHookMethodInvoker {
        if (!overridable || thisObject == null || type is Invoker.Type.Origin) return this
        val receiverClass = thisObject.javaClass
        if (receiverClass === declaringClass) return this

        val cached = resolved
        if (cached != null && cached.receiverClass === receiverClass) return cached.target

        val override =
            try {
                SelfHookInvocation.virtualTargetOf(executable, parameterTypes, receiverClass)
            } catch (e: LinkageError) {
                Log.w(
                    "SelfHook",
                    "Cannot resolve override of $executable for $receiverClass",
                    e,
                )
                return this
            }

        val target = override?.let(::SelfHookMethodInvoker) ?: this
        resolved = Resolution(receiverClass, target)
        return target
    }
}

internal class SelfHookCtorInvoker<T : Any>(constructor: Constructor<T>) :
    BaseInvoker<CtorInvoker<T>, Constructor<T>>(constructor), InvokerEntry.Ctor<T> {

    @Throws(InvocationTargetException::class, IllegalArgumentException::class)
    override fun invokeWith(thisObject: Any?, args: Array<Any?>): Any? {
        proceedInvocation(thisObject, args, nonVirtual = true)
        return null
    }

    @Throws(InvocationTargetException::class, IllegalArgumentException::class)
    override fun invokeSpecialWith(thisObject: Any?, args: Array<Any?>): Any? {
        proceedInvocation(thisObject, args, nonVirtual = true)
        return null
    }

    @Suppress("UNCHECKED_CAST")
    @Throws(
        InvocationTargetException::class,
        IllegalArgumentException::class,
        InstantiationException::class,
    )
    override fun newInstanceWith(args: Array<Any?>): T {
        val allocated = HookBridge.allocateObject(executable.declaringClass)
        var initialized: Any? = allocated
        proceedInvocation(allocated, args, nonVirtual = true) { initialized = it }
        return initialized as T
    }

    @Suppress("UNCHECKED_CAST")
    @Throws(
        InvocationTargetException::class,
        IllegalArgumentException::class,
        InstantiationException::class,
    )
    override fun <V : Any> newInstanceSpecialWith(subClass: Class<V>, args: Array<Any?>): V {
        if (!executable.declaringClass.isAssignableFrom(subClass)) {
            throw IllegalArgumentException(
                "$subClass is not inherited from ${executable.declaringClass}",
            )
        }
        val allocated = HookBridge.allocateObject(subClass)
        var initialized: Any? = allocated
        proceedInvocation(allocated, args, nonVirtual = true) { initialized = it }
        return (if (subClass.isInstance(initialized)) initialized else allocated) as V
    }
}
