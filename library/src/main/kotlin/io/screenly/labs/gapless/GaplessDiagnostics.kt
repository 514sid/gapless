package io.screenly.labs.gapless

import java.util.UUID

/**
 * Marks the diagnostics hooks: what the video engine does frame by frame, for test tools that
 * measure playback. Their shape may change in any release.
 */
@RequiresOptIn(
    message = "The diagnostics hooks are for measuring playback and may change in any release.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.VALUE_PARAMETER)
public annotation class GaplessDiagnosticsApi

/**
 * Receives what a player's video engine does, for measuring playback: every frame sent to
 * the screen, every cut and the decoder's frame counts. Pass one to [GaplessPlayer]. Every method
 * has an empty default, so implement only the ones you need. With several players, give each one
 * its own instance.
 *
 * Times ending in `Ns` are on the [System.nanoTime] clock, the one the display uses.
 */
@GaplessDiagnosticsApi
public interface GaplessDiagnostics {

    /** How a video replaced what the player showed. */
    public enum class Cut {
        /** The clip was staged on a decoder of its own and swapped in. */
        Seamless,

        /** The clip's decoder opened at the cut, while the last frame before it stayed up. */
        Hard,

        /** The clip played on from the one before it, on the same decoder ([GaplessVideoConfig.reuseDecoder]). */
        Queued,

        /** The decoder was moved to the clip queued behind the one on screen, before that one ended. */
        Seek,
    }

    /**
     * A decoded frame was sent to the screen, to be shown at [releaseTimeNs]. On a TextureView,
     * [releaseTimeNs] is also the frame's [android.graphics.SurfaceTexture.getTimestamp], and on a
     * SurfaceView the time SurfaceFlinger was asked to show it, so a frame can be followed onto
     * the screen. [playbackId] is the clip in the player at the time; it can be the one before for
     * the first frames after a queued cut.
     *
     * Called on a playback thread for every frame: return at once.
     */
    public fun onVideoFrameReleased(playbackId: UUID?, presentationTimeUs: Long, releaseTimeNs: Long) {}

    /**
     * On TextureViews only: the view on screen drew a new frame, the one released for
     * [releaseTimeNs]. [frameTimeNs] is the start of the refresh after that draw. Called on the
     * main thread, once for each frame drawn.
     */
    public fun onVideoFrameDrawn(releaseTimeNs: Long, frameTimeNs: Long) {}

    /**
     * The display says the frame released for [releaseTimeNs] was shown at [shownNs]. These come
     * from the codec's frame-rendered reports, on TextureViews and SurfaceViews alike, which some
     * devices don't send, and others send in batches. Called on the main thread.
     */
    public fun onVideoFrameShown(releaseTimeNs: Long, shownNs: Long) {}

    /** A video replaced what the player showed, the way [cut] says. [reason] says why a cut was hard. Main thread. */
    public fun onVideoCut(playbackId: UUID, cut: Cut, reason: String?) {}

    /**
     * The decoder's counts for a clip that has left its player: frames sent to the screen,
     * frames dropped for arriving late and frames skipped to catch up, all for this clip, and the
     * longest run of frames dropped in a row since the decoder opened, which can include clips
     * before this one on the same decoder. Main thread.
     */
    public fun onVideoFrameCounts(playbackId: UUID, rendered: Int, dropped: Int, skipped: Int, maxConsecutiveDropped: Int) {}

    /** A video decoder was opened, taking [initMs] to, or released. Main thread. */
    public fun onVideoDecoder(name: String, opened: Boolean, initMs: Long) {}
}
