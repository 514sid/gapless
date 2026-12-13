package io.screenly.labs.gapless.devicetest

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import android.media.MediaCodecList
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.os.Build
import android.media.MediaFormat
import androidx.test.platform.app.InstrumentationRegistry
import io.screenly.labs.gapless.GaplessAsset
import io.screenly.labs.gapless.GaplessPlacement

/** The sample media the scenarios play, from the sample app's assets. */
object Media {
    private const val ROOT = "file:///android_asset/samples/"

    /** A file and what is known about it. [fps] is 0 for an image or a page. */
    data class Sample(
        val file: String,
        val kind: GaplessAsset.Kind,
        val mime: String,
        val width: Int = 0,
        val height: Int = 0,
        val fps: Int = 0,
        val durationMs: Long = 0,
        /** For an animated image: how many times it plays before it completes; null to loop for good. */
        val loops: Int? = null,
        /** Sound and no video track: it plays with no frame to show. */
        val soundOnly: Boolean = false,
    )

    private val samples = mapOf(
        "h264_1080p30" to video("h264_1080p30.mp4", "video/mp4", 1920, 1080, 30),
        "h264_1080p25" to video("h264_1080p25.mp4", "video/mp4", 1920, 1080, 25),
        "h264_1080p60" to video("h264_1080p60.mp4", "video/mp4", 1920, 1080, 60),
        "h264_1080p50" to video("h264_1080p50.mp4", "video/mp4", 1920, 1080, 50),
        "hevc_1080p60" to video("hevc_1080p60.mp4", "video/mp4", 1920, 1080, 60),
        "vp9_1080p60" to video("vp9_1080p60.webm", "video/webm", 1920, 1080, 60),
        "h264_1080p120" to video("h264_1080p120.mp4", "video/mp4", 1920, 1080, 120),
        "h264_1080p30_mp3" to video("h264_1080p30_mp3.mp4", "video/mp4", 1920, 1080, 30),
        "h264_720p30" to video("h264_720p30.mp4", "video/mp4", 1280, 720, 30),
        "h264_720p30_silent" to video("h264_720p30_noaudio.mp4", "video/mp4", 1280, 720, 30),
        "h264_portrait" to video("h264_1080x1920p30_portrait.mp4", "video/mp4", 1080, 1920, 30),
        "hevc_1080p30" to video("hevc_1080p30.mp4", "video/mp4", 1920, 1080, 30),
        "vp9_1080p30" to video("vp9_1080p30.webm", "video/webm", 1920, 1080, 30),
        "av1_1080p30" to video("av1_1080p30.mp4", "video/mp4", 1920, 1080, 30),
        "h264_2160p30" to video("h264_2160p30.mp4", "video/mp4", 3840, 2160, 30),
        "hevc_2160p30" to video("hevc_2160p30_10bit.mp4", "video/mp4", 3840, 2160, 30),
        "hevc_4096x2160" to video("hevc_4096x2160p30.mp4", "video/mp4", 4096, 2160, 30),
        "hevc_2160x3840" to video("hevc_2160x3840p30_portrait.mp4", "video/mp4", 2160, 3840, 30),
        "hevc_3840x1600" to video("hevc_3840x1600p30_ultrawide.mp4", "video/mp4", 3840, 1600, 30),
        "short_a" to video("short_a_1s.mp4", "video/mp4", 1920, 1080, 30, 1_000),
        "short_b" to video("short_b_1s.mp4", "video/mp4", 1920, 1080, 30, 1_000),
        "image_jpg" to Sample("image_1920x1080_jpg.jpg", GaplessAsset.Kind.Image, "image/jpeg", 1920, 1080, durationMs = 3_000),
        "image_png" to Sample("image_1920x1080_png.png", GaplessAsset.Kind.Image, "image/png", 1920, 1080, durationMs = 3_000),
        "image_alpha" to image("image_1920x1080_alpha_png.png", "image/png", 1920, 1080),
        "image_webp" to image("image_1920x1080_webp.webp", "image/webp", 1920, 1080),
        "image_portrait" to image("image_1080x1920_portrait_jpg.jpg", "image/jpeg", 1080, 1920),
        "image_4k" to image("image_3840x2160_jpg.jpg", "image/jpeg", 3840, 2160),
        "image_huge" to image("image_8000x6000_huge_jpg.jpg", "image/jpeg", 8000, 6000),
        "image_small" to image("image_640x360_small_png.png", "image/png", 640, 360),
        "image_svg" to image("image_svg.svg", "image/svg+xml", 1920, 1080),
        // An animation of 1.2 s, looping for good, or played three times and then complete.
        "gif" to image("image_animated_gif.gif", "image/gif", 640, 360),
        "gif_3_loops" to Sample("image_animated_gif.gif", GaplessAsset.Kind.Image, "image/gif", 640, 360, durationMs = 6_000, loops = 3),
        "webp_animated" to image("image_animated_webp.webp", "image/webp", 640, 360),
        // A page that beeps twice a second.
        "page_sound" to Sample("web_sound.html", GaplessAsset.Kind.Web, "text/html", durationMs = 4_000),
        "page_script" to Sample("web_script_check.html", GaplessAsset.Kind.Web, "text/html", durationMs = 4_000),
        "page_viewport" to Sample("web_viewport_check.html", GaplessAsset.Kind.Web, "text/html", durationMs = 4_000),
        "page_timer" to Sample("web_timer.html", GaplessAsset.Kind.Web, "text/html", durationMs = 4_000),
        "page_video" to Sample("web_video.html", GaplessAsset.Kind.Web, "text/html", durationMs = 16_000),
        // A page that stops responding as it loads.
        "page_hung" to Sample("broken_hung_web.html", GaplessAsset.Kind.Web, "text/html", durationMs = 4_000),
        // Loading this kills the page's renderer.
        "page_crash" to Sample("chrome://crash", GaplessAsset.Kind.Web, "text/html", durationMs = 4_000),
        "broken_garbage" to video("broken_garbage_mp4.mp4", "video/mp4", 1920, 1080, 30),
        "broken_truncated" to video("broken_truncated_mp4.mp4", "video/mp4", 1920, 1080, 30),
        "broken_missing" to video("broken_missing_mp4.mp4", "video/mp4", 1920, 1080, 30),
        // Sound and no video, given as a video.
        "audio_only_m4a" to video("broken_audio_only_m4a.m4a", "video/mp4", 1920, 1080, 30, 5_000).copy(soundOnly = true),
        "audio_only_mp3" to video("broken_audio_only_mp3.mp3", "video/mp4", 1920, 1080, 30, 5_000).copy(soundOnly = true),
        // A clock drawn in Compose by the app, played as a GaplessAsset.Content.
        "app_clock" to Sample("", GaplessAsset.Kind.Content, "", durationMs = 3_000),
        // Above what any decoder declares it can play.
        "broken_8k" to video("broken_hevc_4320p.mp4", "video/mp4", 7680, 4320, 30),
    )

    private fun image(file: String, mime: String, w: Int, h: Int) = Sample(file, GaplessAsset.Kind.Image, mime, w, h, durationMs = 3_000)

    private fun video(file: String, mime: String, w: Int, h: Int, fps: Int, durationMs: Long = 6_000) =
        Sample(file, GaplessAsset.Kind.Video, mime, w, h, fps, durationMs)

    fun sample(name: String): Sample = samples.getValue(name)

    /** The app_clock sample's composable: one object, as an app would keep it. */
    private val appClock: @Composable () -> Unit = { AppClock() }

    /**
     * The asset for sample [name], with an id of its own ([name]#[n]) so that the same file can be
     * played several times in a row.
     */
    fun asset(
        name: String,
        n: Int,
        layer: Int = 0,
        placement: GaplessPlacement = GaplessPlacement.Full,
        volume: Float = 0f,
        /** Whether the asset says how big the clip is, as an app that knows it would. */
        sized: Boolean = true,
        /** How long to play a clip for, when shorter than its file. */
        durationMs: Long? = null,
    ): GaplessAsset {
        val s = sample(name)
        val id = "$name#$n"
        val uri = if (s.file.contains("://")) s.file else ROOT + s.file
        return when (s.kind) {
            GaplessAsset.Kind.Video -> GaplessAsset.Video(
                id = id, uri = uri, mimeType = s.mime,
                width = s.width.takeIf { sized }, height = s.height.takeIf { sized },
                volume = volume, durationMs = durationMs, layer = layer, placement = placement,
            )
            GaplessAsset.Kind.Image -> GaplessAsset.Image(id = id, uri = uri, animationLoops = s.loops, layer = layer, placement = placement)
            GaplessAsset.Kind.Web -> GaplessAsset.Web(id = id, uri = uri, layer = layer, placement = placement)
            GaplessAsset.Kind.Content -> GaplessAsset.Content(id = id, content = appClock, layer = layer, placement = placement)
            GaplessAsset.Kind.Input -> error("Sample \"$name\" can't be an input")
        }
    }

    /** The sample an asset made by [asset] plays. */
    fun sampleOf(assetId: String): Sample = sample(assetId.substringBefore('#'))

    /** How long [asset] plays for: its own duration if it has one, otherwise its file's. */
    fun playsFor(asset: GaplessAsset): Long = (asset as? GaplessAsset.Video)?.durationMs ?: sampleOf(asset.id).durationMs

    /**
     * Whether a hardware or software decoder declares it can play sample [name]. The file's own
     * track is asked about, so its profile and level count as well as its size and rate: a decoder
     * can take 4K at 30 fps and still refuse the file's level, which ExoPlayer then refuses too.
     */
    /**
     * An H.264 track's profile and level, as MediaCodecInfo.CodecProfileLevel constants, read from
     * its SPS: older extractors (Android 11) leave KEY_PROFILE and KEY_LEVEL out.
     */
    private fun avcProfileLevel(track: MediaFormat): Pair<Int, Int>? {
        if (track.getString(MediaFormat.KEY_MIME) != "video/avc") return null
        val sps = track.getByteBuffer("csd-0")?.duplicate() ?: return null
        val bytes = ByteArray(sps.remaining()).also { sps.get(it) }
        // Skip the start code to the SPS header (type 7), then profile_idc, constraints, level_idc.
        val at = (0 until bytes.size - 3).firstOrNull { (bytes[it].toInt() and 0x1f) == 7 && (it == 0 || bytes[it - 1].toInt() == 1) }
            ?: return null
        val profileIdc = bytes[at + 1].toInt() and 0xff
        val levelIdc = bytes[at + 3].toInt() and 0xff
        val profile = when (profileIdc) {
            66 -> MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
            77 -> MediaCodecInfo.CodecProfileLevel.AVCProfileMain
            88 -> MediaCodecInfo.CodecProfileLevel.AVCProfileExtended
            100 -> MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            110 -> MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10
            122 -> MediaCodecInfo.CodecProfileLevel.AVCProfileHigh422
            244 -> MediaCodecInfo.CodecProfileLevel.AVCProfileHigh444
            else -> return null
        }
        val level = when (levelIdc) {
            10 -> MediaCodecInfo.CodecProfileLevel.AVCLevel1
            11 -> MediaCodecInfo.CodecProfileLevel.AVCLevel11
            12 -> MediaCodecInfo.CodecProfileLevel.AVCLevel12
            13 -> MediaCodecInfo.CodecProfileLevel.AVCLevel13
            20 -> MediaCodecInfo.CodecProfileLevel.AVCLevel2
            21 -> MediaCodecInfo.CodecProfileLevel.AVCLevel21
            22 -> MediaCodecInfo.CodecProfileLevel.AVCLevel22
            30 -> MediaCodecInfo.CodecProfileLevel.AVCLevel3
            31 -> MediaCodecInfo.CodecProfileLevel.AVCLevel31
            32 -> MediaCodecInfo.CodecProfileLevel.AVCLevel32
            40 -> MediaCodecInfo.CodecProfileLevel.AVCLevel4
            41 -> MediaCodecInfo.CodecProfileLevel.AVCLevel41
            42 -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
            50 -> MediaCodecInfo.CodecProfileLevel.AVCLevel5
            51 -> MediaCodecInfo.CodecProfileLevel.AVCLevel51
            52 -> MediaCodecInfo.CodecProfileLevel.AVCLevel52
            else -> return null
        }
        return profile to level
    }

    /**
     * Whether the decoder's declared performance points, if it has any, cover the size at the rate:
     * ExoPlayer refuses a video they don't, even when its size and rate are declared. A Xiaomi TV
     * Stick 4K declares 3840x2160 for H.264 but no point above 1080p.
     */
    private fun covered(video: MediaCodecInfo.VideoCapabilities, width: Int, height: Int, fps: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        val points = video.supportedPerformancePoints
        if (points.isNullOrEmpty()) return true
        val wanted = MediaCodecInfo.VideoCapabilities.PerformancePoint(width, height, fps)
        val rotated = MediaCodecInfo.VideoCapabilities.PerformancePoint(height, width, fps)
        return points.any { it.covers(wanted) || it.covers(rotated) }
    }

    fun canDecode(name: String): Boolean {
        val s = sample(name)
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val track = runCatching {
            val extractor = MediaExtractor()
            try {
                InstrumentationRegistry.getInstrumentation().targetContext.assets.openFd("samples/${s.file}").use {
                    extractor.setDataSource(it.fileDescriptor, it.startOffset, it.length)
                }
                (0 until extractor.trackCount).map(extractor::getTrackFormat)
                    .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            } finally {
                extractor.release()
            }
        }.getOrNull()
        // The file couldn't be read (compressed in the APK): fall back to its size and rate.
        val type = track?.getString(MediaFormat.KEY_MIME) ?: when {
            name.startsWith("hevc") -> "video/hevc"
            name.startsWith("vp9") -> "video/x-vnd.on2.vp9"
            name.startsWith("av1") -> "video/av01"
            else -> "video/avc"
        }
        val width = track?.getInteger(MediaFormat.KEY_WIDTH) ?: s.width
        val height = track?.getInteger(MediaFormat.KEY_HEIGHT) ?: s.height
        val fromSps = track?.let(::avcProfileLevel)
        val profile = track?.takeIf { it.containsKey(MediaFormat.KEY_PROFILE) }?.getInteger(MediaFormat.KEY_PROFILE) ?: fromSps?.first
        val level = track?.takeIf { it.containsKey(MediaFormat.KEY_LEVEL) }?.getInteger(MediaFormat.KEY_LEVEL) ?: fromSps?.second
        // The same test the player makes, on the decoder it would use: the first for the type, with
        // no fallback to the others. Size and rate, and the file's profile at its level in that
        // decoder's declared list. MediaCodecList.findDecoderForFormat accepts any decoder, so a
        // software one that declares 4K passes files the hardware one refuses.
        val first = codecs.codecInfos.firstOrNull { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(type, ignoreCase = true) }
        } ?: return false
        return first.let { info ->
                runCatching {
                    val caps = info.getCapabilitiesForType(type)
                    val video = caps.videoCapabilities ?: return@runCatching false
                    val sized = video.areSizeAndRateSupported(width, height, s.fps.toDouble()) ||
                        video.areSizeAndRateSupported(height, width, s.fps.toDouble())
                    sized && covered(video, width, height, s.fps) &&
                        (profile == null || level == null || caps.profileLevels.isEmpty() ||
                            caps.profileLevels.any { it.profile == profile && it.level >= level })
                }.getOrDefault(false)
        }
    }
}

/** A clock drawn in Compose: the time to a tenth of a second, so it changes on every frame it's drawn in. */
@Composable
private fun AppClock() {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) withFrameMillis { now = System.currentTimeMillis() }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        BasicText(
            "%tT.%d".format(now, now / 100 % 10),
            style = TextStyle(color = Color.White, fontSize = 96.sp, fontFamily = FontFamily.Monospace),
        )
    }
}
