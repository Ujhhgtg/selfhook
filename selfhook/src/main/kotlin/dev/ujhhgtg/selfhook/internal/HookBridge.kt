package dev.ujhhgtg.selfhook.internal

import androidx.annotation.Keep
import java.lang.reflect.Executable
import java.lang.reflect.InvocationTargetException

@Keep
internal object HookBridge {
    @JvmStatic external fun isInitialized(): Boolean

    @JvmStatic
    external fun hookMethod(
        hookMethod: Executable,
        hooker: Class<*>,
        priority: Int,
        callback: Any,
    ): Boolean

    @JvmStatic external fun unhookMethod(hookMethod: Executable, callback: Any): Boolean

    @JvmStatic
    external fun replaceCallback(
        hookMethod: Executable,
        oldCallback: Any,
        newCallback: Any,
        newPriority: Int,
    ): Boolean

    @JvmStatic external fun deoptimizeMethod(method: Executable): Boolean

    @JvmStatic
    @Throws(InstantiationException::class)
    external fun <T> allocateObject(clazz: Class<T>): T

    @JvmStatic
    @Throws(
        IllegalAccessException::class,
        IllegalArgumentException::class,
        InvocationTargetException::class,
    )
    external fun invokeOriginalMethod(method: Executable, thisObject: Any?, vararg args: Any?): Any?

    @JvmStatic
    @Throws(IllegalArgumentException::class, InvocationTargetException::class)
    external fun invokeOriginal(
        executable: Executable,
        shorty: CharArray,
        parameterTypes: Array<Class<*>>,
        declaringClass: Class<*>,
        isStatic: Boolean,
        nonVirtual: Boolean,
        thisObject: Any?,
        args: Array<Any?>?,
    ): Any?

    @JvmStatic external fun instanceOf(obj: Any?, clazz: Class<*>): Boolean

    @JvmStatic
    external fun callbackSnapshot(
        callbackClass: Class<*>,
        method: Executable,
    ): Array<Any?>?

    @JvmStatic external fun getArtMethod(executable: Executable): Long

    @JvmStatic
    external fun findStaticInitializer(
        clazz: Class<*>,
        artMethods: LongArray,
        artMethodSize: Long,
    ): Executable?
}
