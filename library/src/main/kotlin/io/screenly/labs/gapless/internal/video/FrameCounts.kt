package io.screenly.labs.gapless.internal.video

import androidx.media3.exoplayer.DecoderCounters
import java.util.UUID

/**
 * How many frames each slot's clip had rendered, dropped and skipped, for [probe]. A player's
 * decoder counters run on across the clips it plays, so each clip counts from where they stood
 * when it was loaded. Does nothing without a probe. Main thread only.
 */
internal class FrameCounts(private val probe: VideoProbe?) {

    /** The counters each slot's clip started from, and the counters they were read from. */
    private val from = Array(2) { IntArray(3) }
    private val of = arrayOfNulls<DecoderCounters>(2)

    /** Whether each slot's clip has counts still to report. */
    private val due = BooleanArray(2)

    /** The clip now in [slot] counts its frames from [counters] as they stand. */
    fun start(slot: Int, counters: DecoderCounters?) {
        if (probe == null) return
        counters?.ensureUpdated()
        of[slot] = counters
        due[slot] = true
        from[slot][0] = counters?.renderedOutputBufferCount ?: 0
        from[slot][1] = counters?.droppedBufferCount ?: 0
        from[slot][2] = counters?.skippedOutputBufferCount ?: 0
    }

    /** Reports the counts of the clip [playbackId] that is leaving [slot], read from [counters]. */
    fun report(slot: Int, playbackId: UUID?, counters: DecoderCounters?) {
        if (probe == null || !due[slot]) return
        due[slot] = false
        val id = playbackId ?: return
        counters ?: return
        counters.ensureUpdated()
        // Counters made since the clip was loaded start from zero.
        val start = if (counters === of[slot]) from[slot] else IntArray(3)
        probe.frameCounts(
            id,
            rendered = counters.renderedOutputBufferCount - start[0],
            dropped = counters.droppedBufferCount - start[1],
            skipped = counters.skippedOutputBufferCount - start[2],
            maxConsecutiveDropped = counters.maxConsecutiveDroppedBufferCount,
        )
        of[slot] = null
    }
}
