package io.screenly.labs.gapless.internal

import io.screenly.labs.gapless.GaplessClock

/**
 * A clip's position should be zero at [startAtMs] on [clock]. With [loop] the clip repeats on
 * the same timeline: once started, its position is the time since then modulo its length.
 */
internal class VideoTimeline(val clock: GaplessClock, val startAtMs: Long, val loop: Boolean = false) {
    /**
     * Where the clip should be now, in milliseconds; below zero before its start. [durationMs] is
     * the clip's length, or 0 or less if not known, in which case a looping clip is taken not to
     * have wrapped yet.
     */
    fun expectedPositionMs(durationMs: Long = 0L): Long = expectedPositionAt(clock.nowMs(), durationMs)

    fun expectedPositionAt(nowMs: Long, durationMs: Long = 0L): Long {
        val sinceStart = nowMs - startAtMs
        return if (loop && durationMs > 0 && sinceStart >= 0) Math.floorMod(sinceStart, durationMs) else sinceStart
    }
}
