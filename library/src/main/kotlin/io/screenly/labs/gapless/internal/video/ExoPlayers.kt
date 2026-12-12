package io.screenly.labs.gapless.internal.video

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import android.view.Display
import kotlin.math.ceil
import kotlin.math.roundToLong
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import io.screenly.labs.gapless.GaplessVideoConfig
import io.screenly.labs.gapless.internal.PlaybackItem

/**
 * Builds one slot's player. [requestHeaders] is read as each request is opened, and
 * [playbackLooper] is the thread the player does its playback work on.
 */
@OptIn(UnstableApi::class)
internal fun defaultExoPlayer(
    context: Context,
    config: GaplessVideoConfig,
    requestHeaders: () -> Map<String, String>,
    playbackLooper: Looper,
    /** Told when each frame released reaches the screen, as (release time, time shown); null not to. */
    onFrameShown: ((releaseTimeNs: Long, shownNs: Long) -> Unit)? = null,
): ExoPlayer =
    ExoPlayer.Builder(context)
        .setPlaybackLooper(playbackLooper)
        // Every request the player makes, a progressive file or an HLS or DASH manifest, segment
        // or key, carries the headers of the clip it is loading. Local files ignore them.
        .setMediaSourceFactory(
            DefaultMediaSourceFactory(
                ResolvingDataSource.Factory(DefaultDataSource.Factory(context)) { dataSpec ->
                    val headers = requestHeaders()
                    if (headers.isEmpty()) dataSpec else dataSpec.withAdditionalHeaders(headers)
                }
            )
        )
        .setRenderersFactory(
            FrameTrackingRenderersFactory(context, onFrameShown)
                .setEnableDecoderFallback(config.enableDecoderFallback)
                .apply {
                    // See earlySchedulingUs. A TextureView gains nothing from it, so it keeps
                    // Media3's default.
                    if (config.surfaceView) {
                        setVideoRendererEarlySchedulingThresholdUs(earlySchedulingUs(displayRefreshHz(context)))
                    }
                }
        )
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    config.minBufferMs,
                    config.maxBufferMs,
                    config.bufferForPlaybackMs,
                    config.bufferForPlaybackAfterRebufferMs,
                )
                .apply { if (config.targetBufferBytes > 0) setTargetBufferBytes(config.targetBufferBytes) }
                .build()
        )
        .build()

/**
 * Gives the player [item] to load. An RTSP stream asked for over TCP needs a source of its own:
 * the player's default one tries UDP first and only falls back to TCP after a timeout.
 */
@OptIn(UnstableApi::class)
internal fun ExoPlayer.setMedia(item: PlaybackItem.Video, position: Long? = null) {
    val mediaItem = buildMediaItem(item)
    if (item.rtspOverTcp && isRtsp(item)) {
        val source = RtspMediaSource.Factory().setForceUseRtpTcp(true).createMediaSource(mediaItem)
        if (position == null) setMediaSource(source) else setMediaSource(source, position)
    } else {
        if (position == null) setMediaItem(mediaItem) else setMediaItem(mediaItem, position)
    }
}

/**
 * Switches the audio track on or off. A muted clip needs no audio decoder or AudioTrack, and an
 * audio output failure (no device, HDMI switching) can't stop the picture.
 */
internal fun ExoPlayer.setAudioEnabled(enabled: Boolean) {
    trackSelectionParameters = trackSelectionParameters.buildUpon()
        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !enabled)
        .build()
}

/**
 * Switches video and audio tracks on or off together. With [off] the source is opened and its
 * header read but nothing is decoded. Audio stays off for a [muted] clip either way.
 */
internal fun ExoPlayer.setTracksOff(off: Boolean, muted: Boolean) {
    trackSelectionParameters = trackSelectionParameters.buildUpon()
        .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, off)
        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, off || muted)
        .build()
}

/** Renderers whose video codecs report each frame reaching the screen, given [onFrameShown]. */
@OptIn(UnstableApi::class)
private class FrameTrackingRenderersFactory(
    context: Context,
    private val onFrameShown: ((releaseTimeNs: Long, shownNs: Long) -> Unit)?,
) : DefaultRenderersFactory(context) {
    override fun getCodecAdapterFactory(): MediaCodecAdapter.Factory =
        FrameTrackingCodecFactory(super.getCodecAdapterFactory(), onFrameShown)
}

/** How far ahead of its time a frame goes to a SurfaceView, before rounding to whole refreshes. */
internal const val EARLY_SCHEDULING_TARGET_US = 100_000L

/**
 * How far ahead of its time each frame is handed to a SurfaceView, for a display refreshing at
 * [refreshHz]. Media3's default of 50 ms leaves the Fire TV Stick 4K and the Xiaomi TV Stick 4K
 * showing about a fifth of the frames of 60 fps HEVC and VP9; 100 ms shows over 80%. The value is
 * rounded up to a whole number of refreshes: on a half-refresh boundary (75 ms at 60 Hz) frames
 * land on alternate refreshes and a TextureView loses a third of them. See
 * docs/development/experiments.md.
 */
internal fun earlySchedulingUs(refreshHz: Float): Long {
    val hz = if (refreshHz.isFinite() && refreshHz >= 1f) refreshHz else 60f
    val periodUs = 1_000_000.0 / hz
    val refreshes = ceil(EARLY_SCHEDULING_TARGET_US / periodUs - 0.01)
    return (refreshes * periodUs).roundToLong()
}

/** The refresh rate of the default display's current mode, or 0 when it can't be read. */
private fun displayRefreshHz(context: Context): Float =
    context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.refreshRate ?: 0f
