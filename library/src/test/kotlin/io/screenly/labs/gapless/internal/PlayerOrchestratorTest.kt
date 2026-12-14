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

    private val limits = mutableListOf<Pair<java.util.UUID, Int>>()

    private fun start(
        budget: io.screenly.labs.gapless.internal.video.DecoderBudget =
            io.screenly.labs.gapless.internal.video.DecoderBudget(io.screenly.labs.gapless.internal.video.DecoderBudget.UNLIMITED),
    ): PlayerOrchestrator =
        PlayerOrchestrator(
            context = ApplicationProvider.getApplicationContext(),
            scope = scope.backgroundScope,
            commands = commands,
            decoderBudget = budget,
        ).also { o ->
            o.onPreloadError = { assetId, message -> preloadErrors += assetId to message }
            o.onError = { errors += it }
            o.onDecoderLimit = { id, limit -> limits += id to limit }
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
    fun `a video beyond the decoder limit is not played`() {
        val budget = io.screenly.labs.gapless.internal.video.DecoderBudget(1)
        budget.acquire(playing = true) {} // another player's clip is on screen
        val o = start(budget = budget)
        val clip = video("clip")

        send(PlayerCommand.Prepare(clip))
        send(PlayerCommand.Play(clip))

        assertEquals(listOf(clip.playbackId to 1), limits)
        assertEquals(listOf("No video decoder is free: all 1 allowed by maxVideoDecoders are in use"), errors)
        assertEquals("the player keeps what it was showing", ActiveContent.NONE, o.activeContent)
        assertEquals(1, budget.inUse)
    }


    private fun content(id: String) = PlaybackItem.Content(content = {}).also { it.assetId = id }

    private fun input(id: String) = PlaybackItem.Input(inputId = "hdmi2").also { it.assetId = id }



    @Test
    fun `a rotated player refuses a TV input`() {
        val o = start()
        o.updateRotation(90)

        send(PlayerCommand.Play(input("tv")))

        assertEquals(listOf("A TV input can't be shown in a rotated player"), errors)
        assertNull(o.input.renderState)
    }

    @Test
    fun `staged app content is ready once laid out, and its cut shows it`() {
        val o = start()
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
        val o = start()
        send(PlayerCommand.Play(content("clock")))

        send(PlayerCommand.Stop)

        assertTrue(o.content.renderState.slots.all { it == null })
    }

    @Test
    fun `the video engine is built up front`() {
        assertNotNull(start().video)
    }
}
