package io.screenly.labs.gapless.devicetest

import android.view.Choreographer
import io.screenly.labs.gapless.GaplessDiagnostics
import io.screenly.labs.gapless.GaplessDiagnosticsApi
import io.screenly.labs.gapless.GaplessEvent
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Everything that happened in one scenario run, each with the [System.nanoTime] it happened at:
 * the frames the engine released and the ones that reached the screen, cuts, decoder counts, the
 * controller's events, the plays the scenario made and every refresh of the app's window.
 */
@OptIn(GaplessDiagnosticsApi::class)
class Recorder {
    data class Release(val player: Int, val playbackId: UUID?, val ptsUs: Long, val releaseNs: Long)
    data class Shown(val player: Int, val releaseNs: Long, val shownNs: Long)
    data class Cut(val player: Int, val playbackId: UUID, val kind: GaplessDiagnostics.Cut, val reason: String?, val atNs: Long)
    data class Counts(val player: Int, val playbackId: UUID, val rendered: Int, val dropped: Int, val skipped: Int, val maxConsecutiveDropped: Int)
    data class Decoder(val player: Int, val name: String, val opened: Boolean, val initMs: Long, val atNs: Long)
    data class Event(val event: GaplessEvent, val atNs: Long)

    /** A play() the scenario made: [assetId] was due on screen at [dueNs]. */
    data class Play(val player: Int, val assetId: String, val dueNs: Long)

    val releases = ConcurrentLinkedQueue<Release>()
    /** Frames a TextureView drew, from the view; [Shown.shownNs] is the refresh after the draw. */
    val drawn = ConcurrentLinkedQueue<Shown>()
    /** Frames the display reported shown, from the codec. */
    val rendered = ConcurrentLinkedQueue<Shown>()
    val cuts = ConcurrentLinkedQueue<Cut>()
    val counts = ConcurrentLinkedQueue<Counts>()
    val decoders = ConcurrentLinkedQueue<Decoder>()
    val events = ConcurrentLinkedQueue<Event>()
    val plays = ConcurrentLinkedQueue<Play>()
    /** The start of every refresh of the window while recording. */
    val refreshes = ConcurrentLinkedQueue<Long>()
    /** Display modes, when the scenario began and at each change: size and refresh rate. */
    data class Mode(val width: Int, val height: Int, val hz: Float, val atNs: Long)
    val modes = ConcurrentLinkedQueue<Mode>()
    /** Something the scenario did to the app while it played: sent it to the background, and the like. */
    data class Action(val name: String, val atNs: Long)
    val actions = ConcurrentLinkedQueue<Action>()

    /** Whether the app was playing any sound, sampled every tenth of a second while recording. */
    data class Sound(val playing: Boolean, val atNs: Long)
    val sound = ConcurrentLinkedQueue<Sound>()

    fun sound(playing: Boolean) {
        if (recording) sound += Sound(playing, System.nanoTime())
    }

    /** Decoders open now, counted whether recording or not, to find one left open at the end. */
    val decodersOpen = AtomicInteger()

    @Volatile private var recording = false

    /** What [player]'s GaplessPlayer reports, recorded as that player's. Give each player its own. */
    fun forPlayer(player: Int): GaplessDiagnostics = object : GaplessDiagnostics {
        override fun onVideoFrameReleased(playbackId: UUID?, presentationTimeUs: Long, releaseTimeNs: Long) {
            if (recording) releases += Release(player, playbackId, presentationTimeUs, releaseTimeNs)
        }

        override fun onVideoFrameDrawn(releaseTimeNs: Long, frameTimeNs: Long) {
            if (recording) drawn += Shown(player, releaseTimeNs, frameTimeNs)
        }

        override fun onVideoFrameShown(releaseTimeNs: Long, shownNs: Long) {
            if (recording) rendered += Shown(player, releaseTimeNs, shownNs)
        }

        override fun onVideoCut(playbackId: UUID, cut: GaplessDiagnostics.Cut, reason: String?) {
            if (recording) cuts += Cut(player, playbackId, cut, reason, System.nanoTime())
        }

        override fun onVideoFrameCounts(playbackId: UUID, rendered: Int, dropped: Int, skipped: Int, maxConsecutiveDropped: Int) {
            if (recording) counts += Counts(player, playbackId, rendered, dropped, skipped, maxConsecutiveDropped)
        }

        override fun onVideoDecoder(name: String, opened: Boolean, initMs: Long) {
            if (opened) decodersOpen.incrementAndGet() else decodersOpen.decrementAndGet()
            if (recording) decoders += Decoder(player, name, opened, initMs, System.nanoTime())
        }
    }

    fun event(event: GaplessEvent) {
        if (recording) events += Event(event, System.nanoTime())
    }

    fun play(player: Int, assetId: String, dueNs: Long) {
        plays += Play(player, assetId, dueNs)
    }

    fun mode(width: Int, height: Int, hz: Float) {
        modes += Mode(width, height, hz, System.nanoTime())
    }

    fun action(name: String) {
        actions += Action(name, System.nanoTime())
    }

    private val onRefresh = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!recording) return
            refreshes += frameTimeNanos
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /** Starts recording. Call on the main thread. */
    fun start() {
        recording = true
        Choreographer.getInstance().postFrameCallback(onRefresh)
    }

    /** Stops recording; what came later is dropped. */
    fun stop() {
        recording = false
    }
}
