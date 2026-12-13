package io.screenly.labs.gapless

import io.screenly.labs.gapless.internal.ContentSize
import io.screenly.labs.gapless.internal.Framing
import io.screenly.labs.gapless.internal.PlaybackItem
import io.screenly.labs.gapless.internal.PlayerCommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class GaplessControllerTest {

    // Readiness checks hop to Dispatchers.Main; point it at the test scheduler.
    @BeforeEach
    fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private val preloadMs = 2_000L
    private val readyTimeoutMs = 10_000L

    /** A controller wired to a fake player that records commands and events. */
    private inner class Harness(
        scope: TestScope,
        val autoShow: Boolean = true,
        clock: GaplessClock = GaplessClock.Wall,
    ) {
        val controller = GaplessController(scope.backgroundScope, preloadMs, readyTimeoutMs, clock)
        val commands = mutableListOf<PlayerCommand>()
        val events = mutableListOf<GaplessEvent>()
        val ready = mutableSetOf<UUID>()

        init {
            controller.isReadyProvider = { it in ready }
            scope.backgroundScope.launch {
                controller.commands.collect {
                    commands += it
                    // Like a player whose content shows the moment it is played.
                    if (autoShow && it is PlayerCommand.Play) controller.onShown(it.item.playbackId, null)
                }
            }
            scope.backgroundScope.launch { controller.events.collect { events += it } }
        }

        val current: GaplessAsset? get() = controller.currentState.value?.asset
        val plays: List<PlaybackItem> get() = commands.filterIsInstance<PlayerCommand.Play>().map { it.item }
        val prepares: List<PlaybackItem> get() = commands.filterIsInstance<PlayerCommand.Prepare>().map { it.item }
        fun lastPrepared(): PlaybackItem = prepares.last()
        inline fun <reified T : GaplessEvent> eventsOf(): List<T> = events.filterIsInstance<T>()
    }

    private fun video(id: String, width: Int? = null, height: Int? = null) =
        GaplessAsset.Video(id = id, uri = "file:///$id.mp4", mimeType = "video/mp4", width = width, height = height)

    /**
     * Runs past every timer the controller can set. The controller lives in backgroundScope,
     * which advanceUntilIdle() treats as idle, so time has to be advanced explicitly.
     */
    private fun TestScope.settle() {
        advanceTimeBy(preloadMs + readyTimeoutMs + 1)
        runCurrent()
    }

    /** Starts [asset] and lets the preload window run out so it is on screen. */
    private fun TestScope.started(asset: GaplessAsset): Harness =
        Harness(this).also {
            runCurrent()
            it.controller.start(asset)
            settle()
        }

    // With no player composed

    /** A controller nothing is attached to: no readiness provider and nobody reading its commands. */
    private fun TestScope.detached(): Pair<GaplessController, MutableList<GaplessEvent>> {
        val controller = GaplessController(backgroundScope, preloadMs, readyTimeoutMs)
        val events = mutableListOf<GaplessEvent>()
        backgroundScope.launch { controller.events.collect { events += it } }
        return controller to events
    }

    /** What a player composed now would be given. */
    private fun TestScope.backlog(controller: GaplessController): List<PlayerCommand> {
        val commands = mutableListOf<PlayerCommand>()
        val job = backgroundScope.launch { controller.commands.collect { commands += it } }
        runCurrent()
        job.cancel()
        return commands
    }

    @Test
    fun `a start before the player is composed waits for it`() = runTest {
        val (controller, events) = detached()
        controller.start(video("a"))
        settle()

        val commands = backlog(controller)
        assertEquals(listOf("Prepare a", "Play a"), commands.map(::describe))
        assertTrue(events.none { it is GaplessEvent.Started }) // nothing is on screen yet
    }

    @Test
    fun `a schedule that runs on with no player leaves only its latest commands`() = runTest {
        val (controller, events) = detached()
        controller.start(video("a"))
        settle()
        for (id in listOf("b", "c", "d", "e")) {
            controller.prepareNext(video(id))
            runCurrent()
            controller.play(video(id))
            settle()
        }
        controller.prepareNext(video("f"))
        runCurrent()

        assertEquals(listOf("Prepare e", "Play e", "Prepare f"), backlog(controller).map(::describe))
        assertTrue(events.none { it is GaplessEvent.Started })
    }

    @Test
    fun `a stop with no player clears what was waiting for one`() = runTest {
        val (controller, _) = detached()
        controller.start(video("a"))
        settle()
        controller.stop()
        runCurrent()

        assertEquals(listOf("Stop"), backlog(controller).map(::describe))
    }

    @Test
    fun `an asset played before the player was composed starts once the player shows it`() = runTest {
        val (controller, events) = detached()
        controller.start(video("a"))
        settle()
        assertTrue(events.none { it is GaplessEvent.Started })

        controller.isReadyProvider = { true }
        val play = backlog(controller).filterIsInstance<PlayerCommand.Play>().single()
        controller.onShown(play.item.playbackId, null)
        runCurrent()

        assertEquals("a", events.filterIsInstance<GaplessEvent.Started>().single().asset.id)
    }

    private fun describe(command: PlayerCommand): String = when (command) {
        is PlayerCommand.Prepare -> "Prepare ${command.item.assetId}"
        is PlayerCommand.Play -> "Play ${command.item.assetId}"
        PlayerCommand.Stop -> "Stop"
    }

    // start()

    @Test
    fun `start prepares the asset and shows it after preloadMs`() = runTest {
        val h = Harness(this)
        runCurrent()
        val a = video("a")

        h.controller.start(a)
        runCurrent()
        assertEquals(1, h.prepares.size)
        assertEquals("a", h.lastPrepared().assetId)
        assertNull(h.current)

        advanceTimeBy(preloadMs - 1)
        runCurrent()
        assertNull(h.current)

        advanceTimeBy(2)
        runCurrent()
        assertEquals(a, h.current)
        assertSame(h.prepares.single(), h.plays.single())
        assertEquals(listOf("a"), h.eventsOf<GaplessEvent.Started>().map { it.asset.id })
        assertTrue(h.eventsOf<GaplessEvent.Ended>().isEmpty())
    }

    @Test
    fun `stop tells the player to stop, and a start afterwards plays again`() = runTest {
        val h = Harness(this)
        h.controller.start(video("a"))
        advanceTimeBy(preloadMs + 1)
        runCurrent()
        assertEquals(1, h.plays.size)

        h.controller.stop()
        runCurrent()
        assertEquals(PlayerCommand.Stop, h.commands.last())
        assertNull(h.current)

        h.controller.start(video("b"))
        advanceTimeBy(preloadMs + 1)
        runCurrent()
        assertEquals("b", h.current?.id)
        assertTrue(h.commands.last() is PlayerCommand.Play)
    }

    @Test
    fun `stop before the preload window ends shows nothing`() = runTest {
        val h = Harness(this)
        runCurrent()
        h.controller.start(video("a"))
        runCurrent()

        h.controller.stop()
        settle()

        assertNull(h.current)
        assertTrue(h.plays.isEmpty())
    }

    @Test
    fun `a failed start leaves nothing on screen`() = runTest {
        val h = Harness(this)
        runCurrent()
        h.controller.start(video("a"))
        runCurrent()

        h.controller.onPreloadError("a", "boom")
        settle()

        assertNull(h.current)
        assertTrue(h.plays.isEmpty())
        assertEquals("a", h.eventsOf<GaplessEvent.PreloadError>().single().asset.id)
    }

    // prepareNext() + play()

    @Test
    fun `play of a staged asset cuts immediately and ends the previous one`() = runTest {
        val a = video("a")
        val b = video("b")
        val h = started(a)

        h.controller.prepareNext(b)
        runCurrent()
        val staged = h.lastPrepared()

        h.controller.play(b)
        runCurrent()

        assertEquals(b, h.current)
        assertSame(staged, h.plays.last())
        val ended = h.eventsOf<GaplessEvent.Ended>().single()
        assertEquals("a", ended.asset.id)
        val endedAt = h.events.indexOf(ended)
        val startedB = h.events.indexOfFirst { it is GaplessEvent.Started && it.asset.id == "b" }
        assertTrue(endedAt < startedB, "Ended(a) should come before Started(b)")
    }

    @Test
    fun `play of an unstaged asset waits until the player reports it ready`() = runTest {
        val h = started(video("a"))
        val b = video("b")

        h.controller.play(b)
        runCurrent()
        val item = h.lastPrepared()
        assertEquals("b", item.assetId)

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals("a", h.current?.id)

        h.ready += item.playbackId
        advanceTimeBy(100)
        runCurrent()
        assertEquals(b, h.current)
        assertSame(item, h.plays.last())
    }

    @Test
    fun `prepareNext during a waiting play is held until the cut, then staged`() = runTest {
        val h = started(video("a"))
        val b = video("b")
        val c = video("c")

        h.controller.play(b)
        h.controller.prepareNext(c)
        runCurrent()
        // The hidden slot stays with the asset being waited for.
        assertEquals(listOf("a", "b"), h.prepares.map { it.assetId })

        h.ready += h.lastPrepared().playbackId
        advanceTimeBy(100)
        runCurrent()
        assertEquals(b, h.current)
        assertEquals(listOf("a", "b", "c"), h.prepares.map { it.assetId })

        val staged = h.lastPrepared()
        h.controller.play(c)
        runCurrent()
        assertEquals(c, h.current)
        assertSame(staged, h.plays.last()) // cut to without another load
    }

    @Test
    fun `prepareNext during start's preload window is held until the first asset shows`() = runTest {
        val h = Harness(this)
        h.controller.start(video("a"))
        h.controller.prepareNext(video("b"))
        runCurrent()
        assertEquals(listOf("a"), h.prepares.map { it.assetId })

        advanceTimeBy(preloadMs + 1)
        runCurrent()
        assertEquals("a", h.current?.id)
        assertEquals(listOf("a", "b"), h.prepares.map { it.assetId })
    }

    @Test
    fun `a held prepareNext is staged when the asset being waited for fails`() = runTest {
        val h = started(video("a"))

        h.controller.play(video("b"))
        h.controller.prepareNext(video("c"))
        runCurrent()
        h.controller.onPreloadError("b", "404")
        settle()

        assertEquals("a", h.current?.id)
        assertEquals(listOf("a", "b", "c"), h.prepares.map { it.assetId })
    }

    @Test
    fun `a newer play drops the prepareNext held for the one it supersedes`() = runTest {
        val h = started(video("a"))

        h.controller.play(video("b"))
        h.controller.prepareNext(video("c"))
        h.controller.play(video("d"))
        runCurrent()
        h.ready += h.lastPrepared().playbackId
        advanceTimeBy(100)
        runCurrent()

        assertEquals("d", h.current?.id)
        assertEquals(listOf("a", "b", "d"), h.prepares.map { it.assetId })
    }

    @Test
    fun `readiness of a different item does not release the wait`() = runTest {
        val h = started(video("a"))
        h.ready += h.plays.single().playbackId // the item on screen is ready, the new one is not

        h.controller.play(video("b"))
        advanceTimeBy(readyTimeoutMs / 2)
        runCurrent()

        assertEquals("a", h.current?.id)
    }

    @Test
    fun `play of an unstaged asset that never becomes ready cuts after readyTimeoutMs`() = runTest {
        val h = started(video("a"))

        h.controller.play(video("b"))
        advanceTimeBy(readyTimeoutMs - 100)
        runCurrent()
        assertEquals("a", h.current?.id)

        advanceTimeBy(200)
        runCurrent()
        assertEquals("b", h.current?.id)
    }

    @Test
    fun `a preload error cancels the transition waiting on that asset`() = runTest {
        val h = started(video("a"))

        h.controller.play(video("b"))
        runCurrent()
        h.controller.onPreloadError("b", "404")
        settle()

        assertEquals("a", h.current?.id)
        assertEquals(1, h.plays.size)
        assertEquals("b", h.eventsOf<GaplessEvent.PreloadError>().single().asset.id)
    }

    @Test
    fun `a staged asset that failed is prepared again on play instead of cut to`() = runTest {
        val h = started(video("a"))
        val b = video("b")

        h.controller.prepareNext(b)
        runCurrent()
        val failed = h.lastPrepared()
        h.controller.onPreloadError("b", "decoder error")
        runCurrent()

        h.controller.play(b)
        runCurrent()

        val retry = h.lastPrepared()
        assertNotEquals(failed.playbackId, retry.playbackId)
        assertEquals("a", h.current?.id)
    }

    @Test
    fun `a newer play supersedes one still waiting`() = runTest {
        val h = started(video("a"))

        h.controller.play(video("b"))
        runCurrent()
        val b = h.lastPrepared()
        h.controller.play(video("c"))
        runCurrent()
        val c = h.lastPrepared()

        h.ready += b.playbackId
        h.ready += c.playbackId
        settle()

        assertEquals("c", h.current?.id)
        assertFalse(h.eventsOf<GaplessEvent.Started>().any { it.asset.id == "b" })
    }

    // Started waits for the player to show the asset

    /** Plays [first], reported shown, then plays [second] without reporting it. */
    private fun TestScope.cutToUnshown(h: Harness, first: GaplessAsset, second: GaplessAsset) {
        runCurrent()
        h.controller.start(first)
        advanceTimeBy(preloadMs + 1)
        runCurrent()
        h.controller.onShown(h.plays.last().playbackId, null)
        runCurrent()
        h.controller.prepareNext(second)
        runCurrent()
        h.controller.play(second)
        runCurrent()
    }

    @Test
    fun `Started and Ended wait until the player shows the new asset`() = runTest {
        val h = Harness(this, autoShow = false)
        val a = video("a")
        val b = video("b")
        cutToUnshown(h, a, b)

        assertEquals(listOf("a"), h.eventsOf<GaplessEvent.Started>().map { it.asset.id })
        assertTrue(h.eventsOf<GaplessEvent.Ended>().isEmpty())
        assertEquals(a, h.current)

        h.controller.onShown(h.plays.last().playbackId, 1_234L)
        runCurrent()
        assertEquals(listOf("a", "b"), h.eventsOf<GaplessEvent.Started>().map { it.asset.id })
        assertEquals(listOf("a"), h.eventsOf<GaplessEvent.Ended>().map { it.asset.id })
        assertEquals(1_234L, h.eventsOf<GaplessEvent.Started>().last().timestamp)
        assertEquals(1_234L, h.controller.currentState.value?.startedAt)
        assertEquals(b, h.current)
    }

    @Test
    fun `Started is emitted anyway when the player never reports the asset shown`() = runTest {
        val h = Harness(this, autoShow = false)
        cutToUnshown(h, video("a"), video("b"))

        advanceTimeBy(readyTimeoutMs - 1)
        runCurrent()
        assertEquals(1, h.eventsOf<GaplessEvent.Started>().size)

        advanceTimeBy(2)
        runCurrent()
        assertEquals(listOf("a", "b"), h.eventsOf<GaplessEvent.Started>().map { it.asset.id })
    }

    @Test
    fun `an asset cut away from before it showed gets neither Started nor Ended`() = runTest {
        val h = Harness(this, autoShow = false)
        cutToUnshown(h, video("a"), video("b"))
        val skipped = h.plays.last().playbackId

        h.controller.prepareNext(video("c"))
        runCurrent()
        h.controller.play(video("c"))
        runCurrent()
        h.controller.onShown(skipped, null)
        runCurrent()
        assertEquals(listOf("a"), h.eventsOf<GaplessEvent.Started>().map { it.asset.id })

        h.controller.onShown(h.plays.last().playbackId, null)
        runCurrent()
        assertEquals(listOf("a", "c"), h.eventsOf<GaplessEvent.Started>().map { it.asset.id })
        assertEquals(listOf("a"), h.eventsOf<GaplessEvent.Ended>().map { it.asset.id })
    }

    @Test
    fun `a failure before the new asset shows ends the old one and reports the new one`() = runTest {
        val h = Harness(this, autoShow = false)
        cutToUnshown(h, video("a"), video("b"))

        h.controller.onPlaybackError("decoder failed")
        runCurrent()
        assertEquals(listOf("a"), h.eventsOf<GaplessEvent.Ended>().map { it.asset.id })
        assertEquals(listOf("b"), h.eventsOf<GaplessEvent.PlaybackError>().map { it.asset.id })
        assertEquals(1, h.eventsOf<GaplessEvent.Started>().size)

        // The timeout for the failed asset no longer fires.
        settle()
        assertEquals(1, h.eventsOf<GaplessEvent.Started>().size)
    }

    // Errors and shutdown

    @Test
    fun `a playback error clears the current state and reports the asset`() = runTest {
        val h = started(video("a"))

        h.controller.onPlaybackError("decoder died")
        runCurrent()

        assertNull(h.current)
        val error = h.eventsOf<GaplessEvent.PlaybackError>().single()
        assertEquals("a", error.asset.id)
        assertEquals("decoder died", error.message)
    }

    @Test
    fun `an error on the asset on screen leaves a play of another one waiting for it`() = runTest {
        val h = started(video("a"))
        val b = video("b")
        h.controller.play(b)
        runCurrent()
        val item = h.lastPrepared()

        h.controller.onPlaybackError("decoder died")
        runCurrent()
        assertEquals("a", h.eventsOf<GaplessEvent.PlaybackError>().single().asset.id)

        h.ready += item.playbackId
        advanceTimeBy(100)
        runCurrent()
        assertEquals(b, h.current)
        assertSame(item, h.plays.last())
        assertEquals("b", h.eventsOf<GaplessEvent.Started>().last().asset.id)
    }

    @Test
    fun `players rebuilt start again what was on screen, and stage again what was next`() = runTest {
        val h = started(video("a"))
        h.controller.prepareNext(video("b"))
        runCurrent()

        h.controller.onPlayerDetached()
        h.controller.onPlayerAttached()
        settle()

        assertEquals("a", h.current?.id)
        assertEquals("a", h.plays.last().assetId)
        assertEquals(2, h.eventsOf<GaplessEvent.Started>().count { it.asset.id == "a" })
        assertEquals("b", h.lastPrepared().assetId)
        assertTrue(h.eventsOf<GaplessEvent.PlaybackError>().isEmpty())
    }

    @Test
    fun `players rebuilt resume the video on screen where it was, as soon as it can show`() = runTest {
        val h = started(video("a"))
        val playing = h.plays.last()

        h.controller.onPlayerDetached(playing.playbackId to 4_200L)
        h.controller.onPlayerAttached()
        runCurrent()
        val resumed = h.lastPrepared() as PlaybackItem.Video
        assertEquals(4_200L, resumed.startPositionMs)
        h.ready += resumed.playbackId
        advanceTimeBy(200)
        runCurrent()

        assertSame(resumed, h.plays.last(), "cut to once ready, not after the preload window")
    }

    @Test
    fun `players rebuilt start from the beginning a video that wasn't the one on screen`() = runTest {
        val h = started(video("a"))

        h.controller.onPlayerDetached(UUID.randomUUID() to 4_200L)
        h.controller.onPlayerAttached()
        settle()

        assertNull((h.plays.last() as PlaybackItem.Video).startPositionMs)
    }

    @Test
    fun `players rebuilt during a play's wait start the asset it was waiting for`() = runTest {
        val h = started(video("a"))
        h.controller.play(video("b"))
        runCurrent()

        h.controller.onPlayerDetached()
        h.controller.onPlayerAttached()
        settle()

        assertEquals("b", h.current?.id)
        assertEquals("b", h.eventsOf<GaplessEvent.Started>().last().asset.id)
    }

    @Test
    fun `a command between the players' release and the next ones is what plays`() = runTest {
        val h = started(video("a"))

        h.controller.onPlayerDetached()
        h.controller.start(video("c"))
        h.controller.onPlayerAttached()
        settle()

        assertEquals("c", h.current?.id)
        assertTrue(h.plays.none { it.assetId == "a" && it !== h.plays.first() })
    }

    @Test
    fun `rebuilding layer 0's players leaves the other layers playing`() = runTest {
        val h = started(video("a"))
        h.controller.start(ticker("t"))
        val layer1 = commandsOf(h, 1)
        settle()

        h.controller.onPlayerDetached()
        h.controller.onPlayerAttached()
        settle()

        assertEquals("t", h.controller.currentState(1).value?.asset?.id)
        assertFalse(layer1.contains(PlayerCommand.Stop))
        assertEquals("a", h.current?.id)
    }

    @Test
    fun `close during a transition does not throw and ignores later calls`() = runTest {
        val h = Harness(this)
        runCurrent()
        h.controller.start(video("a"))
        runCurrent()

        h.controller.close()
        h.controller.start(video("b"))
        settle()

        assertNull(h.current)
        assertTrue(h.plays.isEmpty())
    }

    // Completed

    @Test
    fun `the end of the current video is reported as Completed`() = runTest {
        val h = started(video("a"))
        val a = h.plays.single()

        h.controller.onCompleted(a.playbackId)
        runCurrent()

        val completed = h.eventsOf<GaplessEvent.Completed>().single()
        assertEquals("a", completed.asset.id)
        assertEquals(a.playbackId, completed.playbackId)
        assertEquals("a", h.current?.id) // still on screen until the next play()
    }

    @Test
    fun `a clip refused for the decoder limit gets DecoderLimitReached and then PlaybackError`() = runTest {
        val h = started(video("a"))
        val a = h.plays.single()

        h.controller.onDecoderLimit(a.playbackId, limit = 1, rejected = true)
        h.controller.onPlaybackError("No video decoder is free")
        runCurrent()

        val limit = h.eventsOf<GaplessEvent.DecoderLimitReached>().single()
        assertEquals("a", limit.asset.id)
        assertEquals(a.playbackId, limit.playbackId)
        assertEquals(1, limit.maxVideoDecoders)
        assertTrue(limit.rejected)
        assertEquals("a", h.eventsOf<GaplessEvent.PlaybackError>().single().asset.id)
        assertNull(h.current)
    }

    @Test
    fun `a fault the player recovered from reaches the host as Recovered, and a stale one doesn't`() = runTest {
        val h = started(video("a"))
        val a = h.plays.single()

        h.controller.onRecovered(a.playbackId, GaplessEvent.Recovered.Cause.Stall, 1, otherDecoderOpen = true, message = "stuck")
        h.controller.onRecovered(java.util.UUID.randomUUID(), GaplessEvent.Recovered.Cause.Decoder, 1, false, "old clip")
        runCurrent()

        val recovered = h.eventsOf<GaplessEvent.Recovered>().single()
        assertEquals("a", recovered.asset.id)
        assertEquals(a.playbackId, recovered.playbackId)
        assertEquals(GaplessEvent.Recovered.Cause.Stall, recovered.cause)
        assertEquals(1, recovered.attempt)
        assertTrue(recovered.otherDecoderOpen)
        assertEquals("a", h.current?.id)
    }

    @Test
    fun `the end of a video already replaced or stopped is not reported`() = runTest {
        val h = started(video("a"))
        val a = h.plays.single()
        h.controller.prepareNext(video("b"))
        runCurrent()
        h.controller.play(video("b"))
        runCurrent()

        h.controller.onCompleted(a.playbackId)
        runCurrent()
        assertTrue(h.eventsOf<GaplessEvent.Completed>().isEmpty())

        val b = h.plays.last()
        h.controller.stop()
        h.controller.onCompleted(b.playbackId)
        runCurrent()
        assertTrue(h.eventsOf<GaplessEvent.Completed>().isEmpty())
    }

    // Start times

    @Test
    fun `a staged video played with a start time gets the controller's clock and that time`() = runTest {
        val clock = GaplessClock { 42L }
        val h = Harness(this, clock = clock)
        runCurrent()
        h.controller.start(video("a"))
        settle()
        h.controller.prepareNext(video("b"))
        runCurrent()

        h.controller.play(video("b"), startAtMs = 30L)
        runCurrent()

        val timeline = (h.plays.last() as PlaybackItem.Video).timeline!!
        assertSame(clock, timeline.clock)
        assertEquals(30L, timeline.startAtMs)
        assertEquals(42L - 30L, timeline.expectedPositionMs())
    }

    @Test
    fun `a video played with a start time still ahead is cut to only once it's due`() = runTest {
        val h = Harness(this, clock = GaplessClock { testScheduler.currentTime })
        runCurrent()
        h.controller.start(video("a"))
        settle()
        h.controller.prepareNext(video("b"))
        runCurrent()
        val plays = h.plays.size
        val due = testScheduler.currentTime + 1_500L

        h.controller.play(video("b"), startAtMs = due)
        advanceTimeBy(1_499L)
        runCurrent()
        assertEquals(plays, h.plays.size, "not cut to before its start")

        advanceTimeBy(2L)
        runCurrent()
        assertEquals(plays + 1, h.plays.size)
        assertEquals(due, (h.plays.last() as PlaybackItem.Video).timeline?.startAtMs)
    }

    @Test
    fun `an image played with a start time still ahead is cut to only once it's due`() = runTest {
        val h = Harness(this, clock = GaplessClock { testScheduler.currentTime })
        runCurrent()
        h.controller.start(video("a"))
        settle()
        val image = GaplessAsset.Image("i", "photo.jpg")
        h.controller.prepareNext(image)
        runCurrent()
        val plays = h.plays.size
        val due = testScheduler.currentTime + 1_500L

        h.controller.play(image, startAtMs = due)
        advanceTimeBy(1_499L)
        runCurrent()
        assertEquals(plays, h.plays.size, "not cut to before its start")

        advanceTimeBy(2L)
        runCurrent()
        assertEquals(plays + 1, h.plays.size)
        assertEquals(image, h.current)
    }

    /** Times a staged cut to [asset] at [startAtMs], and has it show [latencyMs] after its commit. */
    private fun TestScope.timedCut(h: Harness, asset: GaplessAsset, startAtMs: Long, latencyMs: Long) {
        h.controller.prepareNext(asset)
        runCurrent()
        h.controller.play(asset, startAtMs = startAtMs)
        advanceTimeBy((startAtMs - testScheduler.currentTime).coerceAtLeast(0L) + 1)
        runCurrent()
        val item = h.plays.last()
        h.controller.onShown(item.playbackId, item.timedCutAt + latencyMs)
        runCurrent()
    }

    /** When, on the test clock, a staged timed cut to [asset] at [startAtMs] is committed. */
    private fun TestScope.committedAt(h: Harness, asset: GaplessAsset, startAtMs: Long): Long {
        h.controller.prepareNext(asset)
        runCurrent()
        val plays = h.plays.size
        h.controller.play(asset, startAtMs = startAtMs)
        while (h.plays.size == plays) {
            advanceTimeBy(1)
            runCurrent()
        }
        h.controller.onShown(h.plays.last().playbackId, null)
        runCurrent()
        return testScheduler.currentTime
    }

    @Test
    fun `a timed image is cut early by what the layer's staged image cuts took to show`() = runTest {
        val h = Harness(this, autoShow = false, clock = GaplessClock { testScheduler.currentTime })
        runCurrent()
        h.controller.start(video("a"))
        settle()

        timedCut(h, GaplessAsset.Image("i", "photo.jpg"), testScheduler.currentTime + 1_000L, latencyMs = 15L)
        val due = testScheduler.currentTime + 1_000L

        assertEquals(due - 15L, committedAt(h, GaplessAsset.Image("j", "other.jpg"), due))
    }

    @Test
    fun `a timed video is cut at its start time whatever earlier cuts took`() = runTest {
        val h = Harness(this, autoShow = false, clock = GaplessClock { testScheduler.currentTime })
        runCurrent()
        h.controller.start(video("a"))
        settle()

        timedCut(h, GaplessAsset.Image("i", "photo.jpg"), testScheduler.currentTime + 1_000L, latencyMs = 15L)
        timedCut(h, video("b"), testScheduler.currentTime + 1_000L, latencyMs = 90L)
        val due = testScheduler.currentTime + 1_000L

        assertEquals(due, committedAt(h, video("c"), due))
    }

    @Test
    fun `a cut that had to load first or never reported its start teaches no lead`() = runTest {
        val h = Harness(this, autoShow = false, clock = GaplessClock { testScheduler.currentTime })
        runCurrent()
        h.controller.start(video("a"))
        settle()

        // Not staged: loaded on play, so its latency says nothing about the next cut.
        h.controller.play(GaplessAsset.Image("i", "photo.jpg"), startAtMs = testScheduler.currentTime)
        runCurrent()
        h.ready += h.lastPrepared().playbackId
        advanceTimeBy(200)
        runCurrent()
        h.controller.onShown(h.plays.last().playbackId, System.currentTimeMillis() + 300L)
        runCurrent()
        // Staged, but its start was never reported: the show timeout passes no start time.
        h.controller.prepareNext(GaplessAsset.Image("j", "other.jpg"))
        runCurrent()
        h.controller.play(GaplessAsset.Image("j", "other.jpg"), startAtMs = testScheduler.currentTime)
        settle()

        val due = testScheduler.currentTime + 1_000L
        assertEquals(due, committedAt(h, GaplessAsset.Image("k", "third.jpg"), due), "committed on time")
    }

    // Start position and position reading

    @Test
    fun `a video with a start position is loaded there`() = runTest {
        val h = started(video("a"))

        h.controller.prepareNext(video("b").copy(startPositionMs = 42_000L))
        runCurrent()

        assertEquals(42_000L, (h.lastPrepared() as PlaybackItem.Video).startPositionMs)
    }

    @Test
    fun `a video's timeline decides its position over a start position`() = runTest {
        val h = Harness(this, clock = GaplessClock { 50_000L })
        runCurrent()
        h.controller.start(video("a"))
        settle()

        h.controller.prepareNext(timed("b", startAtMs = 40_000L).copy(startPositionMs = 1_000L))
        runCurrent()

        assertEquals(10_300L, (h.lastPrepared() as PlaybackItem.Video).startPositionMs)
    }

    @Test
    fun `a layout that changes only a kept video's start position keeps it playing`() = runTest {
        val a = video("a")
        val h = started(a)
        val prepares = h.prepares.size

        h.controller.play(listOf(a.copy(startPositionMs = 5_000L)))
        settle()

        assertEquals(prepares, h.prepares.size)
    }

    @Test
    fun `the position read is the video on screen's, with its asset`() = runTest {
        val a = video("a")
        val h = started(a)
        val id = h.controller.currentState(0).value!!.playbackId
        h.controller.positionProvider = { id to 12_345L }

        val position = h.controller.videoPosition()

        assertEquals(GaplessVideoPosition(a, id, 12_345L), position)
    }

    @Test
    fun `no position is read for a playback that isn't the one on screen, or without players`() = runTest {
        val h = started(video("a"))
        assertNull(h.controller.videoPosition())

        h.controller.positionProvider = { UUID.randomUUID() to 1_000L }
        assertNull(h.controller.videoPosition())
        assertNull(h.controller.videoPosition(layer = 3))
    }

    @Test
    fun `a video whose player never reports it shown is started from its real position`() = runTest {
        val h = Harness(this, autoShow = false)
        runCurrent()
        h.controller.positionProvider = { h.plays.lastOrNull()?.let { it.playbackId to 7_000L } }

        h.controller.start(video("a"))
        settle()

        val started = h.eventsOf<GaplessEvent.Started>().single()
        val zeroAgo = System.currentTimeMillis() - started.timestamp
        assertTrue(zeroAgo in 7_000L..8_000L, "position zero ${zeroAgo}ms ago")
    }

    @Test
    fun `a resumed video that never reports it shown is started from where it was loaded`() = runTest {
        val h = Harness(this, autoShow = false)
        runCurrent()

        h.controller.start(video("a").copy(startPositionMs = 20_000L))
        settle()

        val started = h.eventsOf<GaplessEvent.Started>().single()
        val zeroAgo = System.currentTimeMillis() - started.timestamp
        assertTrue(zeroAgo in 20_000L..21_000L, "position zero ${zeroAgo}ms ago")
    }

    // A video's own timeline

    private fun timed(id: String, startAtMs: Long, loop: Boolean = false, durationMs: Long? = null) =
        video(id).copy(timeline = GaplessTimeline(startAtMs, loop), durationMs = durationMs)

    @Test
    fun `a video with its own timeline is kept to it through a plain play`() = runTest {
        val clock = GaplessClock { 50_000L }
        val h = Harness(this, clock = clock)
        runCurrent()
        h.controller.start(video("a"))
        settle()

        h.controller.play(timed("b", startAtMs = 49_000L))
        settle()

        val item = h.plays.last() as PlaybackItem.Video
        assertEquals(49_000L, item.timeline?.startAtMs)
        assertSame(clock, item.timeline?.clock)
    }

    @Test
    fun `a video with its own timeline is kept to it in a layout`() = runTest {
        val h = Harness(this, clock = GaplessClock { 50_000L })
        runCurrent()
        h.controller.start(video("a"))
        settle()

        h.controller.play(listOf(timed("b", startAtMs = 49_000L)))
        settle()

        assertEquals(49_000L, (h.plays.last() as PlaybackItem.Video).timeline?.startAtMs)
    }

    @Test
    fun `a start time given to play doesn't replace a video's own timeline`() = runTest {
        val h = Harness(this, clock = GaplessClock { 50_000L })
        runCurrent()
        h.controller.start(video("a"))
        settle()

        h.controller.play(timed("b", startAtMs = 49_000L), startAtMs = 10_000L)
        settle()

        assertEquals(49_000L, (h.plays.last() as PlaybackItem.Video).timeline?.startAtMs)
    }

    @Test
    fun `a video joining its timeline late is prepared mid-clip`() = runTest {
        val h = Harness(this, clock = GaplessClock { 50_000L })
        runCurrent()
        h.controller.start(video("a"))
        settle()

        h.controller.prepareNext(timed("b", startAtMs = 40_000L))
        runCurrent()

        assertEquals(10_300L, (h.lastPrepared() as PlaybackItem.Video).startPositionMs)
    }

    @Test
    fun `a looping video joining late is prepared at its place in the loop`() = runTest {
        val h = Harness(this, clock = GaplessClock { 50_000L })
        runCurrent()
        h.controller.start(video("a"))
        settle()

        h.controller.prepareNext(timed("b", startAtMs = 20_000L, loop = true, durationMs = 8_000L))
        runCurrent()

        // 30.3 s after its start, in an 8 s loop.
        assertEquals(6_300L, (h.lastPrepared() as PlaybackItem.Video).startPositionMs)
    }

    @Test
    fun `a video whose timeline starts ahead is prepared at its beginning`() = runTest {
        val h = Harness(this, clock = GaplessClock { 50_000L })
        runCurrent()
        h.controller.start(video("a"))
        settle()

        h.controller.prepareNext(timed("b", startAtMs = 60_000L))
        runCurrent()

        assertNull((h.lastPrepared() as PlaybackItem.Video).startPositionMs)
    }

    @Test
    fun `a layout that states a kept video's timeline again keeps it and takes the new timeline`() = runTest {
        val h = Harness(this, clock = GaplessClock { 50_000L })
        runCurrent()
        h.controller.start(timed("a", startAtMs = 49_000L))
        settle()
        val prepares = h.prepares.size
        val shown = h.plays.last() as PlaybackItem.Video

        h.controller.play(listOf(timed("a", startAtMs = 45_000L, loop = true)))
        settle()

        assertEquals(prepares, h.prepares.size, "not loaded again")
        assertSame(shown, h.plays.last())
        assertEquals(45_000L, shown.timeline?.startAtMs)
        assertTrue(shown.timeline?.loop == true)
    }

    @Test
    fun `a play called while another waits for its start time replaces it`() = runTest {
        val h = Harness(this, clock = GaplessClock { testScheduler.currentTime })
        runCurrent()
        h.controller.start(video("a"))
        settle()
        h.controller.prepareNext(video("b"))
        runCurrent()

        h.controller.play(video("b"), startAtMs = testScheduler.currentTime + 1_000L)
        runCurrent()
        h.controller.stop()
        advanceTimeBy(5_000L)
        runCurrent()

        assertTrue(h.plays.none { (it as? PlaybackItem.Video)?.timeline != null }, "never cut to")
    }

    @Test
    fun `an unstaged video played with a start time keeps it through the wait for readiness`() = runTest {
        val h = started(video("a"))

        h.controller.play(video("b"), startAtMs = 7_000L)
        settle()

        assertEquals(7_000L, (h.plays.last() as PlaybackItem.Video).timeline?.startAtMs)
    }

    @Test
    fun `a video played without a start time has no timeline`() = runTest {
        val h = started(video("a"))
        h.controller.prepareNext(video("b"))
        runCurrent()
        h.controller.play(video("b"))
        runCurrent()

        assertNull((h.plays.last() as PlaybackItem.Video).timeline)
        assertNull((h.plays.first() as PlaybackItem.Video).timeline)
    }

    // Asset mapping

    @Test
    fun `web assets keep their refresh interval`() = runTest {
        val h = Harness(this)
        runCurrent()
        h.controller.start(GaplessAsset.Web("w", "https://example.com", refreshIntervalMs = 30_000))
        runCurrent()

        val item = h.lastPrepared() as PlaybackItem.Web
        assertEquals(30_000L, item.refreshIntervalMs)
    }

    @Test
    fun `video size hint comes from declared size and is absent without one`() = runTest {
        val h = Harness(this)
        runCurrent()

        h.controller.prepareNext(video("portrait", width = 1080, height = 1920))
        h.controller.prepareNext(video("unknown"))
        runCurrent()

        val (portrait, unknown) = h.prepares.map { it as PlaybackItem.Video }
        assertEquals(ContentSize(1080f, 1920f), portrait.sizeHint)
        assertEquals("video/mp4", portrait.mimeType)
        assertNull(unknown.sizeHint)
    }

    @Test
    fun `each asset's fit and background reach what it plays as`() = runTest {
        val h = Harness(this)
        runCurrent()
        val white = 0xFFFFFFFF.toInt()

        h.controller.prepareNext(video("v").copy(fit = GaplessFit.Cover, backgroundColor = white))
        h.controller.prepareNext(GaplessAsset.Image("i", "photo.jpg", fit = GaplessFit.Original))
        h.controller.prepareNext(video("plain"))
        runCurrent()

        val (v, i, plain) = h.prepares
        assertEquals(Framing(GaplessFit.Cover, white), (v as PlaybackItem.Video).framing)
        assertEquals(Framing(GaplessFit.Original), (i as PlaybackItem.Image).framing)
        assertEquals(Framing(), (plain as PlaybackItem.Video).framing)
    }

    @Test
    fun `a web page's size becomes its viewport, with its framing`() = runTest {
        val h = Harness(this)
        runCurrent()

        h.controller.prepareNext(
            GaplessAsset.Web("board", "https://example.com", viewportWidth = 1920, viewportHeight = 1080, fit = GaplessFit.Cover),
        )
        h.controller.prepareNext(GaplessAsset.Web("site", "https://example.org"))
        runCurrent()

        val (board, site) = h.prepares.map { it as PlaybackItem.Web }
        assertEquals(ContentSize(1920f, 1080f), board.viewport)
        assertEquals(Framing(GaplessFit.Cover), board.framing)
        assertNull(site.viewport)
    }

    @Test
    fun `each asset's request headers reach what it plays as`() = runTest {
        val h = Harness(this)
        runCurrent()
        val headers = mapOf("Authorization" to "Bearer abc")

        h.controller.prepareNext(video("v").copy(requestHeaders = headers))
        h.controller.prepareNext(GaplessAsset.Image("i", "https://example.com/a.jpg", requestHeaders = headers))
        h.controller.prepareNext(GaplessAsset.Web("w", "https://example.com", requestHeaders = headers))
        runCurrent()

        val (v, i, w) = h.prepares
        assertEquals(headers, (v as PlaybackItem.Video).requestHeaders)
        assertEquals(headers, (i as PlaybackItem.Image).requestHeaders)
        assertEquals(headers, (w as PlaybackItem.Web).requestHeaders)
    }

    @Test
    fun `a web page's muted flag reaches what it plays as, and is off unless asked for`() = runTest {
        val h = Harness(this)
        runCurrent()

        h.controller.prepareNext(GaplessAsset.Web("quiet", "https://example.com", muted = true))
        h.controller.prepareNext(GaplessAsset.Web("loud", "https://example.org"))
        runCurrent()

        val (quiet, loud) = h.prepares
        assertTrue((quiet as PlaybackItem.Web).muted)
        assertFalse((loud as PlaybackItem.Web).muted)
    }

    @Test
    fun `an animated image's loop count reaches what it plays as`() = runTest {
        val h = Harness(this)
        runCurrent()

        h.controller.prepareNext(GaplessAsset.Image("g", "a.gif", animationLoops = 3))
        h.controller.prepareNext(GaplessAsset.Image("s", "b.svg"))
        runCurrent()

        val (gif, svg) = h.prepares.map { it as PlaybackItem.Image }
        assertEquals(3, gif.animationLoops)
        assertNull(svg.animationLoops)
    }

    // Validation

    @Test
    fun `invalid assets are rejected`() = runTest {
        val controller = Harness(this).controller

        assertThrows<IllegalArgumentException> { controller.play(GaplessAsset.Video(" ", "file:///a.mp4")) }
        assertThrows<IllegalArgumentException> { controller.play(GaplessAsset.Image("a", "")) }
        assertThrows<IllegalArgumentException> { controller.play(GaplessAsset.Video("a", "file:///a.mp3", mimeType = "audio/mpeg")) }
        assertThrows<IllegalArgumentException> { controller.play(video("a").copy(volume = 1.5f)) }
        assertThrows<IllegalArgumentException> { controller.play(video("a").copy(durationMs = 0)) }
        assertThrows<IllegalArgumentException> {
            controller.play(GaplessAsset.Web("w", "https://example.com", refreshIntervalMs = -1))
        }
        assertThrows<IllegalArgumentException> {
            controller.play(GaplessAsset.Image("g", "a.gif", animationLoops = 0))
        }
        assertThrows<IllegalArgumentException> {
            controller.play(video("a").copy(requestHeaders = mapOf("Bad Name" to "x")))
        }
        assertThrows<IllegalArgumentException> {
            controller.play(video("a").copy(requestHeaders = mapOf("X-Token" to "a\r\nX-Evil: 1")))
        }
        assertThrows<IllegalArgumentException> {
            controller.play(GaplessAsset.Web("w", "https://example.com", javaScriptOrigins = emptySet()))
        }
    }

    @Test
    fun `a video without a mime type plays with none, for ExoPlayer to work out`() = runTest {
        val h = Harness(this)
        runCurrent()

        h.controller.prepareNext(GaplessAsset.Video("v", "https://example.com/live.m3u8"))
        runCurrent()

        assertNull((h.lastPrepared() as PlaybackItem.Video).mimeType)
    }

    // Layers

    /** The commands sent to [layer]'s slots, collected from when this is called. */
    private fun TestScope.commandsOf(h: Harness, layer: Int): MutableList<PlayerCommand> {
        val child = h.controller.layers.value.getValue(layer)
        val out = mutableListOf<PlayerCommand>()
        child.isReadyProvider = { true }
        backgroundScope.launch {
            child.commands.collect {
                out += it
                if (it is PlayerCommand.Play) child.onShown(it.item.playbackId, null)
            }
        }
        return out
    }

    private fun ticker(id: String) =
        GaplessAsset.Image(id = id, uri = "file:///$id.png", layer = 1, placement = GaplessPlacement(y = 0.8f, height = 0.2f))

    @Test
    fun `an asset in another layer plays beside the one on screen`() = runTest {
        val h = started(video("a"))
        val playsBefore = h.plays.size

        h.controller.start(ticker("t"))
        val layer1 = commandsOf(h, 1)
        settle()

        // Layer 0 was sent nothing and still shows its clip.
        assertEquals(playsBefore, h.plays.size)
        assertEquals("a", h.current?.id)
        assertEquals("t", h.controller.currentState(1).value?.asset?.id)
        val played = layer1.filterIsInstance<PlayerCommand.Play>().single().item as PlaybackItem.Image
        assertEquals(GaplessPlacement(y = 0.8f, height = 0.2f), played.framing.placement)
        // Its events come through the one controller.
        assertEquals(listOf("a", "t"), h.eventsOf<GaplessEvent.Started>().map { it.asset.id })
    }

    @Test
    fun `each layer has its own next asset`() = runTest {
        val h = started(video("a"))
        h.controller.start(ticker("t1"))
        val layer1 = commandsOf(h, 1)
        settle()

        h.controller.prepareNext(video("b"))
        h.controller.prepareNext(ticker("t2"))
        settle()
        h.controller.play(ticker("t2"))
        settle()

        // The ticker's cut left layer 0's staged clip alone.
        assertEquals("a", h.current?.id)
        assertEquals("t2", h.controller.currentState(1).value?.asset?.id)
        assertEquals(1, layer1.filterIsInstance<PlayerCommand.Prepare>().count { it.item.assetId == "t2" })
        assertEquals("b", h.lastPrepared().assetId)
    }

    @Test
    fun `stopping one layer leaves the others playing`() = runTest {
        val h = started(video("a"))
        h.controller.start(ticker("t"))
        val layer1 = commandsOf(h, 1)
        settle()

        h.controller.stop(1)
        settle()

        assertEquals(PlayerCommand.Stop, layer1.last())
        assertNull(h.controller.currentState(1).value)
        assertEquals("a", h.current?.id)
        assertFalse(h.commands.contains(PlayerCommand.Stop))
    }

    @Test
    fun `stop stops every layer`() = runTest {
        val h = started(video("a"))
        h.controller.start(ticker("t"))
        val layer1 = commandsOf(h, 1)
        settle()

        h.controller.stop()
        settle()

        assertEquals(PlayerCommand.Stop, h.commands.last())
        assertEquals(PlayerCommand.Stop, layer1.last())
        assertNull(h.current)
        assertNull(h.controller.currentState(1).value)
    }

    // Layouts

    private val leftHalf = GaplessPlacement(width = 0.5f)

    @Test
    fun `a layout cuts every layer together once all of it is ready`() = runTest {
        val h = started(video("a"))
        h.controller.start(ticker("t"))
        val layer1 = commandsOf(h, 1)
        settle()
        val b = video("b")
        val t2 = ticker("t2")

        h.controller.play(listOf(b, t2))
        advanceTimeBy(1_000)
        runCurrent()

        // The ticker could be shown, but the clip in layer 0 isn't ready, so neither has cut.
        assertEquals("b", h.lastPrepared().assetId)
        assertEquals("a", h.current?.id)
        assertEquals("t", h.controller.currentState(1).value?.asset?.id)

        h.ready += h.lastPrepared().playbackId
        advanceTimeBy(100)
        runCurrent()

        assertEquals("b", h.current?.id)
        assertEquals("t2", h.controller.currentState(1).value?.asset?.id)
        assertEquals("t2", layer1.filterIsInstance<PlayerCommand.Play>().last().item.assetId)
    }

    /** A layout of [a] in layer 0 with a ticker in layer 1, on a test-time clock, staged and ready. */
    private fun TestScope.timedLayoutHarness(): Pair<Harness, MutableList<PlayerCommand>> {
        val h = Harness(this, clock = GaplessClock { testScheduler.currentTime })
        runCurrent()
        h.controller.start(video("a"))
        settle()
        h.controller.start(ticker("t"))
        val layer1 = commandsOf(h, 1)
        settle()
        return h to layer1
    }

    @Test
    fun `a timed layout cuts nothing before its start time, then every layer`() = runTest {
        val (h, layer1) = timedLayoutHarness()
        val due = testScheduler.currentTime + 30_000L

        h.controller.play(listOf(video("b"), ticker("t2")), startAtMs = due)
        runCurrent()
        h.ready += h.lastPrepared().playbackId
        advanceTimeBy(29_990L)
        runCurrent()
        assertEquals("a", h.current?.id, "past readyTimeoutMs but before its start")
        assertEquals("t", h.controller.currentState(1).value?.asset?.id)

        advanceTimeBy(20L)
        runCurrent()
        assertEquals("b", h.current?.id)
        assertEquals("t2", h.controller.currentState(1).value?.asset?.id)
        assertEquals("t2", layer1.filterIsInstance<PlayerCommand.Play>().last().item.assetId)
    }

    @Test
    fun `a video cut by a timed layout is kept on that timeline`() = runTest {
        val (h, _) = timedLayoutHarness()
        val due = testScheduler.currentTime + 2_000L

        h.controller.play(listOf(video("b"), ticker("t2")), startAtMs = due)
        runCurrent()
        h.ready += h.lastPrepared().playbackId
        advanceTimeBy(2_100L)
        runCurrent()

        assertEquals(due, (h.plays.last() as PlaybackItem.Video).timeline?.startAtMs)
    }

    @Test
    fun `a timed layout leaves a layer alone that was played on in the meantime`() = runTest {
        val (h, _) = timedLayoutHarness()
        val due = testScheduler.currentTime + 5_000L

        h.controller.play(listOf(video("b"), ticker("t2")), startAtMs = due)
        runCurrent()
        h.ready += h.lastPrepared().playbackId
        advanceTimeBy(1_000L)
        h.controller.play(ticker("t3"))
        advanceTimeBy(5_000L)
        runCurrent()

        assertEquals("b", h.current?.id)
        assertEquals("t3", h.controller.currentState(1).value?.asset?.id)
    }

    @Test
    fun `a timed layout clears the layers it leaves out at its start time`() = runTest {
        val (h, _) = timedLayoutHarness()
        val due = testScheduler.currentTime + 3_000L

        h.controller.play(listOf(video("b")), startAtMs = due)
        runCurrent()
        h.ready += h.lastPrepared().playbackId
        advanceTimeBy(2_900L)
        runCurrent()
        assertEquals("t", h.controller.currentState(1).value?.asset?.id)

        advanceTimeBy(200L)
        runCurrent()
        assertNull(h.controller.currentState(1).value)
    }

    @Test
    fun `a layout cuts after the timeout with what it has`() = runTest {
        val h = started(video("a"))

        h.controller.play(listOf(video("b")))
        settle()

        assertEquals("b", h.current?.id)
    }

    @Test
    fun `a layer left out of a layout is cleared at the cut`() = runTest {
        val h = started(video("a"))
        h.controller.start(ticker("t"))
        val layer1 = commandsOf(h, 1)
        settle()

        h.controller.play(listOf(video("b")))
        settle()

        assertEquals("b", h.current?.id)
        assertEquals(PlayerCommand.Stop, layer1.last())
        assertNull(h.controller.currentState(1).value)
    }

    @Test
    fun `an asset that is unchanged in a layout keeps playing`() = runTest {
        val a = video("a")
        val h = started(a)
        val playsBefore = h.plays.size

        h.controller.play(listOf(a))
        settle()

        assertEquals(playsBefore, h.plays.size)
        assertEquals(1, h.eventsOf<GaplessEvent.Started>().size)
        assertTrue(h.eventsOf<GaplessEvent.Ended>().isEmpty())
    }

    // App content and TV inputs

    @Test
    fun `app content plays as its composable, with its place and background`() = runTest {
        val content: @androidx.compose.runtime.Composable () -> Unit = {}
        val place = GaplessPlacement(x = 0.7f, width = 0.3f)
        val h = started(GaplessAsset.Content("clock", content, backgroundColor = 0xFF263238.toInt(), placement = place))

        val item = h.plays.last() as PlaybackItem.Content
        assertTrue(item.content === content)
        assertEquals(place, item.framing.placement)
        assertEquals(0xFF263238.toInt(), item.framing.backgroundColor)
        assertEquals("clock", h.current?.id)
    }

    @Test
    fun `the same app content in a layout keeps playing`() = runTest {
        val clock = GaplessAsset.Content("clock", content = {})
        val h = started(clock)
        val playsBefore = h.plays.size

        h.controller.play(listOf(clock))
        settle()

        assertEquals(playsBefore, h.plays.size)
        assertEquals(1, h.eventsOf<GaplessEvent.Started>().size)
    }

    @Test
    fun `app content built afresh under the same id keeps playing`() = runTest {
        val h = started(GaplessAsset.Content("clock", content = {}))
        val playsBefore = h.plays.size

        h.controller.play(listOf(GaplessAsset.Content("clock", content = {})))
        settle()

        assertEquals(playsBefore, h.plays.size)
        assertEquals(1, h.eventsOf<GaplessEvent.Started>().size)
    }

    @Test
    fun `app content with a new revision is cut to`() = runTest {
        val h = started(GaplessAsset.Content("clock", content = {}))
        val playsBefore = h.plays.size

        h.controller.play(listOf(GaplessAsset.Content("clock", content = {}, revision = 1)))
        settle()

        assertEquals(playsBefore + 1, h.plays.size)
        assertEquals(1, h.current?.revision)
    }

    @Test
    fun `an asset with a new revision in a layout is loaded again and cut to`() = runTest {
        val a = video("a")
        val h = started(a)
        val playsBefore = h.plays.size

        h.controller.play(listOf(a.copy(revision = 1)))
        settle()

        assertEquals(playsBefore + 1, h.plays.size)
        assertEquals(1, h.current?.revision)
        assertEquals(2, h.eventsOf<GaplessEvent.Started>().size)
    }

    @Test
    fun `an asset with new request headers in a layout is loaded again, so it has them`() = runTest {
        val a = video("a")
        val h = started(a)
        val playsBefore = h.plays.size

        h.controller.play(listOf(a.copy(requestHeaders = mapOf("Authorization" to "Bearer new"))))
        settle()

        assertEquals(playsBefore + 1, h.plays.size)
    }

    @Test
    fun `playing an asset under a staged id but with a new uri loads the new one`() = runTest {
        val h = started(video("a"))
        h.controller.prepareNext(video("b"))
        runCurrent()
        val staged = h.prepares.last()

        h.controller.play(video("b").copy(uri = "file:///other.mp4"))
        settle()

        val played = h.plays.last() as PlaybackItem.Video
        assertTrue(played.playbackId != staged.playbackId, "the staged copy of the old file isn't cut to")
        assertEquals("file:///other.mp4", h.current?.uri)
    }

    @Test
    fun `playing the staged asset cuts to what was staged`() = runTest {
        val h = started(video("a"))
        h.controller.prepareNext(video("b"))
        runCurrent()
        val staged = h.prepares.last()

        h.controller.play(video("b"))
        runCurrent()

        assertEquals(staged.playbackId, h.plays.last().playbackId)
    }

    @Test
    fun `a TV input plays as its input id, with its volume and framing`() = runTest {
        val place = GaplessPlacement(width = 0.75f)
        val h = started(GaplessAsset.Input("tv", inputId = "hdmi2", volume = 0.5f, fit = GaplessFit.Cover, placement = place))

        val item = h.plays.last() as PlaybackItem.Input
        assertEquals("hdmi2", item.inputId)
        assertEquals(0.5f, item.volume)
        assertEquals(GaplessFit.Cover, item.framing.fit)
        assertEquals(place, item.framing.placement)
    }

    @Test
    fun `the same TV input in a layout keeps playing`() = runTest {
        val tv = GaplessAsset.Input("tv", inputId = "hdmi2")
        val h = started(tv)
        val playsBefore = h.plays.size

        h.controller.play(listOf(tv))
        settle()

        assertEquals(playsBefore, h.plays.size)
    }

    @Test
    fun `a TV input with a volume out of range is rejected`() = runTest {
        val controller = Harness(this).controller
        assertThrows<IllegalArgumentException> { controller.play(GaplessAsset.Input("tv", inputId = "hdmi2", volume = 1.5f)) }
        assertThrows<IllegalArgumentException> { controller.play(GaplessAsset.Input("tv", inputId = "")) }
    }

    @Test
    fun `staging a layout leaves alone an asset already on screen unchanged`() = runTest {
        val a = video("a")
        val h = started(a)
        val preparesBefore = h.prepares.size
        val preloadingBefore = h.eventsOf<GaplessEvent.Preloading>().size

        h.controller.prepareNext(listOf(a, GaplessAsset.Image("corner", "file:///corner.png", layer = 1)))
        runCurrent()

        assertEquals(preparesBefore, h.prepares.size, "the clip on screen isn't staged again")
        val preloading = h.eventsOf<GaplessEvent.Preloading>().drop(preloadingBefore).map { it.asset.id }
        assertEquals(listOf("corner"), preloading)

        h.controller.play(listOf(a, GaplessAsset.Image("corner", "file:///corner.png", layer = 1)))
        settle()
        assertEquals(1, h.eventsOf<GaplessEvent.Started>().count { it.asset.id == "a" }, "the clip kept playing")
    }

    // Cut ids

    @Test
    fun `play returns the cut id its Started and the Ended it causes carry`() = runTest {
        val h = started(video("a"))

        val cut = h.controller.play(video("b"))
        settle()

        assertEquals(cut, h.eventsOf<GaplessEvent.Started>().last().cutId)
        val ended = h.eventsOf<GaplessEvent.Ended>().single()
        assertEquals("a", ended.asset.id)
        assertEquals(cut, ended.cutId)
    }

    @Test
    fun `start returns the cut id of the first Started`() = runTest {
        val h = Harness(this)
        runCurrent()

        val cut = h.controller.start(video("a"))
        settle()

        assertEquals(cut, h.eventsOf<GaplessEvent.Started>().single().cutId)
    }

    @Test
    fun `a staged asset played takes the cut id of the play`() = runTest {
        val h = started(video("a"))
        h.controller.prepareNext(video("b"))
        runCurrent()

        val cut = h.controller.play(video("b"))
        runCurrent()

        assertEquals(cut, h.plays.last().cutId)
        assertEquals(cut, h.eventsOf<GaplessEvent.Started>().last().cutId)
    }

    @Test
    fun `every layer cut by one play of a list has its cut id`() = runTest {
        val h = started(video("a"))
        h.controller.start(ticker("t"))
        commandsOf(h, 1)
        settle()
        val startedBefore = h.eventsOf<GaplessEvent.Started>().size

        val cut = h.controller.play(listOf(video("b"), ticker("t2")))
        runCurrent()
        h.ready += h.prepares.last().playbackId
        settle()

        val started = h.eventsOf<GaplessEvent.Started>().drop(startedBefore)
        assertEquals(setOf("b", "t2"), started.map { it.asset.id }.toSet())
        assertTrue(started.all { it.cutId == cut }, "both layers carry the cut id: $started")
        assertTrue(h.eventsOf<GaplessEvent.Ended>().all { it.cutId == cut })
    }

    @Test
    fun `a play waiting on an asset that fails to load reports the failure with its cut id`() = runTest {
        val h = started(video("a"))

        val cut = h.controller.play(video("b"))
        runCurrent()
        h.controller.onPreloadError("b", "404")
        runCurrent()

        assertEquals(cut, h.eventsOf<GaplessEvent.PreloadError>().single().cutId)
    }

    @Test
    fun `a staged asset that fails to load reports the failure with no cut id`() = runTest {
        val h = started(video("a"))

        h.controller.prepareNext(video("b"))
        runCurrent()
        h.controller.onPreloadError("b", "404")
        runCurrent()

        assertNull(h.eventsOf<GaplessEvent.PreloadError>().single().cutId)
    }

    // Ready

    @Test
    fun `a staged asset reports Ready once it can be shown`() = runTest {
        val h = started(video("a"))

        h.controller.prepareNext(video("b"))
        runCurrent()
        assertTrue(h.eventsOf<GaplessEvent.Ready>().isEmpty(), "not ready while it loads")

        advanceTimeBy(500)
        h.ready += h.prepares.last().playbackId
        advanceTimeBy(50)
        runCurrent()

        val ready = h.eventsOf<GaplessEvent.Ready>().single()
        assertEquals("b", ready.asset.id)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, h.eventsOf<GaplessEvent.Ready>().size, "reported once")
    }

    @Test
    fun `an asset cut to before it is ready reports no Ready`() = runTest {
        val h = started(video("a"))
        h.controller.prepareNext(video("b"))
        runCurrent()

        h.controller.play(video("b"))
        runCurrent()
        h.ready += h.prepares.last().playbackId
        settle()

        assertTrue(h.eventsOf<GaplessEvent.Ready>().isEmpty())
    }

    @Test
    fun `an asset replaced by another staging reports no Ready, the new one does`() = runTest {
        val h = started(video("a"))
        h.controller.prepareNext(video("b"))
        runCurrent()
        val first = h.prepares.last().playbackId

        h.controller.prepareNext(video("c"))
        runCurrent()
        h.ready += first
        h.ready += h.prepares.last().playbackId
        advanceTimeBy(50)
        runCurrent()

        assertEquals(listOf("c"), h.eventsOf<GaplessEvent.Ready>().map { it.asset.id })
    }

    @Test
    fun `a staged asset that fails to load reports no Ready`() = runTest {
        val h = started(video("a"))
        h.controller.prepareNext(video("b"))
        runCurrent()

        h.controller.onPreloadError("b", "404")
        runCurrent()
        h.ready += h.prepares.last().playbackId
        advanceTimeBy(50)
        runCurrent()

        assertTrue(h.eventsOf<GaplessEvent.Ready>().isEmpty())
    }

    @Test
    fun `an asset a layout keeps on screen is ready at once`() = runTest {
        val a = video("a")
        val h = started(a)

        h.controller.prepareNext(listOf(a, ticker("t")))
        runCurrent()

        assertEquals(listOf("a"), h.eventsOf<GaplessEvent.Ready>().map { it.asset.id })
    }

    @Test
    fun `staging the asset on screen on its own stages it again, to loop it`() = runTest {
        val a = video("a")
        val h = started(a)
        val preparesBefore = h.prepares.size

        h.controller.prepareNext(a)
        runCurrent()

        assertEquals(preparesBefore + 1, h.prepares.size)
    }

    @Test
    fun `an asset given a new place in a layout is loaded again and cut to`() = runTest {
        val a = video("a")
        val h = started(a)
        val playsBefore = h.plays.size
        val playbackId = h.controller.currentState.value?.playbackId

        h.controller.play(listOf(a.copy(placement = leftHalf)))
        settle()

        assertEquals(playsBefore + 1, h.plays.size)
        assertEquals(leftHalf, h.current?.placement)
        assertTrue(h.controller.currentState.value?.playbackId != playbackId)
        assertEquals(2, h.eventsOf<GaplessEvent.Started>().size)
    }

    @Test
    fun `an asset changed in more than its place is cut to`() = runTest {
        val a = video("a")
        val h = started(a)
        val playsBefore = h.plays.size

        h.controller.play(listOf(a.copy(volume = 1f)))
        settle()

        assertEquals(playsBefore + 1, h.plays.size)
    }

    @Test
    fun `a layout asset that fails to load leaves its layer empty`() = runTest {
        val h = started(video("a"))

        h.controller.play(listOf(video("b")))
        runCurrent()
        h.controller.onPreloadError("b", "no such file")
        advanceTimeBy(100)
        runCurrent()

        assertEquals("b", h.eventsOf<GaplessEvent.PreloadError>().single().asset.id)
        assertEquals(PlayerCommand.Stop, h.commands.last())
        assertNull(h.current)
    }

    @Test
    fun `a layout needs each asset in its own layer`() = runTest {
        val h = started(video("a"))
        assertThrows<IllegalArgumentException> { h.controller.play(listOf(video("b"), video("c"))) }
        assertThrows<IllegalArgumentException> { h.controller.prepareNext(listOf(ticker("t"), ticker("u"))) }
    }

    @Test
    fun `a prepared layout cuts at once`() = runTest {
        val h = started(video("a"))
        val next = listOf(video("b"), ticker("t"))

        h.controller.prepareNext(next)
        runCurrent()
        val layer1 = commandsOf(h, 1)
        h.ready += h.lastPrepared().playbackId
        settle()
        h.controller.play(next)
        advanceTimeBy(100)
        runCurrent()

        assertEquals("b", h.current?.id)
        assertEquals("t", h.controller.currentState(1).value?.asset?.id)
        assertEquals(1, layer1.filterIsInstance<PlayerCommand.Prepare>().size)
    }

    @Test
    fun `a prepareNext during a layout's wait is staged after its cut`() = runTest {
        val h = started(video("a"))

        h.controller.play(listOf(video("b")))
        runCurrent()
        h.controller.prepareNext(video("c"))
        runCurrent()

        // Not yet: it would load over the clip the layout is waiting for.
        assertEquals("b", h.lastPrepared().assetId)

        h.ready += h.lastPrepared().playbackId
        advanceTimeBy(100)
        runCurrent()

        assertEquals("b", h.current?.id)
        assertEquals("c", h.lastPrepared().assetId)
    }
}
