package io.screenly.labs.gapless.internal.video

import android.net.Uri
import androidx.annotation.OptIn
import io.screenly.labs.gapless.internal.ContentSize
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import io.screenly.labs.gapless.internal.PlaybackItem

/** Whether [item] is an RTSP stream, by its address or its declared type. */
internal fun isRtsp(item: PlaybackItem.Video): Boolean =
    item.uri.startsWith("rtsp:", ignoreCase = true) || item.uri.startsWith("rtsps:", ignoreCase = true) ||
        item.mimeType?.substringBefore(';')?.trim().equals("application/x-rtsp", ignoreCase = true)

/** Whether [item] is a plain file, not a stream: what a player can queue behind another file. */
@OptIn(UnstableApi::class)
internal fun isProgressive(item: PlaybackItem.Video): Boolean =
    !isRtsp(item) &&
        Util.inferContentTypeForUriAndMimeType(Uri.parse(item.uri), item.mimeType?.let(::normalizeMimeType)) == C.CONTENT_TYPE_OTHER

/**
 * Builds the [MediaItem] for a video item. A MIME type, when given, is passed through so adaptive
 * streams (HLS, DASH, SmoothStreaming, RTSP) are routed to the right media source even when the
 * URL has no telling extension.
 */
internal fun buildMediaItem(item: PlaybackItem.Video): MediaItem =
    MediaItem.Builder()
        .setMediaId(item.playbackId.toString())
        .setUri(item.uri)
        .apply { item.mimeType?.let { setMimeType(normalizeMimeType(it)) } }
        .apply {
            val clipMs = item.durationMs
            if (clipMs != null && clipMs > 0L) {
                setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setEndPositionMs(clipMs)
                        .build()
                )
            }
        }
        .build()

/**
 * Media3 picks the media source by exact match on its own constants (for example
 * `application/x-mpegURL`), so map case variants and aliases onto them.
 */
private fun normalizeMimeType(mimeType: String): String =
    when (val base = mimeType.substringBefore(';').trim().lowercase()) {
        "application/x-mpegurl", "application/vnd.apple.mpegurl" -> MimeTypes.APPLICATION_M3U8
        "application/dash+xml" -> MimeTypes.APPLICATION_MPD
        "application/vnd.ms-sstr+xml" -> MimeTypes.APPLICATION_SS
        "application/x-rtsp" -> MimeTypes.APPLICATION_RTSP
        else -> base
    }

/** Display size of a decoded video, or null while the size is still unknown. */
internal fun VideoSize.displaySize(): ContentSize? = ContentSize.of(width * pixelWidthHeightRatio, height)
