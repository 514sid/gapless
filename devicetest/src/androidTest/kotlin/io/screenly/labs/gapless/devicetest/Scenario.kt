package io.screenly.labs.gapless.devicetest

import io.screenly.labs.gapless.GaplessAsset
import io.screenly.labs.gapless.GaplessDiagnostics.Cut
import io.screenly.labs.gapless.GaplessDiagnosticsApi
import io.screenly.labs.gapless.GaplessEvent
import io.screenly.labs.gapless.GaplessPlacement
import io.screenly.labs.gapless.GaplessRotation
import io.screenly.labs.gapless.GaplessVideoConfig

/**
 * One way of playing, measured end to end: the player's config, what each layer plays and when
 * each cut comes, what is done to the app while it plays, and what the run must show to pass.
 */
@OptIn(GaplessDiagnosticsApi::class)
data class Scenario(
    val name: String,
    val config: GaplessVideoConfig,
    /** What each layer plays, in order. */
    val layers: List<List<GaplessAsset>>,
    /** How far through each asset the next is played: 1 at its end, less for a cut set off early. */
    val cutAt: Double = 1.0,
    /** Things done to the app while it plays, at these times from the start. */
    val actions: List<Pair<Long, Action>> = emptyList(),
    /** The ways every cut from a video to a video may go; null for any. */
    val videoCuts: Set<Cut>? = null,
    /** Samples that are meant to fail, which the run must get past. */
    val failing: Set<String> = emptySet(),
    /** Samples a decoder must declare it can play, or the scenario is skipped. */
    val needs: Set<String> = emptySet(),
    val rotation: GaplessRotation = GaplessRotation.Deg0,
    val layerKinds: Map<Int, Set<GaplessAsset.Kind>> = emptyMap(),
    /** Whether each next asset is staged with prepareNext before it is played. */
    val staged: Boolean = true,
    /** Whether each asset is played ahead of time with a start time, as synced screens do. */
    val synced: Boolean = false,
    /** How long after layer 0 each further layer starts, so that they don't race for decoders. */
    val staggerMs: Long = 0,
    /**
     * Whole-screen layouts played in turn with play(list), each [stepMs] after the one before,
     * instead of [layers] played asset by asset.
     */
    val steps: List<List<GaplessAsset>> = emptyList(),
    val stepMs: Long = 4_000,
    /** Further checks on the run: each problem found fails the scenario. */
    val check: (Analysis) -> List<String> = { emptyList() },
    /**
     * The issue a known bug is tracked in. The scenario is expected to fail until the bug is fixed:
     * it passes while it fails, and fails once it passes, so the mark gets taken off.
     */
    val knownIssue: Int? = null,
    /**
     * Whether the scenario can leave the device's decoders broken until a reboot, as pushing one
     * past what it declares can. It runs only when asked for (run.py --risky), and spoils any
     * scenario after it.
     */
    val risky: Boolean = false,
) {
    sealed class Action {
        /** Changes the player's video config: in place, or by rebuilding the players. */
        data class Config(val config: GaplessVideoConfig) : Action()

        /** Sends the app to the background for [ms], then brings it back. */
        data class Background(val ms: Long) : Action()

        /** Recreates the activity, as a configuration change does, and puts the player back. */
        data object Recreate : Action()

        /** Tells the app memory is low, the way the system does. */
        data class TrimMemory(val level: String) : Action()

        /**
         * Takes a screenshot of the whole screen, as the display shows it, and keeps a coarse
         * picture of [region]: the mean colour of each cell of a 4 by 4 grid over it.
         */
        data class Screenshot(val region: GaplessPlacement, val label: String) : Action()
    }

    companion object {
        private val texture = GaplessVideoConfig()
        private val surface = GaplessVideoConfig(surfaceView = true)

        private fun playlist(
            vararg names: String,
            layer: Int = 0,
            placement: GaplessPlacement = GaplessPlacement.Full,
            volume: Float = 0f,
            sized: Boolean = true,
            durationMs: Long? = null,
        ) = names.mapIndexed { i, name -> Media.asset(name, i, layer, placement, volume, sized, durationMs) }

        /** One file six times over: every cut has the same formats on both sides. */
        private fun same() = playlist(*Array(7) { "h264_1080p30" })

        /** A different codec, frame rate or size at every cut. */
        private fun mixed() = playlist("h264_1080p30", "hevc_1080p30", "vp9_1080p30", "h264_1080p25", "h264_1080p60", "h264_720p30", "h264_portrait", "h264_1080p30")

        /** One-second clips back to back. */
        private fun fast() = playlist(*Array(16) { if (it % 2 == 0) "short_a" else "short_b" })

        /** Images and a page between videos. */
        private fun content() = playlist("image_jpg", "h264_1080p30", "page_timer", "hevc_1080p30", "image_png", "h264_1080p30", "h264_1080p30")

        private fun sound() = playlist("h264_1080p30", "h264_1080p25", "hevc_1080p30", "h264_1080p30_mp3", "h264_720p30", volume = 1f)

        private fun uhd(sized: Boolean = true) = playlist("hevc_2160p30", "h264_2160p30", "hevc_2160p30", "h264_2160p30", "hevc_2160p30", sized = sized)

        /** 1080p and 4K in turn: cuts between sizes stay seamless, 4K to 4K is held to one large decoder. */
        private fun uhdMixed() = playlist("h264_1080p30", "hevc_2160p30", "h264_1080p30", "h264_2160p30", "hevc_2160p30", "h264_1080p30")

        /**
         * 4K in shapes other than 3840x2160, between 1080p clips and back to back: cinema 4K,
         * portrait and ultrawide.
         */
        private fun uhdShapes() = playlist(
            "h264_1080p30", "hevc_4096x2160", "h264_1080p30", "hevc_2160x3840", "h264_1080p30", "hevc_3840x1600",
            "hevc_2160p30", "hevc_2160x3840", "hevc_4096x2160", "h264_1080p30",
        )

        private val shapes = setOf("hevc_4096x2160", "hevc_2160x3840", "hevc_3840x1600")

        /**
         * A 4K shape may be beyond what the device's decoder declares, and then it has to be refused;
         * otherwise it has to show. Either way the clips after it play.
         */
        private val shapesPlayOrAreRefused: (Analysis) -> List<String> = { a ->
            shapes.flatMap { name ->
                a.playsOf(name).mapNotNull { id ->
                    val refused = a.errorsFor(name).isNotEmpty()
                    val shown = (a.clips.firstOrNull { it.assetId == id }?.shown ?: 0) > 0
                    if (refused || shown) null else "$id neither showed nor was refused"
                }
            }
        }

        /** Clips at 50 and 60 fps in several codecs, with one at 120 fps, more than any signage display shows. */
        private fun highFrameRates() = playlist("h264_1080p60", "hevc_1080p60", "h264_1080p50", "vp9_1080p60", "h264_1080p120", "h264_1080p60")

        /**
         * Every clip plays at its own speed, and shows at least [SHOWN_SHARE] of the frames the
         * display could show of it. The 120 fps clip may be refused instead, if no decoder declares
         * it; the frames a display with fewer refreshes can't show aren't counted against it.
         */
        private val highFrameRatesHold: (Analysis) -> List<String> = { a ->
            a.clips.filter { it.fps >= 50 }.mapNotNull { c ->
                val speed = c.speed
                val shown = c.shownFps
                val showable = c.showableFps
                when {
                    c.shown == 0 -> if (c.assetId.substringBefore('#') == "h264_1080p120" && a.errorsFor("h264_1080p120").isNotEmpty()) null else "${c.assetId} neither showed nor was refused"
                    speed != null && (speed < 0.95 || speed > 1.05) -> "${c.assetId} played at %.2f of its speed".format(speed)
                    shown != null && showable != null && shown < showable * SHOWN_SHARE ->
                        "${c.assetId} showed %.0f frames a second of the %.0f the display could show".format(shown, showable)
                    else -> null
                }
            }
        }

        private const val SHOWN_SHARE = 0.75

        private fun broken() = playlist("h264_1080p30", "broken_garbage", "h264_1080p30", "broken_truncated", "image_jpg", "broken_missing", "h264_1080p30")

        private fun sideBySide(left: String, right: String, n: Int = 6): List<List<GaplessAsset>> = listOf(
            playlist(*Array(n) { left }, layer = 0, placement = GaplessPlacement(0f, 0f, 0.5f, 1f)),
            playlist(*Array(n) { right }, layer = 1, placement = GaplessPlacement(0.5f, 0f, 0.5f, 1f)),
        )

        /** Video in the top four fifths, pages in a strip below it on a layer that may only show pages and images. */
        private fun videoAndStrip(): List<List<GaplessAsset>> = listOf(
            playlist("h264_1080p30", "hevc_1080p30", "h264_1080p30", "hevc_1080p30", placement = GaplessPlacement(0f, 0f, 1f, 0.8f)),
            playlist("page_timer", "image_png", "page_timer", "h264_720p30", "page_timer", "image_png", layer = 1, placement = GaplessPlacement(0f, 0.8f, 1f, 0.2f)),
        )

        /** The app's own Compose clock between clips, a page and an image. */
        private fun appContent() = playlist(
            "app_clock", "h264_1080p30", "app_clock", "hevc_1080p30", "app_clock", "page_timer", "app_clock", "image_jpg", "app_clock", "h264_1080p30",
        )

        /**
         * App content is staged like an image, so each cut to it must show it on time: its Started
         * no later than [LATER_MS] after it was due.
         */
        private val appContentOnTime: (Analysis) -> List<String> = { a ->
            val cuts = a.cuts.filter { Media.sampleOf(it.to).kind == GaplessAsset.Kind.Content }
            buildList {
                if (cuts.isEmpty()) add("no cut to app content was measured")
                cuts.filter { (it.startedLateMs ?: Double.MAX_VALUE) > LATER_MS }
                    .forEach { add("${it.to} started ${it.startedLateMs?.toInt() ?: "no"} ms late") }
            }
        }

        /** Layouts in turn: a clip full screen, the same clip with an image in a corner, the clip moved, another clip. */
        private fun layouts(): List<List<GaplessAsset>> {
            val clip = Media.asset("h264_1080p30", 0)
            val corner = Media.asset("image_alpha", 0, layer = 1, placement = GaplessPlacement(0.7f, 0.7f, 0.3f, 0.3f))
            val moved = Media.asset("h264_1080p30", 1, placement = GaplessPlacement(0f, 0f, 0.5f, 1f))
            return listOf(listOf(clip), listOf(clip, corner), listOf(moved), listOf(Media.asset("hevc_1080p30", 2)))
        }

        private val seamless = setOf(Cut.Seamless)
        private val hard = setOf(Cut.Hard)
        private val reused = setOf(Cut.Queued, Cut.Seek)

        /** Cuts from an image to a video must be seamless: the video had a decoder while the image showed. */
        private val seamlessAfterImages: (Analysis) -> List<String> = { a ->
            a.cuts.filter { Media.sampleOf(it.from).kind == GaplessAsset.Kind.Image && it.kind != Cut.Seamless.name }
                .map { "${it.from} to ${it.to} was ${it.kind}, not seamless" }
        }

        /** The video path a rotated player must fall back to: TextureViews, whose frames are drawn. */
        private val drawnOnTextures: (Analysis) -> List<String> = { a ->
            a.frameSource.filterValues { it == "codec" }.keys.map { "layer $it played on a SurfaceView" }
        }

        /** Layer 1 may only show pages and images, so the video sent to it must be refused, and no decoder opened there. */
        /** Where the image sits above the page, and the part of it the screenshots look at. */
        private val corner = GaplessPlacement(0.6f, 0.6f, 0.4f, 0.4f)
        private val insideCorner = GaplessPlacement(0.65f, 0.65f, 0.3f, 0.3f)

        /** A page playing a video in layer 0, and an image above part of it in layer 1. */
        private fun pageVideoUnderImage() = listOf(
            playlist("page_video"),
            playlist("image_png", layer = 1, placement = corner, durationMs = 16_000),
        )

        /**
         * Screenshots of the image and of the page's video, every 800 ms from 7 s in. A page's
         * video can take several seconds to start.
         */
        private val screenshotsOverPage = (0 until 8).flatMap { i ->
            val at = 7_000L + i * 800
            listOf(
                at to Action.Screenshot(insideCorner, "corner"),
                // The sample clip's running timer, left of the image.
                at + 100 to Action.Screenshot(GaplessPlacement(0.1f, 0.38f, 0.45f, 0.25f), "video"),
            )
        }

        /**
         * The image above the page must look the same in every screenshot, while the page's video
         * moves. A video that a page hands to the hardware video plane can draw over everything.
         */
        private val imageStaysAbovePage: (Analysis) -> List<String> = { a ->
            fun differ(p: IntArray, q: IntArray) = p.indices.any { i ->
                (0..2).any { c -> kotlin.math.abs(((p[i] shr (8 * c)) and 0xff) - ((q[i] shr (8 * c)) and 0xff)) > 24 }
            }
            val corners = a.screens.filter { it.first == "corner" }.map { it.second }
            val videos = a.screens.filter { it.first == "video" }.map { it.second }
            buildList {
                if (corners.size < 2 || videos.size < 2) add("only ${corners.size} screenshots of the image and ${videos.size} of the page")
                if (videos.zipWithNext().none { (p, q) -> differ(p, q) }) add("the page's video didn't move between screenshots, so they say nothing")
                if (corners.zipWithNext().any { (p, q) -> differ(p, q) }) add("the image above the page changed between screenshots: the page's video drew over it")
            }
        }

        private val refusedOnStrip: (Analysis) -> List<String> = { a ->
            buildList {
                if (a.errorsFor("h264_720p30").isEmpty()) add("the video sent to the page-only layer wasn't refused")
                if (a.decodersOpenedOn(1) > 0) add("the page-only layer opened a video decoder")
            }
        }

        /** A play() on a layout must keep the clip that stays, and only cut what changed. */
        private val layoutKeepsClip: (Analysis) -> List<String> = { a ->
            val starts = a.startsOf("h264_1080p30#0")
            if (starts != 1) listOf("the clip kept between layouts started $starts times") else emptyList()
        }

        /** The decoder limit must be reached, and the second layer refused rather than given a decoder. */
        private val rejectsOverLimit: (Analysis) -> List<String> = { a ->
            if (a.events.none { it is GaplessEvent.DecoderLimitReached && it.rejected }) listOf("no DecoderLimitReached with rejected") else emptyList()
        }

        /** The playlist of animations, [loops] times over, every asset with an id of its own. */
        private fun animated(loops: Int): List<GaplessAsset> {
            val one = listOf("gif", "h264_1080p30", "gif_3_loops", "webp_animated", "image_svg", "image_jpg")
            return List(loops) { one }.flatten().mapIndexed { i, name -> Media.asset(name, i) }
        }

        private val animations = setOf("gif", "gif_3_loops", "webp_animated")

        /**
         * From the second loop on, an animation is decoded once and its slot loads it directly: it
         * must still complete when it plays a set number of times, miss no preload, and start no
         * later than it did on the first loop.
         */
        private val animationsKeepUp: (Analysis) -> List<String> = { a ->
            buildList {
                val perLoop = 6
                for (play in a.playsOf("gif_3_loops")) {
                    if (a.events.none { it is GaplessEvent.Completed && it.asset.id == play }) add("$play didn't complete after its 3 loops")
                }
                val missed = a.events.filterIsInstance<GaplessEvent.PreloadMissed>()
                    .filter { it.asset.id.substringBefore('#') in animations && it.asset.id.substringAfter('#').toInt() >= perLoop }
                missed.forEach { add("preload missed for ${it.asset.id}, on a loop after the first") }
                for (name in animations) {
                    val late = a.playsOf(name).mapNotNull { id -> a.cutTo(id)?.startedLateMs?.let { id.substringAfter('#').toInt() / perLoop to it } }
                    val first = late.filter { it.first == 0 }.map { it.second }.maxOrNull() ?: continue
                    late.filter { it.first > 0 && it.second > first + LATER_MS }.forEach { (loop, ms) ->
                        add("$name started ${ms.toLong()} ms late on loop ${loop + 1}, against ${first.toLong()} ms on the first")
                    }
                }
            }
        }

        /** A page that leaves the screen must stop: no sound while the silent clip and the image after it show. */
        private val pageGoesQuiet: (Analysis) -> List<String> = { a ->
            val heard = a.onScreen("page_sound").flatMap { a.soundIn(it.first + SOUND_GRACE_NS..it.last) }
            if (heard.none { it }) {
                listOf("no sound heard from the page while it showed, so this device can't tell whether it stops: watch the run instead")
            } else {
                (a.onScreen("h264_720p30_silent") + a.onScreen("image_jpg")).flatMap { range ->
                    val samples = a.soundIn(range.first + SOUND_GRACE_NS..range.last)
                    if (samples.count { it } > samples.size / 4) listOf("sound kept playing after the page left the screen") else emptyList()
                }.distinct()
            }
        }

        /** A file with sound and no video plays like a clip, with no error, and the next clip plays after it. */
        private val audioOnlyPlays: (Analysis) -> List<String> = { a ->
            listOf("audio_only_m4a", "audio_only_mp3").flatMap { name ->
                buildList {
                    a.errorsFor(name).forEach { add("$name: $it") }
                    if (a.playsOf(name).none { a.startsOf(it) > 0 }) add("$name was never reported started")
                }
            }
        }

        private const val LATER_MS = 250.0
        /** How long after a cut the page's sound has to have stopped. */
        private const val SOUND_GRACE_NS = 500_000_000L

        private val pagesAndImages = mapOf(1 to setOf(GaplessAsset.Kind.Web, GaplessAsset.Kind.Image))

        private fun configChanges(base: GaplessVideoConfig) = listOf(
            8_000L to Action.Config(base.copy(stallTimeoutMs = 20_000)),
            20_000L to Action.Config(base.copy(stallTimeoutMs = 20_000, minBufferMs = 1_500)),
        )

        /** Every scenario, by name. */
        val all: Map<String, Scenario> = listOf(
            // Two decoders, the default: every cut between videos is seamless.
            Scenario("same_texture", texture, listOf(same()), videoCuts = seamless),
            Scenario("same_surface", surface, listOf(same()), videoCuts = seamless),
            Scenario("mixed_texture", texture, listOf(mixed()), videoCuts = seamless, needs = setOf("hevc_1080p30", "vp9_1080p30")),
            Scenario("mixed_surface", surface, listOf(mixed()), videoCuts = seamless, needs = setOf("hevc_1080p30", "vp9_1080p30")),
            Scenario("high_fps_texture", texture, listOf(highFrameRates()), videoCuts = seamless, failing = setOf("h264_1080p120"), needs = setOf("hevc_1080p60", "vp9_1080p60"), check = highFrameRatesHold),
            Scenario("high_fps_surface", surface, listOf(highFrameRates()), videoCuts = seamless, failing = setOf("h264_1080p120"), needs = setOf("hevc_1080p60", "vp9_1080p60"), check = highFrameRatesHold),
            Scenario("fast_texture", texture, listOf(fast()), videoCuts = seamless),
            Scenario("fast_surface", surface, listOf(fast()), videoCuts = seamless),
            Scenario("content_texture", texture, listOf(content()), needs = setOf("hevc_1080p30")),
            Scenario("content_surface", surface, listOf(content()), needs = setOf("hevc_1080p30")),
            Scenario("sound_texture", texture, listOf(sound()), needs = setOf("hevc_1080p30")),
            Scenario("sound_surface", surface, listOf(sound()), needs = setOf("hevc_1080p30")),
            // A play() with nothing staged: the clip loads at the cut.
            Scenario("unstaged_texture", texture, listOf(same()), staged = false),
            // Clips played for less than their file.
            Scenario("short_cut_texture", texture, listOf(playlist(*Array(7) { "h264_1080p30" }, durationMs = 3_000)), videoCuts = seamless),
            // Each clip played ahead of time with a start time, as screens in step do.
            Scenario("synced_texture", texture, listOf(same()), synced = true, videoCuts = seamless),
            Scenario("synced_surface", surface, listOf(same()), synced = true, videoCuts = seamless),
            Scenario("synced_mixed_surface", surface, listOf(mixed()), synced = true, needs = setOf("hevc_1080p30", "vp9_1080p30")),
            Scenario("synced_reuse_texture", texture.copy(reuseDecoder = true), listOf(same()), synced = true, videoCuts = reused),
            // One decoder reused from clip to clip.
            Scenario("reuse_same_texture", texture.copy(reuseDecoder = true), listOf(same()), videoCuts = reused),
            Scenario("reuse_same_surface", surface.copy(reuseDecoder = true), listOf(same()), videoCuts = reused),
            Scenario("reuse_fast_texture", texture.copy(reuseDecoder = true), listOf(fast()), videoCuts = reused),
            // Clips that can't share a decoder go back to two.
            Scenario("reuse_mixed_texture", texture.copy(reuseDecoder = true), listOf(mixed()), needs = setOf("hevc_1080p30", "vp9_1080p30")),
            Scenario("reuse_hard_cuts_texture", texture.copy(reuseDecoder = true, hardCuts = true), listOf(same()), videoCuts = reused),
            // Cuts set off part way through a clip, as a button or a sensor would.
            Scenario("trigger_texture", texture, listOf(same()), cutAt = 0.4, videoCuts = seamless),
            Scenario("trigger_surface", surface, listOf(same()), cutAt = 0.4, videoCuts = seamless),
            Scenario("trigger_reuse_texture", texture.copy(reuseDecoder = true), listOf(same()), cutAt = 0.4, videoCuts = setOf(Cut.Seek)),
            // Hard cuts: one decoder for the layer, or hard cuts asked for.
            Scenario("one_decoder_texture", texture.copy(maxVideoDecoders = 1), listOf(same()), videoCuts = hard),
            Scenario("one_decoder_surface", surface.copy(maxVideoDecoders = 1), listOf(same()), videoCuts = hard),
            Scenario(
                "one_decoder_images_texture", texture.copy(maxVideoDecoders = 1),
                listOf(playlist("h264_1080p30", "image_jpg", "h264_1080p30", "image_png", "hevc_1080p30", "h264_1080p30")),
                needs = setOf("hevc_1080p30"), check = seamlessAfterImages,
            ),
            Scenario("hard_cuts_texture", texture.copy(hardCuts = true), listOf(same()), videoCuts = hard),
            Scenario("hard_cuts_surface", surface.copy(hardCuts = true), listOf(same()), videoCuts = hard),
            // Two layers side by side, each with its own schedule.
            Scenario("layers_texture", texture, sideBySide("h264_1080p30", "hevc_1080p30"), needs = setOf("hevc_1080p30")),
            Scenario("layers_surface", surface, sideBySide("h264_1080p30", "hevc_1080p30"), needs = setOf("hevc_1080p30")),
            // A page's own video must stay beneath an image in the layer above.
            Scenario("page_video_under_texture", texture, pageVideoUnderImage(), actions = screenshotsOverPage, check = imageStaysAbovePage),
            // Two layers sharing two decoders: staged clips lose theirs to the other layer and cut hard.
            Scenario("layers_budget_texture", texture.copy(maxVideoDecoders = 2), sideBySide("h264_1080p30", "hevc_1080p30"), needs = setOf("hevc_1080p30")),
            Scenario("layers_budget_surface", surface.copy(maxVideoDecoders = 2), sideBySide("h264_1080p30", "hevc_1080p30"), needs = setOf("hevc_1080p30")),
            // One decoder for two layers, with clips over the limit refused: the second layer gets none.
            Scenario(
                "layers_reject_texture", texture.copy(maxVideoDecoders = 1, rejectOverDecoderLimit = true),
                sideBySide("h264_1080p30", "hevc_1080p30", n = 3), needs = setOf("hevc_1080p30"),
                failing = setOf("hevc_1080p30"), staggerMs = 1_500, check = rejectsOverLimit,
            ),
            // Video beside a strip of pages, on a layer that may only show pages and images.
            Scenario("strip_texture", texture, videoAndStrip(), layerKinds = pagesAndImages, needs = setOf("hevc_1080p30"), failing = setOf("h264_720p30"), check = refusedOnStrip),
            Scenario("strip_surface", surface, videoAndStrip(), layerKinds = pagesAndImages, needs = setOf("hevc_1080p30"), failing = setOf("h264_720p30"), check = refusedOnStrip),
            // A rotated player, which plays on TextureViews even when SurfaceViews are asked for.
            Scenario(
                "rotated", surface, listOf(playlist("h264_portrait", "h264_1080p30", "h264_portrait", "h264_1080p30")),
                rotation = GaplessRotation.Deg90, videoCuts = seamless, check = drawnOnTextures,
            ),
            // The app's own Compose UI as an asset, between clips, a page and an image.
            Scenario("app_content_texture", texture, listOf(appContent()), needs = setOf("hevc_1080p30"), check = appContentOnTime),
            Scenario("app_content_surface", surface, listOf(appContent()), needs = setOf("hevc_1080p30"), check = appContentOnTime),
            // Whole-screen layouts switched with one play() each.
            Scenario("layouts_texture", texture, emptyList(), steps = layouts(), needs = setOf("hevc_1080p30"), check = layoutKeepsClip),
            // Clips above 1080p.
            Scenario("uhd_texture", texture, listOf(uhd()), needs = setOf("hevc_2160p30", "h264_2160p30")),
            Scenario("uhd_surface", surface, listOf(uhd()), needs = setOf("hevc_2160p30", "h264_2160p30")),
            Scenario("uhd_unsized_texture", texture, listOf(uhd(sized = false)), needs = setOf("hevc_2160p30", "h264_2160p30")),
            Scenario("uhd_mixed_texture", texture, listOf(uhdMixed()), needs = setOf("hevc_2160p30", "h264_2160p30")),
            Scenario("uhd_shapes_texture", texture, listOf(uhdShapes()), failing = shapes, needs = setOf("hevc_2160p30"), check = shapesPlayOrAreRefused),
            Scenario("uhd_shapes_surface", surface, listOf(uhdShapes()), failing = shapes, needs = setOf("hevc_2160p30"), check = shapesPlayOrAreRefused),
            // A clip no decoder declares it can play: refused at once, or tried when asked to be.
            Scenario("beyond_caps_texture", texture, listOf(playlist("h264_1080p30", "broken_8k", "h264_1080p30", "h264_1080p30")), failing = setOf("broken_8k")),
            Scenario(
                "beyond_caps_tried_texture", texture.copy(playBeyondDecoderCapabilities = true),
                listOf(playlist("h264_1080p30", "broken_8k", "h264_1080p30", "h264_1080p30")), failing = setOf("broken_8k"),
                risky = true,
            ),
            // Settings changed while playing: one applied in place, then one that rebuilds the players.
            Scenario("config_change_texture", texture, listOf(same()), actions = configChanges(texture)),
            Scenario("config_change_surface", surface, listOf(same()), actions = configChanges(surface)),
            // The app sent to the background and back, recreated, and told memory is low.
            Scenario("background_texture", texture, listOf(content()), needs = setOf("hevc_1080p30"), actions = listOf(9_000L to Action.Background(5_000))),
            Scenario("background_surface", surface, listOf(content()), needs = setOf("hevc_1080p30"), actions = listOf(9_000L to Action.Background(5_000))),
            Scenario("recreate_texture", texture, listOf(content()), needs = setOf("hevc_1080p30"), actions = listOf(9_000L to Action.Recreate, 22_000L to Action.Recreate)),
            Scenario(
                "trim_memory_texture", texture, listOf(content()), needs = setOf("hevc_1080p30"),
                actions = listOf(5_000L to Action.TrimMemory("RUNNING_CRITICAL"), 15_000L to Action.TrimMemory("RUNNING_CRITICAL")),
            ),
            // Images and pages: animations over several loops, images and pages back to back, a page
            // first, a page's sound stopping when it leaves the screen, and pages on two layers.
            Scenario("animated_texture", texture, listOf(animated(loops = 4)), check = animationsKeepUp),
            Scenario(
                "images_texture", texture,
                listOf(playlist(*Array(2) { listOf("image_jpg", "image_png", "image_webp", "image_portrait", "image_4k", "image_huge", "image_small", "image_alpha") }.flatMap { it }.toTypedArray())),
            ),
            Scenario("pages_texture", texture, listOf(playlist("page_timer", "page_script", "page_viewport", "page_timer", "page_script", "page_viewport", "image_png", "page_timer"))),
            Scenario(
                "page_sound_texture", texture,
                listOf(playlist(*Array(3) { listOf("page_sound", "h264_720p30_silent", "image_jpg") }.flatMap { it }.toTypedArray())),
                check = pageGoesQuiet,
            ),
            Scenario(
                "layers_pages_texture", texture,
                listOf(
                    playlist("page_timer", "image_png", "h264_1080p30", "page_timer", "image_jpg", "page_timer", placement = GaplessPlacement(0f, 0f, 0.5f, 1f)),
                    playlist("image_jpg", "page_timer", "page_script", "h264_720p30", "page_timer", "image_png", layer = 1, placement = GaplessPlacement(0.5f, 0f, 0.5f, 1f)),
                ),
            ),
            // Files with sound and no video, given as videos: played over the layer's background,
            // started on time, and the clips after them play.
            Scenario(
                "audio_only_texture", texture,
                listOf(playlist("h264_1080p30", "audio_only_m4a", "h264_1080p30", "audio_only_mp3", "h264_1080p30", volume = 1f)),
                check = audioOnlyPlays,
            ),
            // Broken files and pages, which have to be got past.
            Scenario("broken_texture", texture, listOf(broken()), failing = setOf("broken_garbage", "broken_truncated", "broken_missing")),
            Scenario(
                "broken_pages_texture", texture,
                // An image before the crashing page: every page in the app shares one renderer, so a
                // page on screen while the next one crashes it is lost too, and reported.
                listOf(playlist("image_jpg", "page_crash", "page_timer", "page_hung", "page_timer", "h264_1080p30")),
                failing = setOf("page_crash", "page_hung"),
            ),
        ).associateBy { it.name }

        /** The scenarios of the quick run. */
        val quick = listOf("same_texture", "same_surface", "content_texture", "reuse_same_texture", "uhd_mixed_texture")
    }
}
