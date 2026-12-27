package dev.ujhhgtg.selfhook.internal

import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Receiver checks, argument widening/coercion, JNI shorty derivation, and virtual override
 * resolution mirroring `java.lang.reflect.Method#invoke` semantics.
 */
internal object SelfHookInvocation {
    fun shortyOf(executable: Executable, parameterTypes: Array<Class<*>>): CharArray {
        val shorty = CharArray(parameterTypes.size + 1)
        shorty[0] = shortyOf(if (executable is Method) executable.returnType else Void.TYPE)
        for (i in parameterTypes.indices) {
            shorty[i + 1] = shortyOf(parameterTypes[i])
        }
        return shorty
    }

    private fun shortyOf(type: Class<*>): Char =
        when (type) {
            Int::class.javaPrimitiveType -> 'I'
            Long::class.javaPrimitiveType -> 'J'
            Float::class.javaPrimitiveType -> 'F'
            Double::class.javaPrimitiveType -> 'D'
            Boolean::class.javaPrimitiveType -> 'Z'
            Byte::class.javaPrimitiveType -> 'B'
            Char::class.javaPrimitiveType -> 'C'
            Short::class.javaPrimitiveType -> 'S'
            Void.TYPE -> 'V'
            else -> 'L'
        }

    fun checkReceiver(executable: Executable, isStatic: Boolean, thisObject: Any?): Any? {
        if (isStatic) return null
        if (thisObject == null) throw NullPointerException("null receiver")
        if (!executable.declaringClass.isInstance(thisObject)) {
            throw IllegalArgumentException(
                "Expected receiver of type ${executable.declaringClass.typeName}, " +
                    "but got ${thisObject.javaClass.typeName}",
            )
        }
        return thisObject
    }

    fun canBeOverridden(method: Method): Boolean {
        val modifiers = method.modifiers
        if (Modifier.isStatic(modifiers) || Modifier.isPrivate(modifiers)) return false
        if (Modifier.isFinal(modifiers)) return false
        return !Modifier.isFinal(method.declaringClass.modifiers)
    }

    fun virtualTargetOf(
        method: Method,
        parameterTypes: Array<Class<*>>,
        receiverClass: Class<*>,
    ): Method? {
        val declaringClass = method.declaringClass
        if (!declaringClass.isAssignableFrom(receiverClass)) return null

        val classes = ArrayList<Class<*>>(4)
        var clazz: Class<*>? = receiverClass
        while (clazz != null && clazz !== declaringClass) {
            classes.add(clazz)
            clazz = clazz.superclass
        }

        var current = method
        for (i in classes.size - 1 downTo 0) {
            current = declaredOverrideIn(classes[i], current, parameterTypes) ?: current
        }
        return if (current === method) null else current
    }

    private fun declaredOverrideIn(
        clazz: Class<*>,
        inherited: Method,
        parameterTypes: Array<Class<*>>,
    ): Method? {
        for (candidate in clazz.declaredMethods) {
            if (candidate.name != inherited.name) continue
            if (candidate.returnType !== inherited.returnType) continue
            if (candidate.parameterCount != parameterTypes.size) continue
            if (!candidate.parameterTypes.contentEquals(parameterTypes)) continue

            val modifiers = candidate.modifiers
            if (Modifier.isStatic(modifiers) || Modifier.isPrivate(modifiers)) return null
            return if (overrides(inherited, clazz)) candidate else null
        }
        return null
    }

    private fun overrides(inherited: Method, subclass: Class<*>): Boolean {
        val modifiers = inherited.modifiers
        if (Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers)) return true
        val owner = inherited.declaringClass
        return owner.classLoader === subclass.classLoader &&
            packageNameOf(owner) == packageNameOf(subclass)
    }

    private fun packageNameOf(clazz: Class<*>): String {
        val name = clazz.name
        val lastDot = name.lastIndexOf('.')
        return if (lastDot < 0) "" else name.substring(0, lastDot)
    }

    fun coerceArguments(
        executable: Executable,
        parameterTypes: Array<Class<*>>,
        args: Array<out Any?>,
    ): Array<Any?> {
        if (args.size != parameterTypes.size) {
            throw IllegalArgumentException(
                "Wrong number of arguments; expected ${parameterTypes.size}, got ${args.size}",
            )
        }
        return Array(args.size) { i -> coerce(executable, parameterTypes[i], args[i], i) }
    }

    private fun coerce(executable: Executable, type: Class<*>, value: Any?, index: Int): Any? {
        if (!type.isPrimitive) {
            if (value != null && !type.isInstance(value)) {
                throw mismatch(executable, index, type, value)
            }
            return value
        }
        if (value == null) throw mismatch(executable, index, type, null)
        val widened: Any? =
            when (type) {
                Boolean::class.javaPrimitiveType -> value as? Boolean
                Char::class.javaPrimitiveType -> value as? Char
                Byte::class.javaPrimitiveType -> value as? Byte
                Short::class.javaPrimitiveType ->
                    when (value) {
                        is Byte -> value.toShort()
                        is Short -> value
                        else -> null
                    }
                Int::class.javaPrimitiveType ->
                    when (value) {
                        is Byte -> value.toInt()
                        is Short -> value.toInt()
                        is Char -> value.code
                        is Int -> value
                        else -> null
                    }
                Long::class.javaPrimitiveType ->
                    when (value) {
                        is Byte -> value.toLong()
                        is Short -> value.toLong()
                        is Char -> value.code.toLong()
                        is Int -> value.toLong()
                        is Long -> value
                        else -> null
                    }
                Float::class.javaPrimitiveType ->
                    when (value) {
                        is Byte -> value.toFloat()
                        is Short -> value.toFloat()
                        is Char -> value.code.toFloat()
                        is Int -> value.toFloat()
                        is Long -> value.toFloat()
                        is Float -> value
                        else -> null
                    }
                Double::class.javaPrimitiveType ->
                    when (value) {
                        is Byte -> value.toDouble()
                        is Short -> value.toDouble()
                        is Char -> value.code.toDouble()
                        is Int -> value.toDouble()
                        is Long -> value.toDouble()
                        is Float -> value.toDouble()
                        is Double -> value
                        else -> null
                    }
                else -> null
            }
        return widened ?: throw mismatch(executable, index, type, value)
    }

    private fun mismatch(
        executable: Executable,
        index: Int,
        type: Class<*>,
        value: Any?,
    ): IllegalArgumentException =
        IllegalArgumentException(
            "method ${prettyMethod(executable)} argument ${index + 1} has type " +
                "${type.typeName}, got ${value?.javaClass?.typeName ?: "null"}",
        )

    private fun prettyMethod(executable: Executable): String {
        val name = if (executable is Constructor<*>) "<init>" else executable.name
        return "${executable.declaringClass.typeName}.$name"
    }
}
