package io.screenly.labs.gapless.internal

import io.screenly.labs.gapless.GaplessAsset

/**
 * How long a layer's cuts to an image, page or other asset that isn't a video take to reach the
 * screen, for committing a timed cut to one that much before its start time. Learned from staged
 * timed cuts only: a cut that had to load first says nothing about the next one.
 *
 * Video gets no lead. A clip starts moving when its cut is committed, so a lead starts it early,
 * and how long a clip takes to start varies by codec: on a TCL TV a lead learned from a slow HEVC
 * start put the next clip a third of a second ahead. The clip's timeline catches up a late start.
 */
internal class CutLead {
    private var leadMs = 0L

    fun leadMs(asset: GaplessAsset): Long = if (asset is GaplessAsset.Video) 0L else leadMs

    /** [item]'s timed cut took [latencyMs] from its commit to its start on screen. */
    fun learn(item: PlaybackItem, latencyMs: Long) {
        if (item is PlaybackItem.Video || latencyMs !in 0..MAX_LEAD_MS) return
        // A third of the newest measure, so one slow cut moves the lead only a little.
        leadMs = if (leadMs == 0L) latencyMs else (leadMs * 2 + latencyMs) / 3
    }

    internal companion object {
        /** A longer latency is a stall, not what the next cut will take. */
        const val MAX_LEAD_MS = 500L
    }
}
