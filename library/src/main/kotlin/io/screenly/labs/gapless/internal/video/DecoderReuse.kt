package io.screenly.labs.gapless.internal.video

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import kotlin.math.abs

/**
 * Whether a clip with [next]'s tracks can play on the decoders of the clip playing [video] and
 * [audio] without either being reopened: the same codec, profile, bit depth, colour, size and
 * frame rate, and with [muted] false the same audio codec, sample rate and channels. Chips
 * differ in what they take without a reopen; this asks for what all of them take. Null when the
 * clip's tracks don't say enough to tell.
 */
@OptIn(UnstableApi::class)
internal fun sharesDecoders(video: Format?, audio: Format?, next: Tracks, muted: Boolean): Boolean? {
    val nextVideo = next.firstFormat(C.TRACK_TYPE_VIDEO) ?: return null
    if (video == null) return null
    if (!sameVideo(video, nextVideo)) return false
    if (muted) return true
    val nextAudio = next.firstFormat(C.TRACK_TYPE_AUDIO)
    if (audio == null || nextAudio == null) return audio == null && nextAudio == null
    return audio.sampleMimeType == nextAudio.sampleMimeType &&
        audio.sampleRate == nextAudio.sampleRate &&
        audio.channelCount == nextAudio.channelCount
}

@OptIn(UnstableApi::class)
private fun sameVideo(a: Format, b: Format): Boolean {
    if (a.sampleMimeType == null || a.sampleMimeType != b.sampleMimeType) return false
    if (a.width != b.width || a.height != b.height) return false
    if (a.colorInfo != b.colorInfo) return false
    val fa = a.frameRate
    val fb = b.frameRate
    if ((fa > 0f) != (fb > 0f) || (fa > 0f && abs(fa - fb) > 0.5f)) return false
    // Only the profile: the level is a ceiling a decoder opened for one clip often still meets.
    val pa = MediaCodecUtil.getCodecProfileAndLevel(a)?.first
    val pb = MediaCodecUtil.getCodecProfileAndLevel(b)?.first
    return pa == pb
}

internal fun Tracks.firstFormat(type: Int): Format? =
    groups.firstOrNull { it.type == type && it.length > 0 }?.getTrackFormat(0)
