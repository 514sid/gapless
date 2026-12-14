package io.screenly.labs.gapless.internal.video

import android.util.Log
import java.util.UUID

/**
 * Decides whether cuts between videos are hard cuts, where the next clip opens its decoder only
 * once the outgoing one has let go of its own.
 *
 * It is switched on when a staged clip's decoder fails to open beside a playing one, since the
 * clip can't be staged any other way. An app that wants hard cuts from the start sets
 * GaplessDecoders.maxVideoDecoders to the number of players that play video instead. The switch
 * is on trial until that clip draws at its cut. If
 * its decoder still fails with the other slot empty, the clip was at fault and seamless cuts
 * resume.
 *
 * Other signs that a device struggles with two decoders, such as the playing clip losing its own,
 * are reported to the app (GaplessEvent.Recovered), which decides whether to ask for hard cuts.
 */
internal class HardCutSwitch {
    /** Cuts are hard cuts. */
    var on = false
        private set

    // The parked clip whose decoder error turned the switch on, while that is still on trial.
    private var trialPlaybackId: UUID? = null

    /**
     * The staged clip [playbackId] failed to open its decoder next to a playing one. Only that
     * says the device can't run two decoders; the clip's own cut will tell whether the device or
     * the clip was at fault.
     */
    fun onStagedDecoderFailed(playbackId: UUID?) {
        if (on) return
        Log.w(VIDEO_TAG, "Second video decoder failed to open; trying hard cuts")
        on = true
        trialPlaybackId = playbackId
    }

    /** Whether [playbackId] is the parked clip the switch is on trial with. */
    fun isOnTrial(playbackId: UUID?) = playbackId != null && playbackId == trialPlaybackId

    /**
     * The parked clip [playbackId] drew at its cut. If it is the one on trial, it opened its
     * decoder once the other was released, so the device really can't run two at once.
     */
    fun onParkedClipDrew(playbackId: UUID?) {
        if (!isOnTrial(playbackId)) return
        Log.w(VIDEO_TAG, "Confirmed: device can't run two video decoders at once; keeping hard cuts")
        trialPlaybackId = null
    }

    /** Drops a switch that is on trial, so the next clip is staged with its own decoder. */
    fun endTrial(reason: String) {
        Log.w(VIDEO_TAG, "Back to seamless cuts: $reason")
        on = false
        trialPlaybackId = null
    }

    /** Playback was cleared. A confirmed switch stays; one on trial is dropped. */
    fun reset() {
        if (trialPlaybackId != null) endTrial("playback was cleared")
    }
}
