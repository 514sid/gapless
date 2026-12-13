package io.screenly.labs.gapless

import java.util.UUID

public sealed class GaplessEvent {
    public abstract val timestamp: Long

    /*
     * cutId: the events a cut causes carry the id that GaplessController.play (or start) returned
     * for it, so an app can tell which call they answer, and tell one layout change from several
     * layer changes. It is null for events no call of the app's caused, such as a player brought
     * back after its activity was recreated.
     */

    /**
     * The asset is on screen. For a video this is when its frames start moving, which with audio on
     * can be a few hundred milliseconds after the cut, while the audio output starts; [timestamp]
     * is the wall-clock time the clip's position was zero. For an image it is when the image has
     * decoded, and for a web page when the painted page is swapped in. If the player can't confirm
     * it within [GaplessController.readyTimeoutMs] of the cut, this is emitted anyway.
     *
     * Time a slot from [timestamp], not from when the event arrives or when [GaplessController.play]
     * was called, so a slow start doesn't cut the end off the clip.
     *
     * [cutId] is what the [GaplessController.play] or [GaplessController.start] that cut to the
     * asset returned. Every layer cut by one [GaplessController.play] of a list has the same one.
     *
     * [cutLatencyMs] is how long the cut took to reach the screen: from when the library made it,
     * once the asset could be shown, to [timestamp]. It is null when the player never confirmed the
     * start. An app that times cuts with [GaplessController.play] and a start time can use it to
     * ask for an image or page that much earlier, so it appears on time.
     */
    public data class Started(
        val asset: GaplessAsset,
        val playbackId: UUID,
        override val timestamp: Long = System.currentTimeMillis(),
        val cutId: UUID? = null,
        val cutLatencyMs: Long? = null,
    ) : GaplessEvent()

    /**
     * The asset was replaced on screen. Emitted just before the [Started] of what replaced it. An
     * asset cut away from before it was ever shown gets neither event. [cutId] is the cut that
     * replaced it, the same as on that [Started].
     */
    public data class Ended(val asset: GaplessAsset, val playbackId: UUID, override val timestamp: Long = System.currentTimeMillis(), val cutId: UUID? = null) : GaplessEvent()

    /**
     * A video played to its end: a clip reached its last frame, or a stream finished (video on
     * demand, or a live stream the server marked as ended). Also an animated image that played
     * its [GaplessAsset.Image.animationLoops]. The last frame stays on screen until the next
     * [GaplessController.play], and [Ended] still follows when something replaces it.
     *
     * Use it to move on as soon as a clip or stream is done, when its length is unknown or shorter
     * than its slot, instead of holding the last frame. A live stream that just stops arriving
     * doesn't end: it stalls, is retried, and ends in [PlaybackError]. Not emitted for still images,
     * animations left to loop, and web pages, which have no end, or for anything cut away from
     * before its end.
     */
    public data class Completed(val asset: GaplessAsset, val playbackId: UUID, override val timestamp: Long = System.currentTimeMillis()) : GaplessEvent()
    /**
     * The asset on screen failed and the player gave up on it. Transient video failures (network,
     * decoder, audio output, stalls) are retried inside the player first, so this means retries ran
     * out or the media can't play on this device. A failed video stays frozen on its last frame.
     * The controller no longer has a current asset: call [GaplessController.play] with the next one.
     * [cutId] is the cut that put the asset on screen.
     */
    public data class PlaybackError(val asset: GaplessAsset, val playbackId: UUID, val message: String, override val timestamp: Long = System.currentTimeMillis(), val cutId: UUID? = null) : GaplessEvent()

    /**
     * An asset staged with [GaplessController.prepareNext] can now be shown: a [GaplessController.play]
     * of it would cut at once. [elapsedMs] is how long it took from the [GaplessController.prepareNext].
     * Emitted once per staging, and not at all for an asset cut to or replaced before it was ready,
     * or one that fails to load ([PreloadError] instead).
     *
     * With a list, each asset reports its own, and one already on screen that the list's
     * [GaplessController.play] would keep is ready at once. A TV input can't be staged, so it is
     * ready at once too and tuned at its cut. With hard cuts a staged video is also ready at once:
     * its decoder opens only at the cut, so the cut doesn't wait for it, but it holds the last frame
     * while that decoder opens.
     *
     * Use it to decide when to cut: as soon as the next screen is ready, at its scheduled time
     * whatever happens, or at its time but waiting up to a limit for it.
     */
    public data class Ready(val asset: GaplessAsset, val elapsedMs: Long, override val timestamp: Long = System.currentTimeMillis()) : GaplessEvent()
    public data class Preloading(val asset: GaplessAsset, override val timestamp: Long = System.currentTimeMillis()) : GaplessEvent()

    /**
     * The asset started playing before its preload completed.
     * The transition fired on schedule to preserve sync, but content may not have been fully ready.
     * Consider increasing [GaplessController.preloadMs] if this fires frequently.
     */
    public data class PreloadMissed(val asset: GaplessAsset, val preloadMs: Long, val elapsedMs: Long, override val timestamp: Long = System.currentTimeMillis(), val cutId: UUID? = null) : GaplessEvent()

    /**
     * A video needed a decoder when every one allowed by [GaplessVideoConfig.maxVideoDecoders]
     * was already held by a clip on screen in another layer, so more layers want to show video
     * than the limit allows.
     *
     * With [rejected] false the clip is played anyway, one decoder over the limit, and the device
     * decides what happens. With [rejected] true, which is
     * [GaplessVideoConfig.rejectOverDecoderLimit], the clip is not played: the layer keeps what it
     * was showing and a [PlaybackError] for the clip follows, so move on to another asset.
     *
     * Not emitted for a next clip that finds no spare decoder; that clip only gets a hard cut.
     */
    public data class DecoderLimitReached(
        val asset: GaplessAsset,
        val playbackId: UUID,
        val maxVideoDecoders: Int,
        val rejected: Boolean,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : GaplessEvent()

    /**
     * A video hit a fault the player recovered from on its own, by retrying the clip. Nothing is
     * needed in reply: the clip goes on from where it was, or a [PlaybackError] follows once
     * retries run out. It says what goes wrong on a device while every clip still plays.
     *
     * [otherDecoderOpen] is true when the layer had a decoder open for another clip at the time,
     * usually the next one staged behind it. Some devices can't run two decoders at once, and the
     * second one stalls or takes the decoder from the clip on screen without an error. If faults
     * on a device keep coming with [otherDecoderOpen] true, turn on [GaplessVideoConfig.hardCuts]
     * for it, which applies without new players.
     *
     * [attempt] counts the retries of this clip so far, from 1. It is 0 for a staged clip whose
     * decoder failed to open, or drew nothing, beside the clip on screen: that clip isn't retried
     * but cut to with a hard cut, and the layer's cuts are hard cuts from then on.
     */
    public data class Recovered(
        val asset: GaplessAsset,
        val playbackId: UUID,
        val cause: Cause,
        val attempt: Int,
        val otherDecoderOpen: Boolean,
        val message: String,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : GaplessEvent() {
        public enum class Cause {
            /** The video stopped moving with no error, past [GaplessVideoConfig.stallTimeoutMs]. */
            Stall,

            /** The clip's decoder failed or was taken from it. */
            Decoder,

            /** A live stream fell behind its live window and was moved back to the live edge. */
            LiveRejoin,

            /** Anything else that is retried: the network, the server, the audio output. */
            Error,
        }
    }

    /**
     * The asset failed to load and was never shown. A later [GaplessController.play] of it loads it
     * again. If a [GaplessController.play] was already waiting on this asset, this event ends it:
     * the previous asset stays on screen and no [Started] follows, so move on to another asset.
     * [cutId] is that waiting cut's, or null when the asset was only staged.
     */
    public data class PreloadError(val asset: GaplessAsset, val message: String, override val timestamp: Long = System.currentTimeMillis(), val cutId: UUID? = null) : GaplessEvent()
}
