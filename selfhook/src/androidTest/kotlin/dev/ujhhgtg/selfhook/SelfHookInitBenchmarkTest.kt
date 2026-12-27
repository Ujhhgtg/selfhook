package dev.ujhhgtg.selfhook

import android.os.Bundle
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device initialization latency and memory benchmark for [SelfHook].
 *
 * Run standalone in a fresh process for cold-init measurements:
 * ```bash
 * adb shell am instrument -w -e class dev.ujhhgtg.selfhook.SelfHookInitBenchmarkTest \
 *     dev.ujhhgtg.selfhook.test/androidx.test.runner.AndroidJUnitRunner
 * ```
 */
@RunWith(AndroidJUnit4::class)
class SelfHookInitBenchmarkTest {
    private class Target {
        fun computeA(x: Int): Int = x + 1

        fun computeB(x: Int): Int = x * 2
    }

    @Test
    fun benchmarkColdInitAndFirstHook() {
        val wasInitialized = SelfHook.isInitialized
        val rssBeforeKb = readVmRssKb()

        val initStartNs = System.nanoTime()
        val ok = SelfHook.init()
        val initDurationNs = System.nanoTime() - initStartNs

        assertTrue("SelfHook.init() must succeed on arm64-v8a Android", ok)
        assertTrue(SelfHook.isInitialized)

        val rssAfterInitKb = readVmRssKb()

        val methodA = Target::class.java.getDeclaredMethod("computeA", Int::class.javaPrimitiveType)
        val methodB = Target::class.java.getDeclaredMethod("computeB", Int::class.javaPrimitiveType)

        val firstHookStartNs = System.nanoTime()
        val handleA = SelfHook.hook(methodA).intercept { chain -> (chain.proceed() as Int) + 10 }
        val firstHookDurationNs = System.nanoTime() - firstHookStartNs

        val secondHookStartNs = System.nanoTime()
        val handleB = SelfHook.hook(methodB).intercept { chain -> (chain.proceed() as Int) + 20 }
        val secondHookDurationNs = System.nanoTime() - secondHookStartNs

        val target = Target()
        try {
            assertEquals(16, target.computeA(5))
            assertEquals(30, target.computeB(5))
        } finally {
            handleA.unhook()
            handleB.unhook()
        }
        assertEquals(6, target.computeA(5))
        assertEquals(10, target.computeB(5))

        val initMs = initDurationNs / 1_000_000.0
        val firstHookMs = firstHookDurationNs / 1_000_000.0
        val secondHookMs = secondHookDurationNs / 1_000_000.0
        val rssDeltaKb =
            if (rssBeforeKb >= 0 && rssAfterInitKb >= 0) rssAfterInitKb - rssBeforeKb else -1L

        val summary =
            String.format(
                Locale.US,
                "cold=%b init=%.3fms firstHook=%.3fms secondHook=%.3fms rssBefore=%dKB rssAfter=%dKB rssDelta=%+dKB",
                !wasInitialized,
                initMs,
                firstHookMs,
                secondHookMs,
                rssBeforeKb,
                rssAfterInitKb,
                rssDeltaKb,
            )
        Log.i(TAG, summary)

        val status =
            Bundle().apply {
                putString("selfhook_benchmark", summary)
                putBoolean("cold", !wasInitialized)
                putDouble("init_ms", initMs)
                putDouble("first_hook_ms", firstHookMs)
                putDouble("second_hook_ms", secondHookMs)
                putLong("rss_delta_kb", rssDeltaKb)
            }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, status)
    }

    private fun readVmRssKb(): Long =
        runCatching {
                File("/proc/self/status").useLines { lines ->
                    lines
                        .firstOrNull { it.startsWith("VmRSS:") }
                        ?.removePrefix("VmRSS:")
                        ?.trim()
                        ?.split(Regex("\\s+"))
                        ?.firstOrNull()
                        ?.toLongOrNull() ?: -1L
                }
            }
            .getOrDefault(-1L)

    companion object {
        private const val TAG = "SelfHookBench"
    }
}
