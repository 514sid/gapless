package io.screenly.labs.gapless

/**
 * Where a video should be at any moment, on the controller's [GaplessClock]: its position is zero
 * at [startAtMs]. A video given one is kept to it wherever and whenever it plays, through
 * [GaplessController.play], a layout or [GaplessController.start], so screens sharing a clock
 * show the same frame.
 *
 * Experimental, like the rest of synced playback ([ExperimentalGaplessApi]): its shape may change
 * in any release. It carries no opt-in marker, since a marker here would demand one of every app
 * that copies a [GaplessAsset.Video].
 *
 * A clip played after [startAtMs], on a screen that joins late or after a restart, is prepared at
 * the position its timeline gives, not from its beginning.
 *
 * @property startAtMs When the clip's position is zero, on the controller's clock. It may be in
 * the past.
 * @property loop Plays the clip again from its beginning each time it ends, on the same timeline:
 * at any moment its position is the time since [startAtMs] modulo its length. Give the video's
 * [GaplessAsset.Video.durationMs] too, so a screen joining late can be prepared at the right
 * position before the clip's own length is known; without it, such a clip starts at its beginning
 * and seeks once playing.
 */
public data class GaplessTimeline(
    val startAtMs: Long,
    val loop: Boolean = false,
)
