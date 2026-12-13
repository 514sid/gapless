package io.screenly.labs.gapless.internal.video

import io.screenly.labs.gapless.GaplessEvent
import android.net.Uri
import android.os.Looper
import android.view.TextureView
import android.view.View
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.MediaSource
import java.io.IOException
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.test.core.app.ApplicationProvider
import io.screenly.labs.gapless.GaplessClock
import io.screenly.labs.gapless.GaplessFit
import io.screenly.labs.gapless.internal.ContentSize
import io.screenly.labs.gapless.internal.Framing
import io.screenly.labs.gapless.GaplessPlacement
import io.screenly.labs.gapless.GaplessVideoConfig
import io.screenly.labs.gapless.internal.VideoTimeline
import io.screenly.labs.gapless.internal.PlaybackItem
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * Drives [DualVideoStateMachine] with scripted players: each test fires the player callbacks
 * (errors, first frames) itself and moves the main looper's clock to run retries and the watchdog.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DualVideoStateMachineTest {

    private val fakes = mutableListOf<FakePlayer>()
    private val errors = mutableListOf<String>()
    private val preloadErrors = mutableListOf<String>()
    private val starts = mutableListOf<Pair<java.util.UUID, Long>>()
    private val completions = mutableListOf<java.util.UUID>()
    private lateinit var engine: DualVideoStateMachine

    private val otherEngines = mutableListOf<DualVideoStateMachine>()

    /** Another player on the same screen, with scripted players of its own in [fakes]. */
    private fun anotherEngine(budget: DecoderBudget): DualVideoStateMachine =
        DualVideoStateMachine(ApplicationProvider.getApplicationContext(), GaplessVideoConfig(), budget) { _, _, headers, _ ->
            FakePlayer().also { it.requestHeaders = headers; fakes += it }.mock
        }.also { otherEngines += it }

    private fun start(
        config: GaplessVideoConfig = GaplessVideoConfig(),
        budget: DecoderBudget? = null,
        surfaceView: Boolean = false,
        largeGuard: LargeVideoGuard? = null,
    ) {
        engine = DualVideoStateMachine(ApplicationProvider.getApplicationContext(), config, budget, surfaceView, largeGuard) { _, _, headers, _ ->
            FakePlayer().also { it.requestHeaders = headers; fakes += it }.mock
        }
        engine.onErrorCallback = { errors += it }
        engine.onPreloadErrorCallback = { assetId, _ -> preloadErrors += assetId }
        engine.onStartedCallback = { id, startedAt -> starts += id to startedAt }
        engine.onCompletedCallback = { id -> completions += id }
    }

    @After
    fun tearDown() {
        if (::engine.isInitialized) engine.release()
        otherEngines.forEach { it.release() }
    }

    // --- Retries and classification ---

    @Test
    fun `transient errors are retried, rebuilt on the last attempt, then reported`() {
        start()
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)
        val prepares = pa.prepares

        pa.error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        idle(1_010)
        pa.error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        idle(2_010)
        assertEquals("first two retries reuse the player", prepares + 2, pa.prepares)

        pa.error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        idle(3_010)
        assertTrue("the last retry releases the old player", pa.released)
        val rebuilt = fakes.last()
        assertEquals(a.uri, rebuilt.uri)
        assertEquals(1, rebuilt.prepares)
        assertTrue(errors.isEmpty())

        rebuilt.error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        assertEquals(1, errors.size)
    }

    @Test
    fun `a 503 on a staged clip is retried and a 404 is reported at once`() {
        start()
        playFirst(video("a"))
        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)
        val prepares = pb.prepares

        pb.fire(httpError(503))
        idle(1_010)
        assertEquals(prepares + 1, pb.prepares)
        assertTrue(preloadErrors.isEmpty())

        pb.fire(httpError(404))
        assertEquals(listOf("b"), preloadErrors)
    }

    @Test
    fun `a live stream whose media ends is reconnected, not completed, and fails once retries run out`() {
        start()
        val recoveries = recordRecoveries()
        val cam = video("cam")
        playFirst(cam)
        val p = playerOf(cam)
        p.duration = C.TIME_UNSET

        p.end()
        assertTrue("a camera that stopped sending isn't done", completions.isEmpty())
        assertEquals(listOf(GaplessEvent.Recovered.Cause.Error), recoveries.map { it.cause })
        assertEquals(1, p.stops)

        // The last retry rebuilds the player, so the clip's player is looked up each time.
        repeat(2) {
            idle(4_000)
            playerOf(cam).apply { duration = C.TIME_UNSET }.end()
        }
        assertEquals(3, recoveries.size)
        assertTrue(errors.isEmpty())
        idle(4_000)
        playerOf(cam).apply { duration = C.TIME_UNSET }.end()
        assertTrue(completions.isEmpty())
        assertEquals("reported once the retries run out", 1, errors.size)
    }

    @Test
    fun `a stream that plays on for a while after a retry gets its full retries back`() {
        start()
        val recoveries = recordRecoveries()
        val cam = video("cam")
        playFirst(cam)
        val p = playerOf(cam)
        p.duration = C.TIME_UNSET
        p.end()
        assertEquals(listOf(1), recoveries.map { it.attempt })

        // It reconnects and plays on for 40 seconds, drawing as it goes.
        idle(1_100)
        p.decoderOpened()
        p.firstFrame()
        p.ready()
        repeat(40) {
            p.position += 1_000
            p.releaseFrame()
            idle(1_000)
        }
        p.end()
        assertEquals("counted from 1 again", listOf(1, 1), recoveries.map { it.attempt })
    }

    @Test
    fun `a file reaching its end is completed as before`() {
        start()
        val a = video("a")
        playFirst(a)
        playerOf(a).end()
        assertEquals(listOf(a.playbackId), completions)
    }

    @Test
    fun `a staged file with sound and no video plays over the background and starts when it plays`() {
        start()
        val recoveries = recordRecoveries()
        playFirst(video("a"))
        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)
        pb.tracks(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_MPEG).build())
        pb.ready()
        assertTrue("ready with no frame to draw", engine.isNextReady)

        engine.play(b)
        idle(50)
        val state = engine.renderState
        assertEquals("the layer shows its background", state.activeSlot, state.blankSlot)
        assertTrue(starts.none { it.first == b.playbackId })

        pb.listener.onIsPlayingChanged(true)
        idle(50)
        assertTrue("started once it plays", starts.any { it.first == b.playbackId })

        idle(10_000)
        assertTrue("no wait for a frame that never comes", recoveries.isEmpty() && errors.isEmpty() && preloadErrors.isEmpty())
    }

    @Test
    fun `a file with sound and no video parked for a hard cut needs no decoder and cuts at once`() {
        start(GaplessVideoConfig(hardCuts = true))
        playFirst(video("a"))
        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)
        pb.tracks(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_MPEG).build())
        pb.ready()

        engine.play(b)
        idle(50)
        val state = engine.renderState
        assertEquals("cut at once, not held for a first frame", state.activeSlot, state.blankSlot)
        pb.listener.onIsPlayingChanged(true)
        idle(50)
        assertTrue(starts.any { it.first == b.playbackId })
    }

    @Test
    fun `a release that times out on the last retry fails the clip without starting it again`() {
        val budget = DecoderBudget(2)
        start(budget = budget)
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)
        // Media3 reports a release that outlasts its timeout from inside release().
        every { pa.mock.release() } answers {
            pa.released = true
            pa.error(PlaybackException.ERROR_CODE_TIMEOUT)
        }

        pa.error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        idle(1_010)
        pa.error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        idle(2_010)
        pa.error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        idle(3_010)

        assertTrue(pa.released)
        assertEquals("the clip is reported once", 1, errors.size)
        val rebuilt = fakes.last()
        assertTrue("the slot gets a new player", rebuilt !== pa)
        assertEquals("but the failed clip isn't started on it", 0, rebuilt.prepares)
        assertEquals("and no decoder is left uncounted", 0, budget.inUse)
    }

    @Test
    fun `damaged media gets one retry on a new player`() {
        start()
        playFirst(video("a"))
        val b = video("b")
        engine.prepare(b)
        playerOf(b).error(PlaybackException.ERROR_CODE_DECODING_FAILED)
        idle(1_010)

        val rebuilt = fakes.last()
        assertEquals(3, fakes.size)
        assertEquals(b.uri, rebuilt.uri)
        assertTrue(preloadErrors.isEmpty())

        rebuilt.error(PlaybackException.ERROR_CODE_DECODING_FAILED)
        assertEquals(listOf("b"), preloadErrors)
    }

    // --- A decoder budget shared between players ---

    @Test
    fun `with a decoder spare, the next clip is staged with one and cut to seamlessly`() {
        val budget = DecoderBudget(2)
        start(budget = budget)
        val a = video("a")
        playFirst(a)
        assertEquals(1, budget.inUse)

        val b = video("b")
        engine.prepare(b)
        assertEquals(1, playerOf(b).preparesSinceMedia)
        assertEquals(2, budget.inUse)

        val shown = engine.renderState.activeSlot
        playerOf(b).firstFrame()
        engine.play(b)
        assertEquals(1 - shown, engine.renderState.activeSlot)
        assertEquals("the outgoing clip gave its decoder back", 1, budget.inUse)
    }

    @Test
    fun `with no decoder spare, the next clip is parked and cut to hard`() {
        val budget = DecoderBudget(1)
        start(budget = budget)
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)

        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)
        assertEquals("the next clip opens no decoder", 0, pb.preparesSinceMedia)
        assertTrue("it reports ready so the cut isn't held up", engine.isNextReady)
        assertEquals(1, budget.inUse)
        assertEquals("its source is opened ahead of the cut", 1, pb.opensAhead)
        assertTrue("with no track to decode", pb.videoOff && pb.audioOff)

        val shown = engine.renderState.activeSlot
        engine.play(b)
        assertNull("the outgoing clip gives up its decoder", pa.uri)
        assertEquals(1, pb.preparesSinceMedia)
        assertFalse("its video track is on for the cut", pb.videoOff)
        assertEquals("the old frame stays up until the new clip draws", shown, engine.renderState.activeSlot)
        assertEquals(1, budget.inUse)

        pb.firstFrame()
        assertEquals(1 - shown, engine.renderState.activeSlot)
    }

    @Test
    fun `a second zone's first clip takes the decoder a staged clip was holding`() {
        val budget = DecoderBudget(2)
        start(budget = budget)
        val a = video("a")
        playFirst(a)
        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)
        val stops = pb.stops
        assertEquals(2, budget.inUse)

        val right = anotherEngine(budget)
        val x = video("x")
        right.prepare(x)

        assertEquals("the staged clip lets go of its decoder", stops + 1, pb.stops)
        assertTrue("and is cut to hard instead", engine.isNextReady)
        assertEquals("the second player's clip opens its decoder", 1, playerOf(x).preparesSinceMedia)
        assertEquals(2, budget.inUse)

        val shown = engine.renderState.activeSlot
        val prepares = pb.prepares
        engine.play(b)
        assertEquals(prepares + 1, pb.prepares)
        assertEquals(shown, engine.renderState.activeSlot)
        pb.firstFrame()
        assertEquals(1 - shown, engine.renderState.activeSlot)
        assertEquals(2, budget.inUse)
    }

    @Test
    fun `two zones on a budget of two both cut hard, and neither takes the other's playing decoder`() {
        val budget = DecoderBudget(2)
        start(budget = budget)
        val right = anotherEngine(budget)
        val a = video("a")
        playFirst(a)
        val x = video("x")
        right.prepare(x)
        playerOf(x).firstFrame()
        right.play(x)
        val pa = playerOf(a)
        val px = playerOf(x)
        val stopsA = pa.stops
        val stopsX = px.stops

        val b = video("b")
        engine.prepare(b)
        val y = video("y")
        right.prepare(y)

        assertEquals(0, playerOf(b).preparesSinceMedia)
        assertEquals(0, playerOf(y).preparesSinceMedia)
        assertEquals("the clips on screen keep playing", stopsA to stopsX, pa.stops to px.stops)
        assertEquals(2, budget.inUse)
    }

    @Test
    fun `a zone goes back to seamless cuts once a decoder is spare again`() {
        val budget = DecoderBudget(2)
        start(budget = budget)
        val right = anotherEngine(budget)
        playFirst(video("a"))
        val x = video("x")
        right.prepare(x)
        playerOf(x).firstFrame()
        right.play(x)

        val b = video("b")
        engine.prepare(b)
        assertEquals(0, playerOf(b).preparesSinceMedia)

        right.clear() // the other zone stops showing video
        assertEquals(1, budget.inUse)
        val c = video("c")
        engine.prepare(c)
        assertEquals("staged with a decoder of its own", 1, playerOf(c).preparesSinceMedia)
    }

    @Test
    fun `more zones than decoders still all get one for the clip on screen`() {
        val budget = DecoderBudget(1)
        start(budget = budget)
        val right = anotherEngine(budget)
        playFirst(video("a"))
        val x = video("x")
        right.prepare(x)

        assertEquals(1, playerOf(x).preparesSinceMedia)
        assertEquals(2, budget.inUse)
    }

    @Test
    fun `a clip played over the budget is reported`() {
        val budget = DecoderBudget(1)
        start(budget = budget)
        val right = anotherEngine(budget)
        val over = mutableListOf<java.util.UUID>()
        engine.onOverLimitCallback = { over += it }
        right.onOverLimitCallback = { over += it }
        playFirst(video("a"))
        assertTrue("the first clip is within the budget", over.isEmpty())

        val x = video("x")
        right.prepare(x)
        right.play(x)

        assertEquals("once, for the clip that went over", listOf(x.playbackId), over)
    }

    @Test
    fun `a strict budget gives no decoder to a zone beyond it`() {
        val budget = DecoderBudget(1, strict = true)
        start(budget = budget)
        val right = anotherEngine(budget)
        playFirst(video("a"))

        val x = video("x")
        right.prepare(x)

        assertEquals("no decoder is opened for it", 0, playerOf(x).preparesSinceMedia)
        assertEquals(1, budget.inUse)
        assertFalse("and it can't be played", right.canPlay())
        assertTrue("the zone that has the decoder goes on cutting", engine.canPlay())

        val px = playerOf(x)
        right.dropStaged(x.playbackId)
        assertNull("the refused clip is let go", px.uri)
    }

    @Test
    fun `a strict budget still hands over a decoder that is only staged`() {
        val budget = DecoderBudget(2, strict = true)
        start(budget = budget)
        val right = anotherEngine(budget)
        playFirst(video("a"))
        val b = video("b")
        engine.prepare(b)
        assertEquals(2, budget.inUse)

        assertTrue(right.canPlay())
        val x = video("x")
        right.prepare(x)

        assertEquals("the zone's first clip takes the staged clip's decoder", 1, playerOf(x).preparesSinceMedia)
        assertEquals(2, budget.inUse)
    }

    @Test
    fun `a strict budget of one still cuts between clips in the zone that has it`() {
        val budget = DecoderBudget(1, strict = true)
        start(budget = budget)
        playFirst(video("a"))

        val b = video("b")
        engine.prepare(b)
        assertTrue(engine.canPlay())
        engine.play(b)

        assertEquals(1, playerOf(b).preparesSinceMedia)
        assertEquals(1, budget.inUse)
    }

    @Test
    fun `a released zone gives its decoders back`() {
        val budget = DecoderBudget(3)
        start(budget = budget)
        val right = anotherEngine(budget)
        playFirst(video("a"))
        right.prepare(video("x"))
        assertEquals(2, budget.inUse)

        right.release()
        assertEquals(1, budget.inUse)
    }

    @Test
    fun `a budget needs at least one decoder`() {
        assertTrue(runCatching { DecoderBudget(0) }.exceptionOrNull() is IllegalArgumentException)
    }

    // --- Hard cuts ---

    @Test
    fun `a staged decoder failure parks the clip and cuts hard to it`() {
        start()
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)
        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)

        pb.error(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
        assertTrue("the parked clip reports ready so the cut isn't held up", engine.isNextReady)
        assertTrue(errors.isEmpty() && preloadErrors.isEmpty())

        val preparesB = pb.prepares
        val shown = engine.renderState.activeSlot
        engine.play(b)
        assertNull("the outgoing clip gives up its decoder", pa.uri)
        assertEquals("the incoming clip opens its decoder at the cut", preparesB + 1, pb.prepares)
        assertEquals("the old frame stays up until the new clip draws", shown, engine.renderState.activeSlot)

        pb.firstFrame()
        assertEquals(1 - shown, engine.renderState.activeSlot)
    }

    @Test
    fun `a clip whose decoder fails with the other slot free is reported and seamless cuts resume`() {
        start()
        playFirst(video("a"))
        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)
        pb.error(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
        engine.play(b)
        val preparesAtCut = pb.prepares

        pb.error(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
        idle(160)
        assertEquals("one quick retry while the old codec is freed", preparesAtCut + 1, pb.prepares)
        assertTrue(errors.isEmpty())

        pb.error(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
        assertEquals(1, errors.size)

        // Back to seamless cuts: the next clip opens its own decoder while staged.
        val c = video("c")
        engine.prepare(c)
        assertEquals(1, playerOf(c).preparesSinceMedia)
        assertFalse(engine.isNextReady)
    }

    @Test
    fun `a parked clip that draws at its cut keeps hard cuts on`() {
        start()
        playFirst(video("a"))
        val b = video("b")
        engine.prepare(b)
        playerOf(b).error(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
        engine.play(b)
        playerOf(b).firstFrame()

        val c = video("c")
        engine.prepare(c)
        assertEquals("the next clip is parked too", 0, playerOf(c).preparesSinceMedia)
        assertTrue(engine.isNextReady)
    }

    @Test
    fun `with hard cuts on, a staged clip opens no decoder until its cut`() {
        start(GaplessVideoConfig(hardCuts = true))
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)
        assertTrue("the first clip still opens its decoder", pa.prepares > 0)

        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)
        assertEquals("the next clip is parked", 0, pb.preparesSinceMedia)
        assertTrue("the parked clip reports ready so the cut isn't held up", engine.isNextReady)

        val shown = engine.renderState.activeSlot
        engine.play(b)
        assertNull("the outgoing clip gives up its decoder", pa.uri)
        assertEquals("the incoming clip opens its decoder at the cut", 1, pb.preparesSinceMedia)
        assertEquals("the old frame stays up until the new clip draws", shown, engine.renderState.activeSlot)

        pb.firstFrame()
        assertEquals(1 - shown, engine.renderState.activeSlot)
    }

    @Test
    fun `on TextureViews a hard cut draws the incoming clip on the view the outgoing one is frozen on`() {
        start(GaplessVideoConfig(hardCuts = true))
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)
        val view = pa.textureView
        assertSame(view, shownView())
        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)
        assertNotSame("a staged clip has a view of its own", view, pb.textureView)

        engine.play(b)
        assertSame("the incoming clip draws over the frozen frame", view, pb.textureView)
        assertNull("the outgoing clip lets go of the view", pa.textureView)
        assertSame(view, shownView())

        pb.firstFrame()
        assertSame(view, shownView())
        assertNotNull("the slot that went gets the other view", pa.textureView)
        assertNotSame(view, pa.textureView)

        val c = video("c")
        engine.prepare(c)
        assertNotSame("the next clip is staged off screen", view, playerOf(c).textureView)
    }

    // --- Video memory: clips above 1080p, and decoders that draw nothing ---

    private val uhd = ContentSize(3840f, 2160f)
    private val fullHd = ContentSize(1920f, 1080f)

    @Test
    fun `a clip above 1080p is parked behind another one, and a 1080p clip is not`() {
        start(largeGuard = LargeVideoGuard(1))
        playFirst(video("a", size = uhd))

        val b = video("b", size = uhd)
        engine.prepare(b)
        assertEquals("only its source is opened", 1, playerOf(b).opensAhead)
        assertEquals(0, playerOf(b).prepares)
        assertTrue("its cut is not held up", engine.isNextReady)

        val c = video("c", size = fullHd)
        engine.prepare(c)
        assertEquals("a 1080p clip gets its decoder", 1, playerOf(c).prepares)
    }

    @Test
    fun `without the guard two clips above 1080p both get a decoder`() {
        start()
        playFirst(video("a", size = uhd))
        val b = video("b", size = uhd)
        engine.prepare(b)
        assertEquals(1, playerOf(b).prepares)
    }

    @Test
    fun `a clip of unknown size behind a large one gets its decoder once it is known to be 1080p`() {
        start(largeGuard = LargeVideoGuard(1))
        playFirst(video("a", size = uhd))

        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)
        assertEquals("opened without a decoder to read its size", 1, pb.opensAhead)
        assertEquals(0, pb.prepares)

        pb.videoTrack(1920, 1080)
        assertFalse("its video is turned on, which opens the decoder", pb.videoOff)
        assertFalse("ready again once it draws", engine.isNextReady)
    }

    @Test
    fun `a clip of unknown size behind a large one stays parked when it is large too`() {
        start(largeGuard = LargeVideoGuard(1))
        playFirst(video("a", size = uhd))
        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)

        pb.videoTrack(3840, 2160)
        assertTrue(pb.videoOff)
        assertTrue(engine.isNextReady)
    }

    @Test
    fun `a staged large clip is parked when another layer's clip takes a large decoder`() {
        val guard = LargeVideoGuard(1)
        start(largeGuard = guard)
        playFirst(video("a", size = fullHd))
        val b = video("b", size = uhd)
        engine.prepare(b)
        val pb = playerOf(b)
        assertEquals(1, pb.prepares)
        val stops = pb.stops

        val other = DualVideoStateMachine(ApplicationProvider.getApplicationContext(), GaplessVideoConfig(), null, false, guard) { _, _, headers, _ ->
            FakePlayer().also { it.requestHeaders = headers; fakes += it }.mock
        }.also { otherEngines += it }
        val x = video("x", size = uhd)
        other.prepare(x)

        assertEquals("its player is stopped, freeing the decoder", stops + 1, pb.stops)
        assertTrue("and its source opened again without one", pb.videoOff)
        assertTrue(engine.isNextReady)
    }

    @Test
    fun `a staged decoder that opens and draws nothing is parked, and cuts become hard cuts`() {
        start()
        playFirst(video("a"))
        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)
        val stops = pb.stops
        pb.decoderOpened()

        idle(4_000)
        assertEquals(stops, pb.stops)
        idle(2_100)
        assertEquals("parked", stops + 1, pb.stops)
        assertTrue(engine.isNextReady)
        assertTrue(preloadErrors.isEmpty())

        val prepares = pb.prepares
        engine.play(b)
        assertEquals("its decoder opens at its cut, a hard cut", prepares + 1, pb.prepares)
        assertFalse("held paused until it draws", pb.mock.playWhenReady)
    }

    @Test
    fun `a staged stream whose source sent nothing waits for it, and cuts stay seamless`() {
        start()
        val recoveries = recordRecoveries()
        playFirst(video("a"))
        val cam = video("cam")
        engine.prepare(cam)
        val p = playerOf(cam)
        p.buffered = 0L
        val stops = p.stops
        p.decoderOpened()

        idle(12_000)
        assertEquals("not parked", stops, p.stops)
        assertTrue("no decoder fault reported", recoveries.isEmpty())

        p.buffered = 2_000L
        idle(6_000)
        assertEquals("a decoder with data that still draws nothing is parked", stops + 1, p.stops)
    }

    @Test
    fun `the wait for a stream to buffer doesn't count against its decoder`() {
        start()
        playFirst(video("a"))
        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)

        val stops = pb.stops

        idle(8_000)
        pb.decoderOpened()
        idle(3_000)
        assertEquals(stops, pb.stops)
        pb.releaseFrame()
        pb.firstFrame()
        idle(10_000)
        assertEquals(stops, pb.stops)
    }

    @Test
    fun `a playing clip that advances with no new frame is restarted`() {
        start(GaplessVideoConfig(stallTimeoutMs = 5_000))
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)
        pa.releaseFrame()
        val prepares = pa.prepares

        repeat(7) {
            pa.position += 1_000
            idle(1_000)
        }
        assertEquals("stopped for a retry", 1, pa.stops)
        idle(1_100)
        assertEquals(prepares + 1, pa.prepares)
    }

    @Test
    fun `a playing clip that keeps releasing frames is not restarted`() {
        start(GaplessVideoConfig(stallTimeoutMs = 5_000))
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)

        repeat(10) {
            pa.position += 1_000
            pa.releaseFrame()
            idle(1_000)
        }
        assertEquals(0, pa.stops)
    }

    @Test
    fun `a hard cut whose decoder never opens is retried, then fails back to the frozen frame`() {
        start(GaplessVideoConfig(hardCuts = true, stallTimeoutMs = 5_000))
        val a = video("a")
        playFirst(a)
        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)
        engine.play(b)
        val stops = pb.stops
        val prepares = pb.prepares

        idle(4_000)
        assertEquals("still waiting", stops, pb.stops)
        idle(2_100)
        assertEquals("stopped for a retry", stops + 1, pb.stops)
        idle(1_100)
        assertEquals(prepares + 1, pb.prepares)
        assertTrue(errors.isEmpty())

        // Every retry hangs the same way; the clip fails in the end and nothing is left waiting.
        idle(60_000)
        assertEquals(1, errors.size)
    }

    @Test
    fun `a clip played while a hard cut waits to draw is shown on the view it draws on`() {
        start(largeGuard = LargeVideoGuard(1))
        playFirst(video("a", size = uhd))
        val b = video("b", size = uhd)
        engine.prepare(b)
        engine.play(b) // a hard cut, still waiting for b to draw

        val c = video("c", size = fullHd)
        engine.prepare(c)
        val pc = playerOf(c)
        assertNotNull(pc.textureView)
        pc.firstFrame()
        engine.play(c)

        assertSame("the layer shows the view c draws on", pc.textureView, shownView())
    }

    @Test
    fun `a hard cut holds the incoming clip paused until its first frame, then runs it`() {
        start(GaplessVideoConfig(hardCuts = true))
        playFirst(video("a"))
        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)

        engine.play(b)
        assertFalse("its clock waits while the decoder opens", pb.mock.playWhenReady)
        // A parked clip is ready at once, so even a moment of playing would start its clock.
        verify(exactly = 0) { pb.mock.playWhenReady = true }

        pb.firstFrame()
        assertTrue("it runs from the frame it shows", pb.mock.playWhenReady)
    }

    @Test
    fun `on TextureViews a hard cut to a clip of another shape shows the background until the clip draws`() {
        start(GaplessVideoConfig(hardCuts = true))
        playFirst(video("a", size = ContentSize(1080f, 1920f)))
        val b = video("b", size = ContentSize(1920f, 1080f))
        engine.prepare(b)

        engine.play(b)
        assertEquals("laid out for the new clip at once", ContentSize(1920f, 1080f), shownSize())
        assertEquals(engine.renderState.activeSlot, engine.renderState.blankSlot)

        playerOf(b).firstFrame()
        assertEquals(-1, engine.renderState.blankSlot)
        assertEquals(ContentSize(1920f, 1080f), shownSize())
    }

    @Test
    fun `on TextureViews a hard cut to a clip of the same shape keeps the frozen frame`() {
        start(GaplessVideoConfig(hardCuts = true))
        playFirst(video("a", size = ContentSize(1920f, 1080f)))
        val shown = engine.renderState.activeSlot
        val b = video("b", size = ContentSize(3840f, 2160f))
        engine.prepare(b)

        engine.play(b)
        assertEquals(-1, engine.renderState.blankSlot)
        assertEquals(shown, engine.renderState.activeSlot)
        assertEquals(ContentSize(1920f, 1080f), shownSize())
    }

    @Test
    fun `on TextureViews a hard cut that never draws leaves the frozen frame on its view`() {
        start(GaplessVideoConfig(hardCuts = true))
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)
        val view = pa.textureView
        val b = video("b")
        engine.prepare(b)
        engine.play(b)
        repeat(10) {
            if (errors.isEmpty()) {
                playerOf(b).error(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
                idle(30_000)
            }
        }
        assertEquals(1, errors.size)
        assertSame(view, shownView())
        assertTrue("nothing else draws on it", fakes.filter { !it.released && it !== pa }.none { it.textureView === view })

        val c = video("c")
        engine.prepare(c)
        assertNotSame(view, playerOf(c).textureView)
    }

    @Test
    fun `with hard cuts on, a clip that fails at its cut is reported and hard cuts stay on`() {
        start(GaplessVideoConfig(hardCuts = true))
        playFirst(video("a"))
        val b = video("b")
        engine.prepare(b)
        engine.play(b)

        // The other slot is empty, so retrying can't help, but the clip still gets its retries
        // before it is reported; a rebuild on the last one gives it a new player.
        repeat(10) {
            if (errors.isEmpty()) {
                playerOf(b).error(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
                idle(30_000)
            }
        }
        assertEquals(1, errors.size)

        // Nothing plays now, so the next clip may open its decoder; the one after it is parked.
        val c = video("c")
        engine.prepare(c)
        engine.play(c)
        playerOf(c).firstFrame()
        val d = video("d")
        engine.prepare(d)
        assertEquals("the clip after it is parked", 0, playerOf(d).preparesSinceMedia)
        assertTrue(engine.isNextReady)
    }

    @Test
    fun `with hard cuts on, clearing playback keeps hard cuts`() {
        start(GaplessVideoConfig(hardCuts = true))
        playFirst(video("a"))
        engine.clear()

        playFirst(video("b"))
        val c = video("c")
        engine.prepare(c)
        assertEquals(0, playerOf(c).preparesSinceMedia)
    }

    @Test
    fun `losing the playing clip's decoder hard cuts once without starting a trial`() {
        start()
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)
        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)
        pb.firstFrame()
        val stopsB = pb.stops
        val opensB = pb.opensAhead

        pa.error(PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED)
        assertEquals("the staged clip is parked", stopsB + 1, pb.stops)
        assertEquals("its source is opened again, with no decoder, ahead of its cut", opensB + 1, pb.opensAhead)
        val preparesA = pa.prepares
        idle(1_010)
        assertEquals("the playing clip gets its decoder back", preparesA + 1, pa.prepares)

        engine.play(b)
        pb.firstFrame()

        val c = video("c")
        engine.prepare(c)
        assertEquals("a healthy clip drawing proves nothing; seamless cuts stay on", 1, playerOf(c).preparesSinceMedia)
        assertFalse(engine.isNextReady)
    }

    @Test
    fun `the playing clip losing its decoder on cut after cut leaves the choice of hard cuts to the app`() {
        start()
        val recoveries = recordRecoveries()
        val a = video("a")
        playFirst(a)
        val b = video("b")
        cutAfterReclaim(playing = a, next = b)
        val c = video("c")
        cutAfterReclaim(playing = b, next = c)

        assertEquals("each loss is reported", 2, recoveries.count { it.otherOpen && it.cause == GaplessEvent.Recovered.Cause.Decoder })
        val d = video("d")
        engine.prepare(d)
        assertEquals("staging still opens a second decoder", 1, playerOf(d).preparesSinceMedia)
        assertFalse(engine.isNextReady)
    }

    @Test
    fun `a clean cut between two reclaims keeps seamless cuts`() {
        start()
        val a = video("a")
        playFirst(a)
        val b = video("b")
        cutAfterReclaim(playing = a, next = b)
        val c = video("c")
        engine.prepare(c)
        playerOf(c).firstFrame()
        engine.play(c) // no reclaim on this cut
        val d = video("d")
        cutAfterReclaim(playing = c, next = d)

        val e = video("e")
        engine.prepare(e)
        assertEquals(1, playerOf(e).preparesSinceMedia)
        assertFalse(engine.isNextReady)
    }

    @Test
    fun `a queued retry for a clip that gets parked is dropped`() {
        start()
        val a = video("a")
        playFirst(a)
        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)

        pb.error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED) // retry queued for 1s
        playerOf(a).error(PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED) // parks b
        val prepares = pb.prepares
        idle(1_010)
        assertEquals("the parked clip must not reopen a decoder", prepares, pb.prepares)
    }

    @Test
    fun `after a failed hard cut a clip staged on screen moves to the hidden slot`() {
        start()
        enterConfirmedHardCuts()
        val c = video("c")
        engine.prepare(c)
        engine.play(c) // hard cut, pending
        val shown = engine.renderState.activeSlot
        val d = video("d")
        engine.prepare(d) // parked in the slot still on screen
        val onScreen = playerOf(d)
        val pc = playerOf(c)

        pc.error(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        assertEquals(1, errors.size)
        assertEquals("the frozen frame stays up", shown, engine.renderState.activeSlot)
        assertNull("the on-screen copy is dropped", onScreen.uri)
        assertEquals("d is staged on the hidden slot", d.uri, pc.uri)

        pc.firstFrame()
        assertTrue(engine.isNextReady)
        engine.play(d)
        assertEquals(1 - shown, engine.renderState.activeSlot)
    }

    @Test
    fun `a newer clip reusing the slot on screen during a hard cut gets its own aspect ratio`() {
        start()
        enterConfirmedHardCuts()
        val c = video("c")
        engine.prepare(c)
        engine.play(c) // hard cut to the hidden slot, pending
        val d = video("d")
        engine.prepare(d) // parked in the slot on screen
        engine.play(d) // hard cut back onto the slot on screen
        val slot = engine.renderState.activeSlot

        playerOf(d).listener.onVideoSizeChanged(VideoSize(1000, 500))
        val size = if (slot == 0) engine.renderState.sizeA else engine.renderState.sizeB
        assertEquals(ContentSize(1000f, 500f), size)
    }

    // --- Request headers ---

    @Test
    fun `a player's requests carry the headers of the clip in its slot, until it is cleared`() {
        start()
        val headers = mapOf("Authorization" to "Bearer abc")
        val a = PlaybackItem.Video("https://example.com/a.m3u8", "application/x-mpegurl", requestHeaders = headers)
            .apply { assetId = "a" }
        playFirst(a)
        val pa = playerOf(a)
        assertEquals(headers, pa.requestHeaders())

        val b = video("b")
        engine.prepare(b)
        playerOf(b).firstFrame()
        engine.play(b)
        assertEquals("the slot a left is cleared", emptyMap<String, String>(), pa.requestHeaders())
        assertEquals(emptyMap<String, String>(), playerOf(b).requestHeaders())
    }

    // --- Framing ---

    @Test
    fun `each slot is framed as its clip asks`() {
        start()
        val cover = Framing(GaplessFit.Cover, 0xFFFFFFFF.toInt())
        val a = video("a", cover)
        playFirst(a)
        val shown = engine.renderState.activeSlot
        assertEquals(cover, framingOf(shown))

        val b = video("b")
        engine.prepare(b)
        assertEquals(Framing(), framingOf(1 - shown))
        playerOf(b).firstFrame()
        engine.play(b)
        assertEquals(Framing(), framingOf(engine.renderState.activeSlot))
    }

    @Test
    fun `during a hard cut the frozen frame keeps its framing until the new clip draws`() {
        start()
        enterConfirmedHardCuts() // b, framed by default, is on screen
        val stretch = Framing(GaplessFit.Stretch, 0xFF00FF00.toInt())
        val c = video("c", stretch)
        engine.prepare(c)
        engine.play(c) // hard cut, pending
        val frozen = engine.renderState.activeSlot
        val d = video("d", Framing(GaplessFit.Cover))
        engine.prepare(d) // parked in the slot still on screen
        assertEquals("the frozen frame is framed as before", Framing(), framingOf(frozen))

        playerOf(c).firstFrame()
        assertEquals(1 - frozen, engine.renderState.activeSlot)
        assertEquals(stretch, framingOf(1 - frozen))
        assertEquals("the hidden slot takes the parked clip's framing", d.framing, framingOf(frozen))
    }

    // --- Watchdog ---

    @Test
    fun `a clip that stops advancing is restarted`() {
        start(GaplessVideoConfig(stallTimeoutMs = 3_000))
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)
        val prepares = pa.prepares

        idle(4_500)
        assertEquals(1, pa.stops)
        idle(1_000)
        assertEquals(prepares + 1, pa.prepares)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `the retry budget refills after steady playback even with the stall check off`() {
        start(GaplessVideoConfig(stallTimeoutMs = 0))
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)

        repeat(MAX_RETRIES + 2) {
            pa.error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
            idle(1_010)
            pa.playbackState = Player.STATE_READY
            repeat(32) {
                pa.position += 1_000
                idle(1_000)
            }
        }
        assertTrue(errors.isEmpty())
        assertSame("never got far enough to rebuild", pa, playerOf(a))
    }

    @Test
    fun `a stall failure followed by play leaves one watchdog running`() {
        start(GaplessVideoConfig(stallTimeoutMs = 2_000))
        val a = video("a")
        playFirst(a)
        val d = video("d")
        // The worst case: the host plays the next clip from inside the error callback, while the
        // watchdog tick that failed the clip is still on the stack.
        engine.onErrorCallback = {
            errors += it
            engine.play(d)
        }

        var waited = 0
        while (errors.isEmpty() && waited < 60) {
            idle(1_000)
            waited++
        }
        assertEquals(1, errors.size)

        val pd = playerOf(d)
        pd.playbackState = Player.STATE_READY
        fakes.forEach { it.positionReads = 0 }
        repeat(10) {
            pd.position += 500
            idle(1_000)
        }
        val ticks = fakes.sumOf { it.positionReads }
        assertTrue("expected one tick a second, got $ticks in 10s", ticks in 9..11)
    }

    // --- Stream audio the player can't read ---

    /** The error Media3 raises for an RTSP stream whose Opus audio has no header packets. */
    private fun unreadableAudio() = PlaybackException(
        "Source error",
        RuntimeException(IllegalArgumentException("ID Header missing").apply {
            stackTrace = arrayOf(StackTraceElement("androidx.media3.exoplayer.rtsp.reader.RtpOpusReader", "consume", null, 90))
        }),
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
    )

    @Test
    fun `a stream whose audio can't be read plays again without it, once`() {
        start()
        val recoveries = recordRecoveries()
        val cam = PlaybackItem.Video(uri = "rtsp://camera/live", mimeType = null, volume = 1f).apply { assetId = "cam" }
        playFirst(cam)
        val p = playerOf(cam)
        assertFalse(p.audioOff)
        val prepares = p.prepares

        p.fire(unreadableAudio())
        assertTrue("played again with its audio left out", p.audioOff)
        assertEquals(prepares + 1, p.prepares)
        assertEquals(listOf(GaplessEvent.Recovered.Cause.Error), recoveries.map { it.cause })
        assertTrue(errors.isEmpty())

        // The same error again goes the usual way, not round this loop.
        p.fire(unreadableAudio())
        assertEquals(2, recoveries.size)
        assertTrue("the audio stays out", p.audioOff)
    }

    @Test
    fun `a muted stream's audio error takes the usual retry`() {
        start()
        val cam = PlaybackItem.Video(uri = "rtsp://camera/live", mimeType = null).apply { assetId = "cam" }
        playFirst(cam)
        val p = playerOf(cam)
        p.fire(unreadableAudio())
        idle(1_010)
        assertTrue(p.audioOff)
        assertTrue(errors.isEmpty())
    }

    // --- Recovered faults ---

    private data class Recovery(val id: java.util.UUID, val cause: GaplessEvent.Recovered.Cause, val attempt: Int, val otherOpen: Boolean)

    private fun recordRecoveries(): MutableList<Recovery> = mutableListOf<Recovery>().also { list ->
        engine.onRecoveredCallback = { id, cause, attempt, otherOpen, _ -> list += Recovery(id, cause, attempt, otherOpen) }
    }

    @Test
    fun `a stall that is retried is reported, saying whether the next clip held a decoder`() {
        start(GaplessVideoConfig(stallTimeoutMs = 2_000))
        val recoveries = recordRecoveries()
        val a = video("a")
        playFirst(a)
        playerOf(a).playbackState = Player.STATE_READY

        var waited = 0
        while (recoveries.isEmpty() && waited < 30) { idle(1_000); waited++ }
        assertEquals(listOf(Recovery(a.playbackId, GaplessEvent.Recovered.Cause.Stall, 1, false)), recoveries)

        // Again with the next clip staged on the other decoder.
        engine.release()
        start(GaplessVideoConfig(stallTimeoutMs = 2_000))
        val staged = recordRecoveries()
        val c = video("c")
        playFirst(c)
        engine.prepare(video("d"))
        playerOf(c).playbackState = Player.STATE_READY
        waited = 0
        while (staged.isEmpty() && waited < 30) { idle(1_000); waited++ }
        assertEquals(GaplessEvent.Recovered.Cause.Stall, staged.single().cause)
        assertTrue("the staged clip held the second decoder", staged.single().otherOpen)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `a decoder error that is retried is reported, and a network error is reported as an error`() {
        start()
        val recoveries = recordRecoveries()
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)

        pa.error(PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED)
        idle(1_010)
        pa.error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        assertEquals(
            listOf(GaplessEvent.Recovered.Cause.Decoder to 1, GaplessEvent.Recovered.Cause.Error to 2),
            recoveries.map { it.cause to it.attempt },
        )
        assertTrue(recoveries.none { it.otherOpen })
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `a clip on screen that loses its decoder to the staged clip is reported with the other decoder open`() {
        start()
        val recoveries = recordRecoveries()
        val a = video("a")
        playFirst(a)
        engine.prepare(video("b"))

        playerOf(a).error(PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED)
        assertEquals(listOf(Recovery(a.playbackId, GaplessEvent.Recovered.Cause.Decoder, 1, true)), recoveries)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `a fault that runs out of retries is not reported as recovered`() {
        start()
        val recoveries = recordRecoveries()
        val a = video("a")
        playFirst(a)
        repeat(MAX_RETRIES + 1) {
            playerOf(a).error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
            idle(5_000)
        }
        assertEquals(MAX_RETRIES, recoveries.size)
        assertEquals(1, errors.size)
    }

    // --- Helpers ---

    /** Puts the engine into confirmed hard-cut mode with "b" playing in the slot on screen. */
    private fun enterConfirmedHardCuts() {
        playFirst(video("a"))
        val b = video("b")
        engine.prepare(b)
        playerOf(b).error(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
        engine.play(b)
        playerOf(b).apply {
            firstFrame()
            playbackState = Player.STATE_READY
        }
    }

    /** Stages [next], has [playing] lose its decoder, then cuts to [next] and lets it draw. */
    private fun cutAfterReclaim(playing: PlaybackItem.Video, next: PlaybackItem.Video) {
        engine.prepare(next)
        playerOf(next).firstFrame()
        playerOf(playing).error(PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED)
        assertTrue("the staged clip is parked", engine.isNextReady)
        engine.play(next)
        playerOf(next).apply {
            firstFrame()
            playbackState = Player.STATE_READY
        }
    }

    // --- Reporting the start ---

    @Test
    fun `a clip's start is reported at the first frame after play, backdated by its position`() {
        start()
        val a = video("a")
        engine.prepare(a)
        val pa = playerOf(a)
        pa.firstFrame()
        pa.releaseFrame() // The paused first frame of the preload doesn't count.
        idle(10)
        engine.play(a)
        idle(10)
        assertTrue("nothing moves until the clock runs", starts.isEmpty())

        pa.position = 40
        val before = System.currentTimeMillis()
        pa.releaseFrame()
        pa.releaseFrame()
        idle(10)
        assertEquals(1, starts.size)
        assertEquals(a.playbackId, starts.single().first)
        assertTrue(starts.single().second in (before - 40 - 50)..(before - 40 + 50))
    }

    @Test
    fun `a frame from the outgoing slot doesn't report the incoming clip`() {
        start()
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)
        pa.releaseFrame()
        idle(10)
        starts.clear()

        val b = video("b")
        engine.prepare(b)
        playerOf(b).firstFrame()
        engine.play(b)
        pa.releaseFrame()
        idle(10)
        assertTrue(starts.isEmpty())

        playerOf(b).releaseFrame()
        idle(10)
        assertEquals(listOf(b.playbackId), starts.map { it.first })
    }

    @Test
    fun `a hard cut to a clip that stays ready is reported from the frame after its first`() {
        start(GaplessVideoConfig(hardCuts = true))
        val a = video("a")
        playFirst(a)
        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)
        pb.ready() // its source is open, its decoder is not

        engine.play(b)
        // With no audio track to open, the player stays ready while its decoder opens.
        pb.playbackState = Player.STATE_READY
        starts.clear()
        pb.releaseFrame()
        idle(10)
        assertTrue("the frame shown before the clip runs doesn't count", starts.isEmpty())

        pb.firstFrame()
        pb.releaseFrame()
        idle(10)
        assertEquals(listOf(b.playbackId), starts.map { it.first })
    }

    // --- The end of a clip ---

    @Test
    fun `the playing clip reaching its end is reported once`() {
        start()
        val a = video("a")
        playFirst(a)

        playerOf(a).end()
        playerOf(a).end()

        assertEquals(listOf(a.playbackId), completions)
    }

    @Test
    fun `with reuseDecoder a file is queued behind the file on screen, in the same player`() {
        start(GaplessVideoConfig(reuseDecoder = true))
        val a = video("a")
        val pa = playAndQueue(a, video("b"))
        val other = fakes.first { it !== pa }

        assertEquals(2, pa.playlist.size)
        assertFalse("it plays on into the queued clip", pa.pauseAtEnd)
        assertNull("the other slot stays empty, with no decoder", other.mediaItem)
        assertTrue(engine.isNextReady)
    }

    @Test
    fun `with reuseDecoder a clip plays on into the queued one, whose start is reported when it's played`() {
        start(GaplessVideoConfig(reuseDecoder = true))
        val a = video("a")
        val b = video("b")
        val pa = playAndQueue(a, b)
        val shown = engine.renderState.activeSlot
        val startsBefore = starts.size

        pa.moveToNext()
        assertEquals(listOf(a.playbackId), completions)
        assertEquals("the clip that ended is taken out", 1, pa.playlist.size)
        assertEquals("not played yet, so not reported", startsBefore, starts.size)
        assertTrue(engine.canPlay(b.playbackId))

        engine.play(b)
        pa.releaseFrame()
        idle(10)

        assertEquals(0, pa.nextSeeks)
        assertEquals(b.playbackId, starts.last().first)
        assertEquals(shown, engine.renderState.activeSlot)
    }

    @Test
    fun `with reuseDecoder a play just before the end lets the clip play on into the queued one`() {
        start(GaplessVideoConfig(reuseDecoder = true))
        val a = video("a")
        val b = video("b")
        val pa = playAndQueue(a, b)
        pa.position = pa.duration - 200

        engine.play(b)
        assertEquals(0, pa.nextSeeks)
        pa.moveToNext()
        pa.releaseFrame()
        idle(10)

        assertEquals(listOf(a.playbackId), completions)
        assertEquals(b.playbackId, starts.last().first)
    }

    @Test
    fun `with reuseDecoder a play well before the end cuts to the queued clip at once`() {
        start(GaplessVideoConfig(reuseDecoder = true))
        val a = video("a")
        val b = video("b")
        val pa = playAndQueue(a, b)
        pa.position = 1_000

        engine.play(b)

        assertEquals(1, pa.nextSeeks)
        assertFalse("it waits paused for its first frame", pa.mock.playWhenReady)
        pa.ready()
        pa.firstFrame()
        idle(50)
        assertTrue(pa.mock.playWhenReady)
        repeat(4) { pa.releaseFrame(); idle(20) }
        assertEquals(b.playbackId, starts.last().first)
        assertTrue("a clip cut short isn't reported as completed", completions.isEmpty())
    }

    @Test
    fun `with reuseDecoder streams and a change of sound take the usual way`() {
        start(GaplessVideoConfig(reuseDecoder = true))
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)

        val hls = PlaybackItem.Video("https://example.com/b.m3u8", "application/x-mpegurl").apply { assetId = "b" }
        engine.prepare(hls)
        assertEquals(1, pa.playlist.size)
        assertNotNull(playerOf(hls))

        val loud = PlaybackItem.Video("https://example.com/c.mp4", "video/mp4", volume = 1f).apply { assetId = "c" }
        engine.prepare(loud)
        assertEquals(1, pa.playlist.size)
        assertNotNull(playerOf(loud))
    }

    @Test
    fun `with reuseDecoder a queued clip that fails to load is reported and the clip on screen plays on`() {
        start(GaplessVideoConfig(reuseDecoder = true))
        val a = video("a")
        val pa = playAndQueue(a, video("b"))
        val prepares = pa.prepares

        pa.errorAhead(1)

        assertEquals(listOf("b"), preloadErrors)
        assertTrue(errors.isEmpty())
        assertEquals(1, pa.playlist.size)
        assertEquals(prepares + 1, pa.prepares)
        assertFalse(engine.isNextReady)
    }

    @Test
    fun `with reuseDecoder a clip of another format is staged on its own decoder`() {
        start(GaplessVideoConfig(reuseDecoder = true))
        val a = video("a")
        val b = video("b")
        val pa = playAndQueue(a, b, format = h264(fps = 25f))

        assertEquals(1, pa.playlist.size)
        val pb = playerOf(b)
        assertNotSame(pa, pb)
        assertFalse("staged with its tracks on", pb.videoOff)
        assertTrue(pb.prepares > 0)
    }

    @Test
    fun `with reuseDecoder a clip is opened without a decoder until its formats are known`() {
        start(GaplessVideoConfig(reuseDecoder = true))
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)
        pa.videoFormat = h264()
        pa.ready()
        val b = video("b")

        engine.prepare(b)

        val pb = playerOf(b)
        assertTrue(pb.videoOff)
        assertEquals(0, pb.prepares)
        assertEquals(1, pb.opensAhead)
        assertFalse(engine.isNextReady)
    }

    @Test
    fun `sharesDecoders asks for the same codec, profile, size, frame rate and sound`() {
        fun tracks(vararg f: Format) = Tracks(f.map { Tracks.Group(TrackGroup(it), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false)) })
        val aac = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setSampleRate(48_000).setChannelCount(2).build()
        val mp3 = aac.buildUpon().setSampleMimeType(MimeTypes.AUDIO_MPEG).build()
        val hevc = h264().buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265).setCodecs("hvc1.1.6.L120.90").build()
        val baseline = h264().buildUpon().setCodecs("avc1.42E01E").build()
        val otherLevel = h264().buildUpon().setCodecs("avc1.64002A").build()

        assertEquals(true, sharesDecoders(h264(), aac, tracks(h264(), aac), muted = false))
        assertEquals(true, sharesDecoders(h264(), aac, tracks(otherLevel, aac), muted = false))
        assertEquals(false, sharesDecoders(h264(), aac, tracks(hevc, aac), muted = false))
        assertEquals(false, sharesDecoders(h264(), aac, tracks(baseline, aac), muted = false))
        assertEquals(false, sharesDecoders(h264(), aac, tracks(h264(1280, 720), aac), muted = false))
        assertEquals(false, sharesDecoders(h264(), aac, tracks(h264(fps = 25f), aac), muted = false))
        assertEquals(false, sharesDecoders(h264(), aac, tracks(h264(), mp3), muted = false))
        assertEquals(true, sharesDecoders(h264(), aac, tracks(h264(), mp3), muted = true))
        assertEquals(false, sharesDecoders(h264(), aac, tracks(h264()), muted = false))
        assertNull(sharesDecoders(null, aac, tracks(h264(), aac), muted = false))
        assertNull(sharesDecoders(h264(), aac, tracks(aac), muted = false))
    }

    @Test
    fun `with reuseDecoder a clip prepared after the one on screen ended takes the other slot`() {
        start(GaplessVideoConfig(reuseDecoder = true))
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)
        pa.end()
        val b = video("b")

        engine.prepare(b)

        assertEquals(1, pa.playlist.size)
        assertNotSame(pa, playerOf(b))
    }

    @Test
    fun `reuseDecoder turned on in place applies to the next clip prepared`() {
        start()
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)
        pa.videoFormat = h264()
        pa.ready()

        engine.updateConfig(GaplessVideoConfig(reuseDecoder = true))
        val b = video("b")
        engine.prepare(b)
        fakes.first { it !== pa }.tracks(h264())

        assertEquals(2, pa.playlist.size)
    }

    @Test
    fun `hard cuts turned on and off in place`() {
        start()
        val a = video("a")
        playFirst(a)
        engine.updateConfig(GaplessVideoConfig(hardCuts = true))
        val b = video("b")
        engine.prepare(b)
        assertTrue("staged without a decoder", playerOf(b).videoOff)

        engine.updateConfig(GaplessVideoConfig())
        val c = video("c")
        engine.prepare(c)
        assertFalse(playerOf(c).videoOff)
    }

    @Test
    fun `a clip resumed on new players starts at its position`() {
        start()
        val a = video("a").apply { startPositionMs = 4_200L }
        engine.prepare(a)
        assertEquals(4_200L, playerOf(a).position)
    }

    @Test
    fun `without reuseDecoder the next file is staged in the other slot`() {
        start()
        val a = video("a")
        playFirst(a)
        val pa = playerOf(a)
        val b = video("b")
        engine.prepare(b)
        assertEquals(1, pa.playlist.size)
        assertNotSame(pa, playerOf(b))
    }

    @Test
    fun `on TextureViews a clip of no declared size keeps its hidden slot's layout`() {
        start()
        val size = ContentSize(1920f, 1080f)
        playFirst(video("a", size = size))
        val b = video("b", size = size)
        engine.prepare(b)
        engine.play(b)
        val hidden = 1 - engine.renderState.activeSlot

        engine.prepare(video("c"))
        assertEquals(size, engine.renderState.let { if (hidden == 0) it.sizeA else it.sizeB })
    }

    @Test
    fun `on SurfaceViews a clip of no declared size clears its slot's layout`() {
        start(surfaceView = true)
        val size = ContentSize(1920f, 1080f)
        playFirst(video("a", size = size))
        val inactive = 1 - engine.renderState.activeSlot

        engine.prepare(video("b"))
        assertEquals(null, engine.renderState.let { if (inactive == 0) it.sizeA else it.sizeB })
    }

    @Test
    fun `on TextureViews a staged clip runs once the swap of views has been drawn`() {
        start()
        playFirst(video("a"))
        val b = video("b")
        engine.prepare(b)
        val pb = playerOf(b)

        engine.play(b)
        assertFalse("held on its first frame until the window draws the swap", pb.mock.playWhenReady)

        idle(100)
        assertTrue(pb.mock.playWhenReady)
    }

    @Test
    fun `a staged clip reaching its end is not reported`() {
        start()
        val a = video("a")
        playFirst(a)
        val b = video("b")
        engine.prepare(b)

        playerOf(b).end()

        assertTrue(completions.isEmpty())
    }

    @Test
    fun `the same clip played again reports its end again`() {
        start()
        val a = video("a")
        playFirst(a)
        playerOf(a).end()
        val b = video("b")
        engine.prepare(b)
        playerOf(b).firstFrame()
        engine.play(b)

        playerOf(b).end()

        assertEquals(listOf(a.playbackId, b.playbackId), completions)
    }

    // --- Keeping a clip on its timeline ---

    /** A clock the test moves by hand. */
    private var clockNow = 0L
    private val clock = GaplessClock { clockNow }

    /** Plays [item] on a timeline starting at clock 0, and lets its start register. */
    private fun playAnchored(item: PlaybackItem.Video): FakePlayer {
        item.timeline = VideoTimeline(clock, 0L)
        playFirst(item)
        playerOf(item).releaseFrame()
        idle(10)
        return playerOf(item)
    }

    @Test
    fun `an anchored clip that is behind plays faster, and ahead plays slower`() {
        start()
        val p = playAnchored(video("a"))

        clockNow = 10_000
        p.position = 9_900
        idle(300)
        assertTrue("speed ${p.speed}", p.speed > 1f)

        p.position = 10_100
        idle(300)
        assertTrue("speed ${p.speed}", p.speed < 1f)

        p.position = 10_000
        idle(300)
        assertEquals(1f, p.speed)
    }

    @Test
    fun `a 60 fps clip that is behind isn't sped up`() {
        start()
        val a = video("a")
        a.timeline = VideoTimeline(clock, 0L)
        playFirst(a)
        val p = playerOf(a)
        p.frameRate = 60f
        p.releaseFrame()
        idle(10)

        clockNow = 10_000
        p.position = 9_850
        idle(1_000)

        assertEquals(1f, p.speed)
        assertTrue(p.seeks.isEmpty())
    }

    @Test
    fun `a clip that stalls while sped up goes back to normal speed and isn't sped up again`() {
        start()
        val p = playAnchored(video("a"))
        clockNow = 10_000
        p.position = 9_900
        idle(300)
        assertTrue(p.speed > 1f)

        p.playbackState = Player.STATE_BUFFERING
        idle(300)
        assertEquals(1f, p.speed)

        p.playbackState = Player.STATE_READY
        p.position = 9_850
        idle(1_000)
        assertEquals(1f, p.speed)
    }

    @Test
    fun `an anchored clip far off its timeline seeks once, then waits out the cooldown`() {
        start()
        val p = playAnchored(video("a"))

        clockNow = 10_000
        p.position = 8_000
        idle(300)
        assertEquals(listOf(10_000L), p.seeks)

        // Still far off right after (a slow seek): no second seek yet, the speed works on it.
        p.position = 9_000
        idle(1_000)
        assertEquals(1, p.seeks.size)
        assertTrue(p.speed > 1f)
    }

    @Test
    fun `an anchored clip isn't corrected before it starts moving`() {
        start()
        val a = video("a")
        a.timeline = VideoTimeline(clock, 0L)
        playFirst(a) // its first frame since play() hasn't been released yet
        val p = playerOf(a)

        clockNow = 10_000
        idle(1_000)

        assertTrue(p.seeks.isEmpty())
        assertEquals(1f, p.speed)
    }

    @Test
    fun `a staged clip whose timeline moved on while it waited is placed on it before it's shown`() {
        start()
        playFirst(video("a"))
        val b = video("b")
        b.timeline = VideoTimeline(clock, 0L)
        engine.prepare(b)
        val pb = playerOf(b)
        pb.firstFrame()

        clockNow = 5_000
        engine.play(b)

        assertEquals(listOf(5_100L), pb.seeks)
    }

    @Test
    fun `a looping staged clip is placed at its place in the loop, and one near it isn't moved`() {
        start()
        playFirst(video("a"))
        val b = video("b")
        b.timeline = VideoTimeline(clock, 0L, loop = true)
        engine.prepare(b)
        val pb = playerOf(b)
        pb.duration = 6_000
        pb.firstFrame()

        clockNow = 20_000
        engine.play(b)
        assertEquals(listOf(2_100L), pb.seeks)

        val c = video("c")
        c.timeline = VideoTimeline(clock, 20_000L)
        engine.prepare(c)
        val pc = playerOf(c)
        pc.firstFrame()
        clockNow = 20_200
        engine.play(c)
        assertTrue(pc.seeks.isEmpty())
    }

    @Test
    fun `a clip without a timeline is never corrected`() {
        start()
        val a = video("a")
        playFirst(a)
        val p = playerOf(a)
        p.releaseFrame()

        clockNow = 10_000
        p.position = 500
        idle(2_000)

        assertTrue(p.seeks.isEmpty())
        assertEquals(1f, p.speed)
    }

    @Test
    fun `the cut away from an anchored clip resets its player's speed and stops correcting`() {
        start()
        val a = video("a")
        val pa = playAnchored(a)
        clockNow = 10_000
        pa.position = 9_900
        idle(300)
        assertTrue(pa.speed > 1f)

        val b = video("b")
        engine.prepare(b)
        playerOf(b).firstFrame()
        engine.play(b)
        playerOf(b).playbackState = Player.STATE_READY
        playerOf(b).releaseFrame()
        playerOf(b).position = 0
        idle(2_000)

        assertEquals(1f, pa.speed)
        assertEquals(1f, playerOf(b).speed)
        assertTrue(playerOf(b).seeks.isEmpty())
    }

    @Test
    fun `an anchored clip keeps being corrected on a player rebuilt by a retry`() {
        start()
        val a = video("a")
        playAnchored(a)
        val before = fakes.size
        // Fail and retry until the last attempt rebuilds the player.
        repeat(3) {
            playerOf(a).error(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
            idle(5_000)
        }
        assertTrue("player rebuilt", fakes.size > before)
        val rebuilt = playerOf(a)
        rebuilt.playbackState = Player.STATE_READY

        clockNow = 20_000
        rebuilt.position = 19_900
        idle(300)

        assertTrue("speed ${rebuilt.speed}", rebuilt.speed > 1f)
    }

    // --- SurfaceView mode: one surface that the two players take turns on ---

    @Test
    fun `on SurfaceViews a staged clip has no surface and is ready once it has buffered`() {
        start(surfaceView = true)
        val a = video("a")
        engine.prepare(a)
        val pa = playerOf(a)

        assertFalse(pa.hasSurface)
        assertFalse(engine.isNextReady)
        pa.ready()
        assertTrue(engine.isNextReady)
    }

    @Test
    fun `on SurfaceViews a staged clip plays once cut to`() {
        start(surfaceView = true)
        val a = video("a")
        val b = video("b")
        engine.prepare(a)
        val pa = playerOf(a)
        pa.ready()
        engine.play(a)
        assertTrue(pa.mock.playWhenReady)

        engine.prepare(b)
        val pb = playerOf(b)
        pb.ready()
        engine.play(b)

        assertTrue("set playing at the cut, not left paused on its first frame", pb.mock.playWhenReady)
    }

    @Test
    fun `on SurfaceViews the cut hands the surface over and stops the old clip afterwards`() {
        start(surfaceView = true)
        val a = video("a")
        val b = video("b")
        engine.prepare(a)
        val pa = playerOf(a)
        pa.ready()
        engine.play(a)
        assertTrue(pa.hasSurface)

        engine.prepare(b)
        val pb = playerOf(b)
        pb.ready()
        assertFalse("staged behind a playing clip", pb.hasSurface)
        val stops = pa.stops

        engine.play(b)

        assertFalse(pa.hasSurface)
        assertTrue(pb.hasSurface)
        assertEquals("its last frame stays while the new clip takes the surface", stops, pa.stops)
        idle(510)
        assertEquals(stops + 1, pa.stops)
    }

    @Test
    fun `on SurfaceViews a clip played before it has a decoder takes the surface once the decoder is open`() {
        start(surfaceView = true)
        val a = video("a")
        engine.prepare(a)
        val pa = playerOf(a)

        engine.play(a)
        assertFalse("a decoder created on the surface may be wired to the video plane", pa.hasSurface)

        pa.decoderOpened()
        assertTrue(pa.hasSurface)
    }

    @Test
    fun `on SurfaceViews a hard cut takes the surface once the decoder is open, not before`() {
        start(GaplessVideoConfig(hardCuts = true), surfaceView = true)
        val a = video("a")
        val b = video("b")
        engine.prepare(a)
        val pa = playerOf(a)
        pa.ready()
        engine.play(a)
        engine.prepare(b)
        val pb = playerOf(b)
        pb.ready() // its source is open, its decoder is not

        engine.play(b)
        assertFalse(pa.hasSurface)
        assertFalse(pb.hasSurface)

        pb.decoderOpened()
        assertTrue(pb.hasSurface)
    }

    @Test
    fun `on SurfaceViews a clip whose decoder never reports takes the surface after a wait`() {
        start(GaplessVideoConfig(hardCuts = true), surfaceView = true)
        val a = video("a")
        val b = video("b")
        engine.prepare(a)
        playerOf(a).ready()
        engine.play(a)
        engine.prepare(b)
        val pb = playerOf(b)
        pb.ready()

        engine.play(b)
        assertFalse(pb.hasSurface)
        idle(1_010)
        assertTrue(pb.hasSurface)
    }

    @Test
    fun `on SurfaceViews a player whose decoder closes lets go of the surface until the next one is open`() {
        start(surfaceView = true)
        val a = video("a")
        engine.prepare(a)
        val pa = playerOf(a)
        pa.ready()
        engine.play(a)
        assertTrue(pa.hasSurface)

        pa.decoderClosed()
        assertFalse(pa.hasSurface)
        pa.decoderOpened()
        assertTrue(pa.hasSurface)
    }

    @Test
    fun `an exception on the staged clip's playback thread replaces its player and fails the clip`() {
        start()
        val a = video("a")
        playFirst(a)
        val b = video("b")
        engine.prepare(b)
        val broken = playerOf(b)
        val players = fakes.size

        engine.onPlaybackThreadCrash(engine.renderState.activeSlot.let { 1 - it }, NullPointerException("rtsp"))

        assertTrue("the broken player is released", broken.released)
        assertEquals("a new one takes its place", players + 1, fakes.size)
        assertEquals(listOf("b"), preloadErrors)
        assertTrue("the clip on screen is untouched", errors.isEmpty())
        assertFalse(playerOf(a).released)

        val c = video("c")
        engine.prepare(c)
        assertSame("the next clip loads into the new player", fakes.last(), playerOf(c))
    }

    @Test
    fun `an exception on the playing clip's playback thread is reported as a playback error`() {
        start()
        val a = video("a")
        playFirst(a)
        val broken = playerOf(a)

        engine.onPlaybackThreadCrash(engine.renderState.activeSlot, IllegalStateException("boom"))

        assertTrue(broken.released)
        assertEquals(1, errors.size)
        assertTrue(errors.single().contains("boom"))
    }

    @Test
    fun `an RTSP stream asked for over TCP gets a source of its own, and nothing else does`() {
        start()
        val tcp = PlaybackItem.Video(uri = "rtsp://camera.example/live", rtspOverTcp = true).apply { assetId = "tcp" }
        engine.prepare(tcp)
        assertTrue(playerOf(tcp).mediaSource is RtspMediaSource)

        engine.clear()
        val udp = PlaybackItem.Video(uri = "rtsp://camera.example/other").apply { assetId = "udp" }
        engine.prepare(udp)
        assertNull("the default leaves the transport to the player", playerOf(udp).mediaSource)

        engine.clear()
        val file = PlaybackItem.Video(uri = "https://example.com/file.mp4", rtspOverTcp = true).apply { assetId = "file" }
        engine.prepare(file)
        assertNull("the option means nothing for a file", playerOf(file).mediaSource)
    }

    @Test
    fun `on SurfaceViews a stream that can't seek is not restarted and starts on its next frame`() {
        start(surfaceView = true)
        val a = video("a")
        engine.prepare(a)
        val pa = playerOf(a)
        pa.seekable = false
        pa.ready()

        engine.play(a)

        assertTrue("a live stream is never seeked", pa.seeks.isEmpty())
        pa.releaseFrame()
        idle(0)
        assertEquals(listOf(a.playbackId), starts.map { it.first })
    }

    @Test
    fun `on SurfaceViews a clip is restarted on its new surface and reported once it shows there`() {
        start(surfaceView = true)
        val a = video("a")
        engine.prepare(a)
        val pa = playerOf(a)
        pa.ready()

        engine.play(a)

        assertEquals("a seek away and back makes the decoder start over on the surface", listOf(1L, 0L), pa.seeks)
        pa.releaseFrame()
        idle(0)
        assertTrue("that frame was decoded for the surface it had before", starts.isEmpty())

        pa.ready()
        pa.releaseFrame()
        idle(0)
        assertEquals(listOf(a.playbackId), starts.map { it.first })
    }

    @Test
    fun `on SurfaceViews an OMX decoder is not restarted and the clip starts on the frame after its still`() {
        start(surfaceView = true)
        val a = video("a")
        engine.prepare(a)
        val pa = playerOf(a)
        pa.decoderOpened("OMX.MTK.VIDEO.DECODER.AVC")
        pa.ready()

        engine.play(a)

        assertTrue(pa.hasSurface)
        assertTrue("its decoded frames move to the new surface with it", pa.seeks.isEmpty())
        pa.releaseFrame()
        idle(0)
        assertTrue("that was the frame it was paused on, drawn on the new surface", starts.isEmpty())

        pa.releaseFrame()
        idle(0)
        assertEquals(listOf(a.playbackId), starts.map { it.first })
    }

    @Test
    fun `on SurfaceViews a decoder that is not OMX is restarted on its new surface`() {
        start(surfaceView = true)
        val a = video("a")
        engine.prepare(a)
        val pa = playerOf(a)
        pa.decoderOpened("c2.mtk.avc.decoder")
        pa.ready()

        engine.play(a)

        assertEquals(listOf(1L, 0L), pa.seeks)
    }

    @Test
    fun `TextureViews are attached from the start and a cut does not seek`() {
        start()
        val a = video("a")
        playFirst(a)

        assertTrue(playerOf(a).seeks.isEmpty())
        assertFalse(playerOf(a).hasSurface)
    }

    @Test
    fun `on SurfaceViews a retired clip keeps its layout when its slot is cleared`() {
        start(surfaceView = true)
        val a = video("a", Framing(placement = GaplessPlacement(width = 0.5f)))
        playFirst(a)
        val pa = playerOf(a)

        engine.retire()
        idle(600)

        assertEquals("it would fill the layer over the layers under it", a.framing, shownFraming())
        assertTrue("the clip itself is gone", pa.stops > 0)
    }

    @Test
    fun `on SurfaceViews a hard cut from an image lays the surface out for the new clip at once`() {
        start(GaplessVideoConfig(hardCuts = true), surfaceView = true)
        val a = video("a", Framing(placement = GaplessPlacement(width = 0.5f)))
        val b = video("b", Framing(placement = GaplessPlacement(x = 0.5f, width = 0.5f)))
        playFirst(a)
        engine.retire() // an image took over
        engine.prepare(b) // parked: a still holds its decoder

        engine.play(b)

        assertEquals("no frame of this engine is on screen to hold", b.framing, shownFraming())
    }

    @Test
    fun `on SurfaceViews a hard cut between clips keeps the outgoing layout until the new clip draws`() {
        start(GaplessVideoConfig(hardCuts = true), surfaceView = true)
        val a = video("a", Framing(placement = GaplessPlacement(width = 0.5f)))
        val b = video("b", Framing(placement = GaplessPlacement(x = 0.5f, width = 0.5f)))
        playFirst(a)
        engine.prepare(b)

        engine.play(b)
        assertEquals(a.framing, shownFraming())

        playerOf(b).firstFrame()
        assertEquals(b.framing, shownFraming())
    }

    @Test
    fun `on SurfaceViews a clip parked behind a retired one gets its decoder once that one is gone`() {
        start(GaplessVideoConfig(hardCuts = true), surfaceView = true)
        val a = video("a")
        val b = video("b")
        playFirst(a)
        engine.retire() // an image took over; a is held on its surface a moment longer
        engine.prepare(b)
        val pb = playerOf(b)
        assertTrue("parked behind a", pb.videoOff)

        idle(600)

        assertFalse("staged with its decoder, for a cut that is not a hard cut", pb.videoOff)
    }

    private fun shownFraming() =
        if (engine.renderState.activeSlot == 0) engine.renderState.framingA else engine.renderState.framingB

    private fun playFirst(item: PlaybackItem.Video) {
        engine.prepare(item)
        playerOf(item).firstFrame()
        engine.play(item)
        playerOf(item).playbackState = Player.STATE_READY
    }

    private fun playerOf(item: PlaybackItem.Video): FakePlayer = fakes.last { it.uri == item.uri }

    private fun h264(width: Int = 1920, height: Int = 1080, fps: Float = 30f) = Format.Builder()
        .setSampleMimeType(MimeTypes.VIDEO_H264).setCodecs("avc1.640028").setWidth(width).setHeight(height).setFrameRate(fps).build()

    /** Plays [a] with reuseDecoder on, prepares [b], and lets the probe read [b]'s tracks as [format]. */
    private fun playAndQueue(a: PlaybackItem.Video, b: PlaybackItem.Video, format: Format = h264()): FakePlayer {
        playFirst(a)
        val pa = playerOf(a)
        pa.videoFormat = h264()
        pa.ready()
        engine.prepare(b)
        fakes.first { it !== pa }.tracks(format)
        return pa
    }

    private fun video(id: String, framing: Framing = Framing(), size: ContentSize? = null) =
        PlaybackItem.Video(uri = "https://example.com/$id.mp4", mimeType = "video/mp4", sizeHint = size, framing = framing)
            .apply { assetId = id }

    /** The TextureView the layer shows. */
    private fun shownView(): View {
        val st = engine.renderState
        val view = if (st.activeSlot == 0) st.viewOfA else st.viewOfB
        return if (view == 0) st.viewA else st.viewB
    }

    private fun shownSize() = if (engine.renderState.activeSlot == 0) engine.renderState.sizeA else engine.renderState.sizeB

    private fun framingOf(slot: Int) = if (slot == 0) engine.renderState.framingA else engine.renderState.framingB

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun httpError(status: Int) = PlaybackException(
        "HTTP $status",
        HttpDataSource.InvalidResponseCodeException(
            status, null, null, emptyMap(), DataSpec(Uri.parse("https://example.com")), ByteArray(0),
        ),
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
    )

    /** A stand-in ExoPlayer that records what the engine does to it. */
    private class FakePlayer {
        val mock: ExoPlayer = mockk(relaxed = true)
        var requestHeaders: () -> Map<String, String> = { emptyMap() }
        lateinit var listener: Player.Listener
        var analytics: AnalyticsListener? = null
        var frameListener: VideoFrameMetadataListener? = null
        var prepares = 0
        var preparesSinceMedia = 0
        var stops = 0
        var released = false
        var hasSurface = false
        var textureView: TextureView? = null
        var playbackState = Player.STATE_IDLE
        var position = 0L
        var positionReads = 0
        var mediaItem: MediaItem? = null
        var speed = 1f
        val seeks = mutableListOf<Long>()
        var duration = 60_000L
        /** How much media the player holds ahead of its position; none means its source sent nothing. */
        var buffered = 2_000L
        var frameRate = 30f
        /** The formats the player reports for the clip it plays; null leaves the defaults. */
        var videoFormat: Format? = null
        var audioFormat: Format? = null
        private var playWhenReady = false
        private var volume = 1f
        private var params: TrackSelectionParameters = TrackSelectionParameters.DEFAULT

        val uri: String? get() = mediaItem?.localConfiguration?.uri?.toString()
        var opensAhead = 0
        /** Set when the engine built the clip's source itself and didn't leave it to the player. */
        var mediaSource: MediaSource? = null
        var seekable = true
        /** The player's list of clips, of which [index] is the one playing. */
        val playlist = mutableListOf<MediaItem>()
        var index = 0
        var pauseAtEnd = false
        var nextSeeks = 0
        val videoOff: Boolean get() = C.TRACK_TYPE_VIDEO in params.disabledTrackTypes
        val audioOff: Boolean get() = C.TRACK_TYPE_AUDIO in params.disabledTrackTypes

        init {
            every { mock.addListener(any()) } answers { listener = firstArg() }
            every { mock.addAnalyticsListener(any()) } answers { analytics = firstArg() }
            every { mock.setVideoFrameMetadataListener(any()) } answers { frameListener = firstArg() }
            // With its tracks off a prepare only opens the source; it counts once they are on.
            every { mock.prepare() } answers {
                if (C.TRACK_TYPE_VIDEO in params.disabledTrackTypes) {
                    opensAhead++
                } else {
                    prepares++
                    preparesSinceMedia++
                    playbackState = Player.STATE_BUFFERING
                }
            }
            every { mock.stop() } answers {
                stops++
                playbackState = Player.STATE_IDLE
            }
            every { mock.release() } answers { released = true }
            every { mock.setVideoSurfaceView(any()) } answers { hasSurface = true }
            every { mock.setVideoTextureView(any()) } answers { textureView = firstArg() }
            every { mock.clearVideoSurface() } answers { textureView = null }
            every { mock.clearVideoSurfaceView(any()) } answers { hasSurface = false }
            every { mock.playbackState } answers { playbackState }
            every { mock.isCurrentMediaItemSeekable } answers { seekable }
            every { mock.currentPosition } answers {
                positionReads++
                position
            }
            every { mock.playWhenReady } answers { playWhenReady }
            every { mock.playWhenReady = any() } answers { playWhenReady = firstArg() }
            every { mock.volume } answers { volume }
            every { mock.volume = any() } answers { volume = firstArg() }
            every { mock.trackSelectionParameters } answers { params }
            every { mock.trackSelectionParameters = any() } answers { params = firstArg() }
            every { mock.setMediaItem(any<MediaItem>()) } answers {
                mediaItem = firstArg()
                playlist.clear(); playlist += firstArg<MediaItem>(); index = 0
                mediaSource = null
                preparesSinceMedia = 0
            }
            every { mock.setMediaItem(any<MediaItem>(), any<Long>()) } answers {
                mediaItem = firstArg()
                playlist.clear(); playlist += firstArg<MediaItem>(); index = 0
                position = secondArg()
                preparesSinceMedia = 0
            }
            every { mock.setMediaSource(any<MediaSource>()) } answers {
                mediaSource = firstArg()
                mediaItem = mediaSource?.mediaItem
                playlist.clear(); mediaItem?.let { playlist += it }; index = 0
                preparesSinceMedia = 0
            }
            every { mock.clearMediaItems() } answers { mediaItem = null; playlist.clear(); index = 0 }
            every { mock.addMediaItem(any<MediaItem>()) } answers { playlist += firstArg<MediaItem>() }
            every { mock.mediaItemCount } answers { playlist.size }
            every { mock.getMediaItemAt(any()) } answers { playlist[firstArg()] }
            every { mock.currentMediaItemIndex } answers { index }
            every { mock.removeMediaItem(any()) } answers {
                val i = firstArg<Int>()
                playlist.removeAt(i)
                if (i < index) index--
            }
            every { mock.removeMediaItems(any(), any()) } answers {
                val from = firstArg<Int>()
                val to = secondArg<Int>()
                repeat(to - from) { playlist.removeAt(from) }
                if (index >= to) index -= to - from
            }
            every { mock.pauseAtEndOfMediaItems } answers { pauseAtEnd }
            every { mock.pauseAtEndOfMediaItems = any() } answers { pauseAtEnd = firstArg() }
            every { mock.seekToNextMediaItem() } answers {
                nextSeeks++
                moveToNext(Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
            }
            every { mock.setPlaybackSpeed(any()) } answers { speed = firstArg() }
            every { mock.playbackParameters } answers { PlaybackParameters(speed) }
            every { mock.seekTo(any<Long>()) } answers {
                position = firstArg()
                seeks += firstArg<Long>()
            }
            every { mock.duration } answers { duration }
            every { mock.totalBufferedDuration } answers { buffered }
            every { mock.videoFormat } answers { videoFormat ?: Format.Builder().setFrameRate(frameRate).build() }
            every { mock.audioFormat } answers { audioFormat }
        }

        fun firstFrame() = listener.onRenderedFirstFrame()

        /** The player moves on to the next clip in its list. */
        fun moveToNext(reason: Int = Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
            index++
            mediaItem = playlist[index]
            position = 0L
            listener.onMediaItemTransition(mediaItem, reason)
        }

        /** An error loading the clip at [item] in the list, ahead of the one playing. */
        fun errorAhead(item: Int) {
            val uids = playlist.indices.map { Any() }
            every { mock.currentTimeline } returns object : Timeline() {
                override fun getWindowCount() = uids.size
                override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long) = window
                override fun getPeriodCount() = uids.size
                override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean) =
                    period.set(uids[periodIndex], uids[periodIndex], periodIndex, C.TIME_UNSET, 0L)
                override fun getIndexOfPeriod(uid: Any) = uids.indexOf(uid)
                override fun getUidOfPeriod(periodIndex: Int) = uids[periodIndex]
            }
            val source = ExoPlaybackException.createForSource(IOException("not found"), PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
            // Media3 sets the period on its own errors only.
            val copy = ExoPlaybackException::class.java.getDeclaredMethod("copyWithMediaPeriodId", MediaSource.MediaPeriodId::class.java)
            copy.isAccessible = true
            fire(copy.invoke(source, MediaSource.MediaPeriodId(uids[item])) as ExoPlaybackException)
        }

        /** The player has opened its video decoder. */
        fun decoderOpened(name: String = "decoder") =
            analytics!!.onVideoDecoderInitialized(mockk(relaxed = true), name, 0L, 0L)

        fun decoderClosed() = analytics!!.onVideoDecoderReleased(mockk(relaxed = true), "decoder")

        /** The player has buffered enough to play. */
        fun ready() {
            playbackState = Player.STATE_READY
            listener.onPlaybackStateChanged(Player.STATE_READY)
        }

        /** The player reaching the end of its media. */
        fun end() {
            playbackState = Player.STATE_ENDED
            listener.onPlaybackStateChanged(Player.STATE_ENDED)
        }

        /** The playback thread releasing a frame for display. */
        fun releaseFrame() =
            frameListener?.onVideoFrameAboutToBeRendered(0L, System.nanoTime(), Format.Builder().build(), null)

        fun error(code: Int) = fire(PlaybackException("error $code", null, code))

        /** The player lists its tracks: one video track of [width] by [height]. */
        fun videoTrack(width: Int, height: Int) {
            val format = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(width).setHeight(height).build()
            val group = Tracks.Group(TrackGroup(format), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false))
            listener.onTracksChanged(Tracks(listOf(group)))
        }

        /** The player lists its tracks: [formats], one group each. */
        fun tracks(vararg formats: Format) {
            val groups = formats.map {
                Tracks.Group(TrackGroup(it), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false))
            }
            listener.onTracksChanged(Tracks(groups))
        }

        fun fire(error: PlaybackException) {
            playbackState = Player.STATE_IDLE
            listener.onPlayerError(error)
        }
    }
}
