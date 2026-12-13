package io.screenly.labs.gapless.internal.video

import android.os.Handler
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Player
import io.screenly.labs.gapless.internal.PlaybackItem

/**
 * Keeps one clip on its timeline (a start time on the host's clock) while it plays, by nudging
 * its speed or seeking. [TimelineKeeper] decides each correction; this applies them four times a
 * second.
 */
internal class TimelineSync(
    private val slots: VideoSlots,
    private val handler: Handler,
    /**
     * Whether [slot]'s clip is really moving on screen. During a hard cut, or while its start
     * waits for the audio output, its position says nothing about how late it is.
     */
    private val isMoving: (slot: Int, item: PlaybackItem.Video) -> Boolean,
) {
    // The slot whose clip is kept on its timeline, or -1.
    private var slot = -1
    private var lastSeekAt = Long.MIN_VALUE / 2
    private var ticks = 0

    // Set when speeding the clip up made it stall; it is then only ever slowed down.
    private var speedUpBlocked = false

    private val tick = object : Runnable {
        override fun run() {
            if (slots.released || slot == -1) return
            keep()
            if (slot == -1) return
            handler.removeCallbacks(this)
            handler.postDelayed(this, INTERVAL_MS)
        }
    }

    fun start(slot: Int) {
        this.slot = slot
        lastSeekAt = Long.MIN_VALUE / 2
        ticks = 0
        speedUpBlocked = false
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, INTERVAL_MS)
    }

    fun stop() {
        slot = -1
        handler.removeCallbacks(tick)
    }

    /** Stops if [slot] is the one being kept. */
    fun stopIfOn(slot: Int) {
        if (this.slot == slot) stop()
    }

    private fun keep() {
        val slot = slot
        val item = slots.item(slot)
        val timeline = item?.timeline
        if (timeline == null || slot != slots.currentSlot) {
            stop()
            return
        }
        if (!isMoving(slot, item)) return
        val p = slots.player(slot)
        if (p.playbackState == Player.STATE_BUFFERING && p.playbackParameters.speed > 1f) {
            // The decoder can't keep up at this speed (or the stream can't): the clip would stall
            // where it should catch up. Normal speed for the rest of it; a seek fixes large errors.
            Log.w(VIDEO_TAG, "Slot $slot (${item.assetId}): stalled while sped up; no more speed-ups for this clip")
            speedUpBlocked = true
            p.setPlaybackSpeed(1f)
            return
        }
        if (p.playbackState != Player.STATE_READY || !p.playWhenReady) return

        val now = SystemClock.elapsedRealtime()
        val position = p.currentPosition
        val expected = timeline.expectedPositionMs(p.duration.takeIf { it != C.TIME_UNSET } ?: 0L)
        val speed = p.playbackParameters.speed
        val canSeek = now - lastSeekAt >= TimelineKeeper.SEEK_COOLDOWN_MS
        val maxSpeedUp = if (speedUpBlocked) 0f else TimelineKeeper.maxSpeedUpFor(p.videoFormat?.frameRate ?: 0f)
        when (val correction = TimelineKeeper.correct(position, expected, p.duration, speed, canSeek, maxSpeedUp, timeline.loop)) {
            is TimelineKeeper.Correction.Speed -> p.setPlaybackSpeed(correction.speed)
            is TimelineKeeper.Correction.Seek -> {
                Log.w(VIDEO_TAG, "Slot $slot (${item.assetId}): ${position - expected}ms off its timeline; seeking")
                lastSeekAt = now
                p.seekTo(correction.positionMs)
            }
            TimelineKeeper.Correction.None -> Unit
        }
        // For measuring sync: adb shell setprop log.tag.GaplessTimeline DEBUG
        if (ticks++ % LOG_EVERY == 0 && Log.isLoggable(LOG_TAG, Log.DEBUG)) {
            Log.d(LOG_TAG, "asset=${item.assetId} clock=${timeline.clock.nowMs()} " +
                "error=${position - expected}ms speed=$speed")
        }
    }

    private companion object {
        const val INTERVAL_MS = 250L
        const val LOG_EVERY = 4
        const val LOG_TAG = "GaplessTimeline"
    }
}
