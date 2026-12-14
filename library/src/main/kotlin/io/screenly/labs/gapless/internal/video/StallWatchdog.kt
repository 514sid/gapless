package io.screenly.labs.gapless.internal.video

import android.os.Handler
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Player

/**
 * Watches the playing clip's position once a second. It reports progress, and a clip that should
 * be playing but has not advanced for [timeoutMs]. A clip whose position advances while no new
 * frame has been released for [timeoutMs] is stalled too: its decoder has stopped, which a device
 * out of video memory does without an error. Only a clip that has released a frame is watched for
 * that, so audio and a still frame held for a long time at its start don't count.
 */
internal class StallWatchdog(
    private val slots: VideoSlots,
    private val handler: Handler,
    /**
     * How long without progress counts as a stall; zero or less never does. Changed with the
     * config; see [DualVideoStateMachine.updateConfig].
     */
    var timeoutMs: Long,
    /** When [slot]'s player last released a frame, on the elapsed-realtime clock; zero for none. */
    private val lastFrameAt: (slot: Int) -> Long,
    /** [slot]'s clip advanced. */
    private val onProgress: (slot: Int, now: Long) -> Unit,
    /** [slot]'s clip has stalled. The callback may stop the watchdog. */
    private val onStall: (slot: Int, message: String) -> Unit,
) {
    private var running = false
    private var watchedSlot = -1
    private var watchedGeneration = -1L
    private var lastPosition = C.TIME_UNSET
    private var lastProgressAt = 0L

    private val tick = object : Runnable {
        override fun run() {
            if (slots.released || !running) return
            check()
            // check() can end in the clip failing, which stops the watchdog; don't revive it then.
            // The removeCallbacks keeps one chain at most, whatever ran in between.
            if (!running) return
            handler.removeCallbacks(this)
            handler.postDelayed(this, INTERVAL_MS)
        }
    }

    fun start() {
        if (running || slots.released) return
        running = true
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, INTERVAL_MS)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(tick)
    }

    /** Starts timing afresh at the next check: the clip, or the slot playing, has changed. */
    fun reset() {
        watchedSlot = -1
    }

    private fun check() {
        val slot = slots.currentSlot
        val p = slots.player(slot)
        val now = SystemClock.elapsedRealtime()
        val active = slots.item(slot) != null && !slots.isDeferred(slot) && p.playWhenReady &&
            (p.playbackState == Player.STATE_BUFFERING || p.playbackState == Player.STATE_READY)
        if (!active || watchedSlot != slot || watchedGeneration != slots.generation(slot)) {
            watchedSlot = slot
            watchedGeneration = slots.generation(slot)
            lastPosition = p.currentPosition
            lastProgressAt = now
            return
        }
        val position = p.currentPosition
        if (position != lastPosition) {
            lastPosition = position
            val lastFrame = lastFrameAt(slot)
            if (timeoutMs > 0 && p.playbackState == Player.STATE_READY && lastFrame != 0L && now - lastFrame >= timeoutMs) {
                lastProgressAt = now
                onStall(slot, "No new video frame for ${timeoutMs / 1000}s while playing")
                return
            }
            lastProgressAt = now
            onProgress(slot, now)
            return
        }
        if (timeoutMs <= 0 || now - lastProgressAt < timeoutMs) return

        lastProgressAt = now
        onStall(slot, "Playback stalled for ${timeoutMs / 1000}s")
    }

    private companion object {
        const val INTERVAL_MS = 1_000L
    }
}
