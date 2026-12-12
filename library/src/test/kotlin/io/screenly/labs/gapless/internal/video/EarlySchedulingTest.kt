package io.screenly.labs.gapless.internal.video

import org.junit.Assert.assertEquals
import org.junit.Test

class EarlySchedulingTest {
    @Test
    fun `whole refreshes at common rates`() {
        assertEquals(100_000L, earlySchedulingUs(60f))
        assertEquals(100_000L, earlySchedulingUs(50f))
        assertEquals(100_000L, earlySchedulingUs(30f))
        assertEquals(120_000L, earlySchedulingUs(25f))
        assertEquals(125_000L, earlySchedulingUs(24f))
    }

    @Test
    fun `fractional rates round to whole refreshes`() {
        // 59.94 Hz: six refreshes of 16683 us.
        assertEquals(100_100L, earlySchedulingUs(59.94f))
        // 120 Hz: twelve refreshes.
        assertEquals(100_000L, earlySchedulingUs(120f))
    }

    @Test
    fun `an unreadable rate falls back to 60 Hz`() {
        assertEquals(100_000L, earlySchedulingUs(0f))
        assertEquals(100_000L, earlySchedulingUs(Float.NaN))
    }
}
