package dev.ujhhgtg.selfhook

import dev.ujhhgtg.selfhook.internal.SelfHookInvocation
import java.math.BigInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfHookInvocationTest {
    open class Base {
        open fun greet(x: Int): CharSequence = "base:$x"

        fun nonOpen(): Int = 1

        private fun secret(): Int = 2

        companion object {
            @JvmStatic fun staticFn(a: Long, b: Double, c: Boolean, d: String?): Byte = 0
        }
    }

    class Derived : Base() {
        override fun greet(x: Int): String = "derived:$x"
    }

    @Test
    fun shortyMatchesMethodAndConstructorSignatures() {
        val staticMethod =
            Base::class
                .java
                .getDeclaredMethod(
                    "staticFn",
                    Long::class.javaPrimitiveType,
                    Double::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    String::class.java,
                )
        assertArrayEquals(
            charArrayOf('B', 'J', 'D', 'Z', 'L'),
            SelfHookInvocation.shortyOf(staticMethod, staticMethod.parameterTypes),
        )

        val ctor = Base::class.java.getDeclaredConstructor()
        assertArrayEquals(
            charArrayOf('V'),
            SelfHookInvocation.shortyOf(ctor, ctor.parameterTypes),
        )
    }

    @Test
    fun checkReceiverEnforcesStaticNullAndType() {
        val instanceMethod = Base::class.java.getDeclaredMethod("nonOpen")
        val staticMethod =
            Base::class
                .java
                .getDeclaredMethod(
                    "staticFn",
                    Long::class.javaPrimitiveType,
                    Double::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    String::class.java,
                )

        assertNull(SelfHookInvocation.checkReceiver(staticMethod, true, "ignored"))
        assertThrows(NullPointerException::class.java) {
            SelfHookInvocation.checkReceiver(instanceMethod, false, null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SelfHookInvocation.checkReceiver(instanceMethod, false, "wrong-type")
        }
        val b = Derived()
        assertEquals(b, SelfHookInvocation.checkReceiver(instanceMethod, false, b))
    }

    @Test
    fun coerceArgumentsHandlesWideningAndRejectsInvalidValues() {
        val fn =
            Base::class
                .java
                .getDeclaredMethod(
                    "staticFn",
                    Long::class.javaPrimitiveType,
                    Double::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    String::class.java,
                )

        val coerced =
            SelfHookInvocation.coerceArguments(
                fn,
                fn.parameterTypes,
                arrayOf<Any?>(7.toByte(), 3.5f, true, null),
            )
        assertEquals(7L, coerced[0])
        assertEquals(3.5, coerced[1])
        assertEquals(true, coerced[2])
        assertNull(coerced[3])

        // Wrong arg count
        assertThrows(IllegalArgumentException::class.java) {
            SelfHookInvocation.coerceArguments(fn, fn.parameterTypes, arrayOf(1L))
        }
        // Null for primitive
        assertThrows(IllegalArgumentException::class.java) {
            SelfHookInvocation.coerceArguments(
                fn,
                fn.parameterTypes,
                arrayOf<Any?>(null, 1.0, true, null),
            )
        }
        // Narrowing rejected (Double -> Long)
        assertThrows(IllegalArgumentException::class.java) {
            SelfHookInvocation.coerceArguments(
                fn,
                fn.parameterTypes,
                arrayOf<Any?>(1.0, 1.0, true, null),
            )
        }
        // Non-wrapper Number rejected
        assertThrows(IllegalArgumentException::class.java) {
            SelfHookInvocation.coerceArguments(
                fn,
                fn.parameterTypes,
                arrayOf<Any?>(BigInteger.ONE, 1.0, true, null),
            )
        }
    }

    @Test
    fun resolvesVirtualOverrideIncludingCovariantBridge() {
        val baseGreet = Base::class.java.getDeclaredMethod("greet", Int::class.javaPrimitiveType)
        val nonOpen = Base::class.java.getDeclaredMethod("nonOpen")
        val secret = Base::class.java.getDeclaredMethod("secret")

        assertTrue(SelfHookInvocation.canBeOverridden(baseGreet))
        assertFalse(SelfHookInvocation.canBeOverridden(nonOpen))
        assertFalse(SelfHookInvocation.canBeOverridden(secret))

        val override =
            SelfHookInvocation.virtualTargetOf(
                baseGreet,
                baseGreet.parameterTypes,
                Derived::class.java,
            )
        // Covariant return compiles a synthetic bridge returning CharSequence in Derived.
        assertEquals(Derived::class.java, override?.declaringClass)
        assertEquals(CharSequence::class.java, override?.returnType)
    }
}
