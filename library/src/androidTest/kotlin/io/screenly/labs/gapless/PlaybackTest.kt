package io.screenly.labs.gapless

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenly.labs.gapless.PlayerHarness.Companion.VIDEO_MS
import io.screenly.labs.gapless.PlayerHarness.Companion.image
import io.screenly.labs.gapless.PlayerHarness.Companion.page
import io.screenly.labs.gapless.PlayerHarness.Companion.video
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * Playback on the device's own decoders, surfaces and WebView. Each test waits on the events an
 * app would see: a clip that freezes, never starts or never ends shows up as a missing event.
 */
@RunWith(AndroidJUnit4::class)
class PlaybackTest {
    @Test
    fun cutsBetweenVideosOnTextureViews() = cutBetweenVideos(GaplessVideoConfig())

    @Test
    fun cutsBetweenVideosOnSurfaceViews() = cutBetweenVideos(GaplessVideoConfig(surfaceView = true))

    @Test
    fun cutsBetweenVideosReusingOneDecoder() = cutBetweenVideos(GaplessVideoConfig(reuseDecoder = true))

    @Test
    fun cutsFromAnImageToAVideoOnSurfaceViews() = runBlocking {
        PlayerHarness(GaplessVideoConfig(surfaceView = true)).use { p ->
            val still = image("still")
            val clip = video("clip")
            p.controller.play(still)
            assertNotNull("the image never started", p.await<GaplessEvent.Started>(STARTUP_MS) { it.asset == still })
            p.controller.prepareNext(clip)
            delay(3_000)

            p.controller.play(clip)

            val started = p.await<GaplessEvent.Started>(CUT_MS) { it.asset == clip }
            assertNotNull("the video didn't start within $CUT_MS ms of play()", started)
            assertNotNull(
                "the video didn't play to its end",
                p.await<GaplessEvent.Completed>(VIDEO_MS + SLACK_MS) { it.playbackId == started!!.playbackId },
            )
            assertEquals(emptyList<GaplessEvent>(), p.errors)
        }
    }

    @Test
    fun aSettingAppliedInPlaceLeavesTheVideoPlaying() = runBlocking {
        PlayerHarness().use { p ->
            val clip = video("clip")
            p.controller.play(clip)
            val started = p.await<GaplessEvent.Started>(STARTUP_MS) { it.asset == clip }
            assertNotNull("the video never started", started)
            delay(2_000)

            p.setVideoConfig(GaplessVideoConfig(stallTimeoutMs = 20_000))

            assertNotNull(
                "the video didn't play on to its end",
                p.await<GaplessEvent.Completed>(VIDEO_MS + SLACK_MS) { it.playbackId == started!!.playbackId },
            )
            assertEquals("started again", 1, p.events.count { it is GaplessEvent.Started })
            assertEquals(emptyList<GaplessEvent>(), p.errors)
        }
    }

    @Test
    fun rebuiltPlayersResumeTheVideoWhereItWas() = runBlocking {
        PlayerHarness().use { p ->
            val clip = video("clip")
            p.controller.play(clip)
            val first = p.await<GaplessEvent.Started>(STARTUP_MS) { it.asset == clip }
            assertNotNull("the video never started", first)
            delay(2_000)

            p.setVideoConfig(GaplessVideoConfig(minBufferMs = 1_500))

            val resumed = p.await<GaplessEvent.Started>(REBUILD_MS) { it.asset == clip && it.playbackId != first!!.playbackId }
            assertNotNull("the video didn't show again after the rebuild", resumed)
            // Its start is when it would have begun had it played from the beginning: the first start
            // plus the time the rebuild took. A clip that started over would be about 2 s later still.
            val shift = resumed!!.timestamp - first!!.timestamp
            assertTrue("resumed ${shift}ms off its first start", abs(shift) < REBUILD_MS)
            assertNotNull(
                "the resumed video didn't play to its end",
                p.await<GaplessEvent.Completed>(VIDEO_MS + SLACK_MS) { it.playbackId == resumed.playbackId },
            )
            assertEquals(emptyList<GaplessEvent>(), p.errors)
        }
    }

    @Test
    fun rebuiltPlayersStillShowAPage() = runBlocking {
        PlayerHarness().use { p ->
            val clip = video("clip")
            val timer = page("timer")
            p.controller.play(clip)
            assertNotNull("the video never started", p.await<GaplessEvent.Started>(STARTUP_MS) { it.asset == clip })
            p.controller.prepareNext(timer)
            delay(2_000)

            p.setVideoConfig(GaplessVideoConfig(minBufferMs = 1_500))
            delay(2_000)
            p.controller.play(timer)

            assertNotNull("the page didn't show after the rebuild", p.await<GaplessEvent.Started>(STARTUP_MS) { it.asset == timer })
            assertNull("an error after the rebuild", p.errors.firstOrNull())
        }
    }

    /** Plays one clip, then cuts to a second just before the first ends, as a playlist does. */
    private fun cutBetweenVideos(config: GaplessVideoConfig) = runBlocking {
        PlayerHarness(config).use { p ->
            val a = video("a")
            val b = video("b")
            p.controller.play(a)
            val startedA = p.await<GaplessEvent.Started>(STARTUP_MS) { it.asset == a }
            assertNotNull("the first video never started", startedA)
            p.controller.prepareNext(b)
            delay(VIDEO_MS - (System.currentTimeMillis() - startedA!!.timestamp))

            p.controller.play(b)

            val startedB = p.await<GaplessEvent.Started>(CUT_MS) { it.asset == b }
            assertNotNull("the second video didn't start within $CUT_MS ms of play()", startedB)
            assertNotNull(
                "the second video didn't play to its end",
                p.await<GaplessEvent.Completed>(VIDEO_MS + SLACK_MS) { it.playbackId == startedB!!.playbackId },
            )
            assertEquals(emptyList<GaplessEvent>(), p.errors)
        }
    }

    private companion object {
        /** From start() to the first asset on screen: the preload window plus a slow first decoder. */
        const val STARTUP_MS = 12_000L
        /** From play() of a staged asset to its start. A hard cut on a slow TV takes about 500 ms. */
        const val CUT_MS = 2_000L
        /** How late a clip may end past its length. */
        const val SLACK_MS = 3_000L
        /** From a rebuild to the video showing again. A TCL TV took about 1.3 s. */
        const val REBUILD_MS = 5_000L
    }
}
