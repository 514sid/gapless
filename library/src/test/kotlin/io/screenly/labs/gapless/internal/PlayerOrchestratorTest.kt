package io.screenly.labs.gapless.internal

import androidx.test.core.app.ApplicationProvider
import io.screenly.labs.gapless.GaplessAsset
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayerOrchestratorTest {

    private val scope = TestScope(StandardTestDispatcher())
    private val commands = MutableSharedFlow<PlayerCommand>(extraBufferCapacity = 16)
    private val preloadErrors = mutableListOf<Pair<String, String>>()
    private val errors = mutableListOf<String>()
    private var orchestrator: PlayerOrchestrator? = null

    private val limits = mutableListOf<Triple<java.util.UUID, Int, Boolean>>()

    private fun start(
        allow: Set<GaplessAsset.Kind>,
        eagerVideo: Boolean = false,
        budget: io.screenly.labs.gapless.internal.video.DecoderBudget? = null,
    ): PlayerOrchestrator =
        PlayerOrchestrator(
            context = ApplicationProvider.getApplicationContext(),
            scope = scope.backgroundScope,
            commands = commands,
            decoderBudget = budget,
            allow = allow,
            eagerVideo = eagerVideo,
        ).also { o ->
            o.onPreloadError = { assetId, message -> preloadErrors += assetId to message }
            o.onError = { errors += it }
            o.onDecoderLimit = { id, limit, rejected -> limits += Triple(id, limit, rejected) }
            orchestrator = o
            scope.runCurrent()
        }

    @After
    fun tearDown() {
        orchestrator?.release()
    }

    private fun send(command: PlayerCommand) {
        commands.tryEmit(command)
        scope.runCurrent()
    }

    private fun video(id: String) = PlaybackItem.Video("file:///$id.mp4").also { it.assetId = id }

    @Test
    fun `a layer that doesn't allow video refuses to stage one`() {
        val o = start(allow = setOf(GaplessAsset.Kind.Image, GaplessAsset.Kind.Web))

        send(PlayerCommand.Prepare(video("clip")))

        assertEquals(listOf("clip" to "Video assets are not allowed in this layer"), preloadErrors)
        assertNull(o.video) // no ExoPlayers were built for it
        assertEquals(ActiveContent.NONE, o.activeContent)
    }

    @Test
    fun `a layer that doesn't allow video refuses to play one`() {
        val o = start(allow = setOf(GaplessAsset.Kind.Image, GaplessAsset.Kind.Web))

        send(PlayerCommand.Play(video("clip")))

        assertEquals(listOf("Video assets are not allowed in this layer"), errors)
        assertNull(o.video)
        assertEquals(ActiveContent.NONE, o.activeContent)
    }

    @Test
    fun `a video beyond a strict decoder limit is not played`() {
        val budget = io.screenly.labs.gapless.internal.video.DecoderBudget(1, strict = true)
        budget.acquire(playing = true) {} // another layer's clip is on screen
        val o = start(allow = GaplessAsset.Kind.entries.toSet(), budget = budget)
        val clip = video("clip")

        send(PlayerCommand.Prepare(clip))
        send(PlayerCommand.Play(clip))

        assertEquals(listOf(Triple(clip.playbackId, 1, true)), limits)
        assertEquals(listOf("No video decoder is free: all 1 allowed by maxVideoDecoders are in use"), errors)
        assertEquals("the layer keeps what it was showing", ActiveContent.NONE, o.activeContent)
        assertEquals(1, budget.inUse)
    }

    @Test
    fun `a video beyond a decoder limit that isn't strict is played and reported`() {
        val budget = io.screenly.labs.gapless.internal.video.DecoderBudget(1)
        budget.acquire(playing = true) {}
        val o = start(allow = GaplessAsset.Kind.entries.toSet(), budget = budget)
        val clip = video("clip")

        send(PlayerCommand.Prepare(clip))
        send(PlayerCommand.Play(clip))

        assertEquals(listOf(Triple(clip.playbackId, 1, false)), limits)
        assertEquals(emptyList<String>(), errors)
        assertEquals(ActiveContent.VIDEO, o.activeContent)
        assertEquals(2, budget.inUse)
    }

    @Test
    fun `a layer that doesn't allow pages refuses one`() {
        start(allow = setOf(GaplessAsset.Kind.Image))

        send(PlayerCommand.Prepare(PlaybackItem.Web("https://example.com").also { it.assetId = "page" }))

        assertEquals(listOf("page" to "Web assets are not allowed in this layer"), preloadErrors)
    }

    private fun content(id: String) = PlaybackItem.Content(content = {}).also { it.assetId = id }

    private fun input(id: String) = PlaybackItem.Input(inputId = "hdmi2").also { it.assetId = id }

    @Test
    fun `a layer that doesn't allow app content refuses it`() {
        start(allow = setOf(GaplessAsset.Kind.Video))

        send(PlayerCommand.Prepare(content("clock")))

        assertEquals(listOf("clock" to "Content assets are not allowed in this layer"), preloadErrors)
    }

    @Test
    fun `a layer that doesn't allow TV inputs refuses one`() {
        val o = start(allow = setOf(GaplessAsset.Kind.Video))

        send(PlayerCommand.Play(input("tv")))

        assertEquals(listOf("Input assets are not allowed in this layer"), errors)
        assertEquals(ActiveContent.NONE, o.activeContent)
    }

    @Test
    fun `a rotated player refuses a TV input`() {
        val o = start(allow = GaplessAsset.Kind.entries.toSet())
        o.updateRotation(90)

        send(PlayerCommand.Play(input("tv")))

        assertEquals(listOf("A TV input can't be shown in a rotated player"), errors)
        assertNull(o.input.renderState)
    }

    @Test
    fun `staged app content is ready once laid out, and its cut shows it`() {
        val o = start(allow = GaplessAsset.Kind.entries.toSet())
        val clock = content("clock")

        send(PlayerCommand.Prepare(clock))
        assertFalse(o.isReady(clock.playbackId))
        o.content.onLaidOut(clock.playbackId)
        assertTrue(o.isReady(clock.playbackId))

        send(PlayerCommand.Play(clock))
        assertEquals(ActiveContent.CONTENT, o.activeContent)
        assertEquals(clock.playbackId, o.content.renderState.showing)
    }

    @Test
    fun `stop clears app content`() {
        val o = start(allow = GaplessAsset.Kind.entries.toSet())
        send(PlayerCommand.Play(content("clock")))

        send(PlayerCommand.Stop)

        assertTrue(o.content.renderState.slots.all { it == null })
    }

    @Test
    fun `the video engine is built for the first video unless asked for up front`() {
        val lazy = start(allow = GaplessAsset.Kind.entries.toSet())
        assertNull(lazy.video)
        send(PlayerCommand.Prepare(video("clip")))
        assertNotNull(lazy.video)
        lazy.release()

        assertNotNull(start(allow = GaplessAsset.Kind.entries.toSet(), eagerVideo = true).video)
    }
}
