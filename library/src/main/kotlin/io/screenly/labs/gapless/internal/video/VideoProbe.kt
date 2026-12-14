@file:OptIn(GaplessDiagnosticsApi::class)

package io.screenly.labs.gapless.internal.video

import android.view.Choreographer
import android.view.TextureView
import io.screenly.labs.gapless.GaplessDiagnostics
import io.screenly.labs.gapless.GaplessDiagnosticsApi
import java.util.UUID

/** Reports a player's video engine to the host's [GaplessDiagnostics]. */
internal class VideoProbe(private val sink: GaplessDiagnostics) {

    enum class Cut { Seamless, Hard, Queued, Seek }

    fun frameReleased(playbackId: UUID?, presentationTimeUs: Long, releaseTimeNs: Long) =
        sink.onVideoFrameReleased(playbackId, presentationTimeUs, releaseTimeNs)

    fun frameShown(releaseTimeNs: Long, shownNs: Long) = sink.onVideoFrameShown(releaseTimeNs, shownNs)

    fun cut(playbackId: UUID, cut: Cut, reason: String? = null) =
        sink.onVideoCut(playbackId, GaplessDiagnostics.Cut.valueOf(cut.name), reason)

    fun frameCounts(playbackId: UUID, rendered: Int, dropped: Int, skipped: Int, maxConsecutiveDropped: Int) =
        sink.onVideoFrameCounts(playbackId, rendered, dropped, skipped, maxConsecutiveDropped)

    fun decoder(name: String, opened: Boolean, initMs: Long) = sink.onVideoDecoder(name, opened, initMs)

    /**
     * Follows the frames drawn by whichever TextureView [visible] gives, on every refresh, until
     * [stop] is given the watch this returns. A view's texture timestamp changes when it draws a
     * new frame, to that frame's release time; read at the refresh after.
     *
     * A player's ExoPlayers can be rebuilt, and the new engine starts its watch before the old one is
     * released, so each engine stops only its own.
     */
    fun watchTextures(visible: () -> TextureView?): Any {
        var last = 0L
        var lastView: TextureView? = null
        watching = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (watching !== this) return
                val view = visible()
                val stamp = view?.surfaceTexture?.timestamp ?: 0L
                // A view that has just come on screen shows the frame it holds from now, so that
                // counts as drawn too.
                if (stamp != 0L && (view !== lastView || stamp != last)) sink.onVideoFrameDrawn(stamp, frameTimeNanos)
                last = stamp
                lastView = view
                Choreographer.getInstance().postFrameCallback(this)
            }
        }.also { Choreographer.getInstance().postFrameCallback(it) }
        return watching!!
    }

    fun stop(watch: Any?) {
        if (watching === watch) watching = null
    }

    private var watching: Choreographer.FrameCallback? = null
}
