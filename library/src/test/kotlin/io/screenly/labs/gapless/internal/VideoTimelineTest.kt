package io.screenly.labs.gapless.internal

import io.screenly.labs.gapless.GaplessClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class VideoTimelineTest {
    private val clock = GaplessClock { 0L }

    @Test
    fun `a looping timeline wraps at the clip's length once started`() {
        val t = VideoTimeline(clock, startAtMs = 1_000L, loop = true)
        assertEquals(500L, t.expectedPositionAt(1_500L, durationMs = 10_000L))
        assertEquals(2_000L, t.expectedPositionAt(33_000L, durationMs = 10_000L))
    }

    @Test
    fun `before its start a looping timeline is below zero, and unknown length doesn't wrap`() {
        val t = VideoTimeline(clock, startAtMs = 1_000L, loop = true)
        assertEquals(-400L, t.expectedPositionAt(600L, durationMs = 10_000L))
        assertEquals(32_000L, t.expectedPositionAt(33_000L, durationMs = 0L))
    }

    @Test
    fun `a timeline that doesn't loop never wraps`() {
        val t = VideoTimeline(clock, startAtMs = 1_000L)
        assertEquals(32_000L, t.expectedPositionAt(33_000L, durationMs = 10_000L))
    }
}
