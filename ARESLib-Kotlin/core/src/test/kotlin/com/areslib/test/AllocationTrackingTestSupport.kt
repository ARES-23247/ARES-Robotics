package com.areslib.test

import com.sun.management.ThreadMXBean
import org.junit.jupiter.api.Assumptions
import java.lang.management.ManagementFactory

/**
 * Resolves and enables HotSpot per-thread allocation tracking for zero-GC regression tests.
 *
 * When `-ParesRequireAllocationTracking=true` is passed (as in CI), an unsupported or disabled
 * allocation tracker fails loudly with [AssertionError] instead of silently passing or skipping.
 */
internal object AllocationTrackingTestSupport {
    private const val REQUIRE_PROPERTY = "ares.requireAllocationTracking"

    fun requireBean(): ThreadMXBean {
        val strict = java.lang.Boolean.getBoolean(REQUIRE_PROPERTY)
        val rawBean = ManagementFactory.getThreadMXBean()
        val bean = rawBean as? ThreadMXBean
            ?: failOrSkip(strict, "com.sun.management.ThreadMXBean is unavailable on this JVM (${rawBean::class.java.name}).")
        if (!bean.isThreadAllocatedMemorySupported) {
            failOrSkip(strict, "Thread allocated memory measurement is not supported by this JVM.")
        }
        if (!bean.isThreadAllocatedMemoryEnabled) {
            bean.isThreadAllocatedMemoryEnabled = true
        }
        if (!bean.isThreadAllocatedMemoryEnabled) {
            failOrSkip(strict, "Thread allocated memory measurement could not be enabled on this JVM.")
        }
        return bean
    }

    private fun failOrSkip(strict: Boolean, reason: String): Nothing {
        if (strict) {
            throw AssertionError("Thread allocation tracking is required (-ParesRequireAllocationTracking=true): $reason")
        }
        Assumptions.assumeTrue(false, reason)
        throw IllegalStateException("Unreachable after failed assumption: $reason")
    }
}
