package dev.ujhhgtg.selfhook

import dev.ujhhgtg.selfhook.SelfHook.ExceptionMode
import dev.ujhhgtg.selfhook.internal.SelfHookChain
import dev.ujhhgtg.selfhook.internal.SelfHookRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfHookChainTest {
    private class SampleTarget {
        fun compute(a: Int, b: String): String = "$a:$b"
    }

    private val method =
        SampleTarget::class
            .java
            .getDeclaredMethod(
                "compute",
                Int::class.javaPrimitiveType,
                String::class.java,
            )

    @Test
    fun runsInterceptorsInOrderAndExposesImmutableArgs() {
        val events = mutableListOf<String>()
        val target = SampleTarget()
        val hooks =
            arrayOf(
                SelfHookRecord(
                    hooker = { chain ->
                        assertSame(method, chain.executable)
                        assertSame(target, chain.thisObject)
                        assertEquals(listOf(1, "x"), chain.args)
                        assertEquals(1, chain.getArg(0))
                        assertEquals("x", chain.getArg(1))
                        assertThrows(UnsupportedOperationException::class.java) {
                            @Suppress("UNCHECKED_CAST")
                            (chain.args as MutableList<Any?>).add("mutated")
                        }
                        events.add("first-before")
                        val res = chain.proceed(arrayOf(2, "y"))
                        events.add("first-after:$res")
                        "wrapped($res)"
                    },
                    priority = 100,
                    exceptionMode = ExceptionMode.PROTECTIVE,
                    id = null,
                ),
                SelfHookRecord(
                    hooker = { chain ->
                        events.add("second-before:${chain.getArg(0)}:${chain.getArg(1)}")
                        val res = chain.proceed()
                        events.add("second-after:$res")
                        "$res!"
                    },
                    priority = 50,
                    exceptionMode = ExceptionMode.PROTECTIVE,
                    id = null,
                ),
            )

        val chain =
            SelfHookChain(
                executable = method,
                thisObject = target,
                rawArgs = arrayOf(1, "x"),
                hooks = hooks,
                hookIndex = 0,
                terminal = { obj, args ->
                    events.add("origin")
                    (obj as SampleTarget).compute(args[0] as Int, args[1] as String)
                },
                errorLogger = { _, _ -> },
            )

        assertEquals("wrapped(2:y!)", chain.proceed())
        assertEquals(
            listOf(
                "first-before",
                "second-before:2:y",
                "origin",
                "second-after:2:y",
                "first-after:2:y!",
            ),
            events,
        )
    }

    @Test
    fun proceedWithReplacesReceiverAndArgs() {
        val original = SampleTarget()
        val replacement = SampleTarget()
        var observedThis: Any? = null

        val hooks =
            arrayOf(
                SelfHookRecord(
                    hooker = { chain -> chain.proceedWith(replacement, arrayOf(42, "ok")) },
                    priority = 50,
                    exceptionMode = ExceptionMode.PROTECTIVE,
                    id = null,
                ),
            )
        val chain =
            SelfHookChain(
                executable = method,
                thisObject = original,
                rawArgs = arrayOf(1, "no"),
                hooks = hooks,
                hookIndex = 0,
                terminal = { obj, args ->
                    observedThis = obj
                    (obj as SampleTarget).compute(args[0] as Int, args[1] as String)
                },
                errorLogger = { _, _ -> },
            )

        assertEquals("42:ok", chain.proceed())
        assertSame(replacement, observedThis)
    }

    @Test
    fun shortCircuitSkipsDownstreamAndOrigin() {
        var originCalled = false
        val hooks =
            arrayOf(
                SelfHookRecord(
                    hooker = { "short" },
                    priority = 50,
                    exceptionMode = ExceptionMode.PROTECTIVE,
                    id = null,
                ),
            )
        val chain =
            SelfHookChain(
                executable = method,
                thisObject = SampleTarget(),
                rawArgs = arrayOf(1, "x"),
                hooks = hooks,
                hookIndex = 0,
                terminal = { _, _ ->
                    originCalled = true
                    "origin"
                },
                errorLogger = { _, _ -> },
            )

        assertEquals("short", chain.proceed())
        assertTrue(!originCalled)
    }

    @Test
    fun protectiveModeRecoversCrashBeforeProceed() {
        val logged = mutableListOf<Throwable>()
        val hooks =
            arrayOf(
                SelfHookRecord(
                    hooker = { throw IllegalStateException("bug before proceed") },
                    priority = 50,
                    exceptionMode = ExceptionMode.PROTECTIVE,
                    id = null,
                ),
            )
        val chain =
            SelfHookChain(
                executable = method,
                thisObject = SampleTarget(),
                rawArgs = arrayOf(7, "ok"),
                hooks = hooks,
                hookIndex = 0,
                terminal = { obj, args ->
                    (obj as SampleTarget).compute(args[0] as Int, args[1] as String)
                },
                errorLogger = { _, tr -> logged.add(tr) },
            )

        assertEquals("7:ok", chain.proceed())
        assertEquals(1, logged.size)
        assertTrue(logged[0] is IllegalStateException)
    }

    @Test
    fun protectiveModeRestoresDownstreamResultAfterProceedCrash() {
        val logged = mutableListOf<Throwable>()
        val hooks =
            arrayOf(
                SelfHookRecord(
                    hooker = { chain ->
                        chain.proceed()
                        throw IllegalStateException("bug after proceed")
                    },
                    priority = 50,
                    exceptionMode = ExceptionMode.PROTECTIVE,
                    id = null,
                ),
            )
        val chain =
            SelfHookChain(
                executable = method,
                thisObject = SampleTarget(),
                rawArgs = arrayOf(9, "res"),
                hooks = hooks,
                hookIndex = 0,
                terminal = { obj, args ->
                    (obj as SampleTarget).compute(args[0] as Int, args[1] as String)
                },
                errorLogger = { _, tr -> logged.add(tr) },
            )

        assertEquals("9:res", chain.proceed())
        assertEquals(1, logged.size)
    }

    @Test
    fun protectiveModePropagatesDownstreamThrowableUnchanged() {
        val originFailure = IllegalArgumentException("from origin")
        val logged = mutableListOf<Throwable>()
        val hooks =
            arrayOf(
                SelfHookRecord(
                    hooker = { chain -> chain.proceed() },
                    priority = 50,
                    exceptionMode = ExceptionMode.PROTECTIVE,
                    id = null,
                ),
            )
        val chain =
            SelfHookChain(
                executable = method,
                thisObject = SampleTarget(),
                rawArgs = arrayOf(0, "err"),
                hooks = hooks,
                hookIndex = 0,
                terminal = { _, _ -> throw originFailure },
                errorLogger = { _, tr -> logged.add(tr) },
            )

        val thrown = assertThrows(IllegalArgumentException::class.java) { chain.proceed() }
        assertSame(originFailure, thrown)
        assertTrue(logged.isEmpty())
    }

    @Test
    fun protectiveModeRestoresDownstreamThrowableWhenAfterHookCrashes() {
        val originFailure = IllegalArgumentException("from origin")
        val logged = mutableListOf<Throwable>()
        val hooks =
            arrayOf(
                SelfHookRecord(
                    hooker = { chain ->
                        try {
                            chain.proceed()
                        } finally {
                            throw IllegalStateException("after crash")
                        }
                    },
                    priority = 50,
                    exceptionMode = ExceptionMode.PROTECTIVE,
                    id = null,
                ),
            )
        val chain =
            SelfHookChain(
                executable = method,
                thisObject = SampleTarget(),
                rawArgs = arrayOf(0, "err"),
                hooks = hooks,
                hookIndex = 0,
                terminal = { _, _ -> throw originFailure },
                errorLogger = { _, tr -> logged.add(tr) },
            )

        val thrown = assertThrows(IllegalArgumentException::class.java) { chain.proceed() }
        assertSame(originFailure, thrown)
        assertEquals(1, logged.size)
    }

    @Test
    fun passthroughModePropagatesHookerException() {
        val hookFailure = RuntimeException("passthrough error")
        val hooks =
            arrayOf(
                SelfHookRecord(
                    hooker = { throw hookFailure },
                    priority = 50,
                    exceptionMode = ExceptionMode.PASSTHROUGH,
                    id = null,
                ),
            )
        val chain =
            SelfHookChain(
                executable = method,
                thisObject = SampleTarget(),
                rawArgs = arrayOf(1, "x"),
                hooks = hooks,
                hookIndex = 0,
                terminal = { _, _ -> "never" },
                errorLogger = { _, _ -> },
            )

        val thrown = assertThrows(RuntimeException::class.java) { chain.proceed() }
        assertSame(hookFailure, thrown)
    }

    @Test
    fun emptyHooksInvokeTerminalDirectly() {
        val chain =
            SelfHookChain(
                executable = method,
                thisObject = null,
                rawArgs = emptyArray(),
                hooks = emptyArray(),
                hookIndex = 0,
                terminal = { _, _ -> null },
                errorLogger = { _, _ -> },
            )
        assertNull(chain.proceed())
    }
}
