package dev.ujhhgtg.selfhook

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ujhhgtg.selfhook.SelfHook.ExceptionMode
import dev.ujhhgtg.selfhook.SelfHook.Invoker
import java.lang.reflect.InvocationTargetException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith

internal fun staticMultiply(a: Int, b: Int): Int = a * b

@RunWith(AndroidJUnit4::class)
class SelfHookInstrumentedTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun initSelfHook() {
            assertTrue("SelfHook.init() must succeed on arm64-v8a Android", SelfHook.init())
            assertTrue("SelfHook.init() must be idempotent", SelfHook.init())
            assertTrue(SelfHook.isInitialized)
        }
    }

    class Calculator(val label: String) {
        var count: Int = 0

        fun add(a: Int, b: Int): Int {
            count++
            return a + b
        }

        fun fail(): String {
            throw IllegalStateException("original failure")
        }

        companion object {
            @JvmStatic fun multiply(a: Int, b: Int): Int = a * b
        }
    }

    open class Parent(val tag: String) {
        open fun describe(): String = "parent:$tag"
    }

    class Child(tag: String) : Parent(tag) {
        val childMarker: String = "initialized"

        override fun describe(): String = "child:$tag"
    }

    class LazyClinitTarget {
        companion object {
            @JvmField var value: Int = 42
        }
    }

    @Test
    fun hookInstanceAndStaticMethodsWithPriorityAndUnhook() {
        val addMethod =
            Calculator::class
                .java
                .getDeclaredMethod(
                    "add",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
        val calc = Calculator("test")
        assertEquals(5, calc.add(2, 3))

        val lowHandle =
            SelfHook.hook(addMethod).setPriority(SelfHook.PRIORITY_LOWEST).intercept { chain ->
                (chain.proceed() as Int) * 10
            }

        val highHandle =
            SelfHook.hook(addMethod).setPriority(SelfHook.PRIORITY_HIGHEST).intercept { chain ->
                val a = chain.getArg(0) as Int
                val b = chain.getArg(1) as Int
                chain.proceed(arrayOf(a + 1, b + 1))
            }

        try {
            // high: (2+1, 3+1) -> origin: 7 -> low: 70
            assertEquals(70, calc.add(2, 3))
        } finally {
            highHandle.unhook()
            highHandle.unhook() // idempotent
            lowHandle.unhook()
        }

        assertEquals(5, calc.add(2, 3))

        val mulMethod =
            Class.forName("dev.ujhhgtg.selfhook.SelfHookInstrumentedTestKt")
                .getDeclaredMethod(
                    "staticMultiply",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
        val mulHandle = SelfHook.hook(mulMethod).intercept { 999 }
        try {
            assertEquals(999, staticMultiply(3, 4))
        } finally {
            mulHandle.unhook()
        }
        assertEquals(12, staticMultiply(3, 4))
    }

    @Test
    fun atomicReplacementByIdAndHandle() {
        val mulMethod =
            Class.forName("dev.ujhhgtg.selfhook.SelfHookInstrumentedTestKt")
                .getDeclaredMethod(
                    "staticMultiply",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
        val first = SelfHook.hook(mulMethod).setId("mul-fix").intercept { 100 }
        assertEquals("mul-fix", first.id)
        assertEquals(100, staticMultiply(2, 3))

        // Replace via same id
        val second = SelfHook.hook(mulMethod).setId("mul-fix").intercept { 200 }
        assertEquals(200, staticMultiply(2, 3))
        // Old handle is now invalid; unhook is a no-op and replaceHook throws
        first.unhook()
        assertEquals(200, staticMultiply(2, 3))
        assertThrows(IllegalStateException::class.java) { first.replaceHook { 300 } }

        // Replace via handle
        val third = second.replaceHook { 300 }
        try {
            assertEquals(300, staticMultiply(2, 3))
            assertThrows(IllegalStateException::class.java) { second.replaceHook { 400 } }
        } finally {
            third.unhook()
        }
        assertEquals(6, staticMultiply(2, 3))
    }

    @Test
    fun exceptionModesProtectiveAndPassthrough() {
        val addMethod =
            Calculator::class
                .java
                .getDeclaredMethod(
                    "add",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
        val calc = Calculator("exc")

        val protective =
            SelfHook.hook(addMethod).setExceptionMode(ExceptionMode.PROTECTIVE).intercept {
                throw RuntimeException("hook bug")
            }
        try {
            assertEquals(9, calc.add(4, 5))
        } finally {
            protective.unhook()
        }

        val passthrough =
            SelfHook.hook(addMethod).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept {
                throw IllegalArgumentException("explicit error")
            }
        try {
            assertThrows(IllegalArgumentException::class.java) { calc.add(4, 5) }
        } finally {
            passthrough.unhook()
        }
    }

    @Test
    fun hookConstructorAndUseCtorInvoker() {
        val ctor = Calculator::class.java.getDeclaredConstructor(String::class.java)
        val handle =
            SelfHook.hook(ctor).intercept { chain ->
                val label = chain.getArg(0) as String
                chain.proceed(arrayOf("hooked:$label"))
            }

        try {
            assertEquals("hooked:a", Calculator("a").label)

            val originInstance =
                SelfHook.getInvoker(ctor).setType(Invoker.Type.ORIGIN).newInstance("raw")
            assertEquals("raw", originInstance.label)

            val chainInstance =
                SelfHook.getInvoker(ctor).setType(Invoker.Type.Chain.FULL).newInstance("via-chain")
            assertEquals("hooked:via-chain", chainInstance.label)
        } finally {
            handle.unhook()
        }

        val parentCtor = Parent::class.java.getDeclaredConstructor(String::class.java)
        val specialChild =
            SelfHook.getInvoker(parentCtor).newInstanceSpecial(Child::class.java, "special")
        assertEquals("special", specialChild.tag)
        // Subclass constructor did not run, so childMarker stays null.
        assertEquals(null, specialChild.childMarker)
    }

    @Test
    fun methodInvokerSupportsOriginPartialChainAndInvokeSpecial() {
        val describeParent = Parent::class.java.getDeclaredMethod("describe")
        val describeChild = Child::class.java.getDeclaredMethod("describe")
        val child = Child("v")

        val hHigh =
            SelfHook.hook(describeChild).setPriority(100).intercept { chain ->
                "high(${chain.proceed()})"
            }
        val hLow =
            SelfHook.hook(describeChild).setPriority(10).intercept { chain ->
                "low(${chain.proceed()})"
            }

        try {
            assertEquals("high(low(child:v))", child.describe())

            val originResult =
                SelfHook.getInvoker(describeChild).setType(Invoker.Type.ORIGIN).invoke(child)
            assertEquals("child:v", originResult)

            val partialResult =
                SelfHook.getInvoker(describeChild).setType(Invoker.Type.Chain(50)).invoke(child)
            assertEquals("low(child:v)", partialResult)

            val specialResult =
                SelfHook.getInvoker(describeParent)
                    .setType(Invoker.Type.ORIGIN)
                    .invokeSpecial(child)
            assertEquals("parent:v", specialResult)
        } finally {
            hHigh.unhook()
            hLow.unhook()
        }

        val failMethod = Calculator::class.java.getDeclaredMethod("fail")
        val ite =
            assertThrows(InvocationTargetException::class.java) {
                SelfHook.getInvoker(failMethod).invoke(Calculator("f"))
            }
        assertNotNull(ite.cause)
        assertTrue(ite.cause is IllegalStateException)
    }

    @Test
    fun hookClassInitializerObservesClinit() {
        var clinitObserved = false
        val handle =
            SelfHook.hookClassInitializer(LazyClinitTarget::class.java).intercept { chain ->
                val result = chain.proceed()
                clinitObserved = true
                LazyClinitTarget.value = 100
                result
            }
        try {
            assertEquals(100, LazyClinitTarget.value)
            assertTrue(clinitObserved)
        } finally {
            handle.unhook()
        }
    }

    @Test
    fun deoptimizeReturnsBooleanWithoutCrashing() {
        val addMethod =
            Calculator::class
                .java
                .getDeclaredMethod(
                    "add",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
        SelfHook.deoptimize(addMethod)
    }
}
