@file:OptIn(GaplessDiagnosticsApi::class, UnstableApi::class)

package io.screenly.labs.gapless.internal.video

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderCounters
import io.screenly.labs.gapless.GaplessDiagnostics
import io.screenly.labs.gapless.GaplessDiagnosticsApi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class FrameCountsTest {

    private val reported = mutableListOf<List<Any>>()
    private val counts = FrameCounts(VideoProbe(object : GaplessDiagnostics {
        override fun onVideoFrameCounts(playbackId: UUID, rendered: Int, dropped: Int, skipped: Int, maxConsecutiveDropped: Int) {
            reported += listOf(playbackId, rendered, dropped, skipped, maxConsecutiveDropped)
        }
    }))

    private fun counters(rendered: Int, dropped: Int, skipped: Int) = DecoderCounters().apply {
        renderedOutputBufferCount = rendered
        droppedBufferCount = dropped
        skippedOutputBufferCount = skipped
    }

    @Test
    fun `a clip counts from where its player's counters stood when it was loaded`() {
        val c = counters(rendered = 100, dropped = 4, skipped = 1)
        counts.start(0, c)
        c.renderedOutputBufferCount = 160
        c.droppedBufferCount = 6
        c.maxConsecutiveDroppedBufferCount = 2
        val id = UUID.randomUUID()

        counts.report(0, id, c)

        assertEquals(listOf(listOf<Any>(id, 60, 2, 0, 2)), reported)
    }

    @Test
    fun `counters made since the clip was loaded count from zero`() {
        counts.start(1, counters(rendered = 100, dropped = 4, skipped = 1))
        val id = UUID.randomUUID()

        counts.report(1, id, counters(rendered = 30, dropped = 1, skipped = 0))

        assertEquals(listOf(listOf<Any>(id, 30, 1, 0, 0)), reported)
    }

    @Test
    fun `a clip's counts are reported once, and not without a probe`() {
        val c = counters(rendered = 0, dropped = 0, skipped = 0)
        counts.start(0, c)
        counts.report(0, UUID.randomUUID(), c)
        counts.report(0, UUID.randomUUID(), c)
        assertEquals(1, reported.size)

        val silent = FrameCounts(null)
        silent.start(0, c)
        silent.report(0, UUID.randomUUID(), c)
        assertTrue(reported.size == 1)
    }
}
