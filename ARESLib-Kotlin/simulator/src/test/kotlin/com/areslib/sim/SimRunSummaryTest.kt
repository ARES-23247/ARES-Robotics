package com.areslib.sim

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SimRunSummaryTest {
    @Test
    fun alignedSamplesWrapHeadingAndIgnoreMissingFeedback() {
        val summary = SimRunSummary()
        val empty = JsonParser.parseString(summary.json()).asJsonObject
        assertTrue(empty["rmseX"].isJsonNull)
        assertTrue(empty["maxCurrentAmps"].isJsonNull)
        summary.observeError(Double.NaN, 1.0, 2.0)
        summary.observeError(1.0, -2.0, 2 * Math.PI - 0.02)
        summary.observeError(-1.0, 2.0, -2 * Math.PI + 0.02)
        summary.observeCurrent(3.5)
        summary.observeCurrent(Double.NaN)
        summary.observeCurrent(0.8)
        val result = JsonParser.parseString(summary.json()).asJsonObject
        assertEquals(2, result["sampleCount"].asInt)
        assertEquals(1.0, result["rmseX"].asDouble, 1e-6)
        assertEquals(2.0, result["rmseY"].asDouble, 1e-6)
        assertEquals(0.02, result["rmseHeading"].asDouble, 1e-6)
        assertEquals(3.5, result["maxCurrentAmps"].asDouble, 1e-6)
    }
}
