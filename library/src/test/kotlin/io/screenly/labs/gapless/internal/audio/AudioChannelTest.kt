package io.screenly.labs.gapless.internal.audio

import io.screenly.labs.gapless.GaplessAudioEvent
import io.screenly.labs.gapless.GaplessAudioInfo
import io.screenly.labs.gapless.GaplessAudioTrack
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AudioChannelTest {
    /** Records what the channel asks for; the test plays the player's part. */
    private class FakeEngine : AudioEngine {
        override var listener: AudioEngine.Listener? = null
        var playing: AudioItem? = null
        var queued: AudioItem? = null
        var stops = 0
        var released = false
        override var volume = 1f
        override val positionMs = 1_234L

        override fun play(first: AudioItem, next: AudioItem?) { playing = first; queued = next }
        override fun setNext(next: AudioItem?) { queued = next }
        override fun stop() { stops++; playing = null; queued = null }
        override fun release() { released = true }

        fun start() = listener!!.onStarted(playing!!, GaplessAudioInfo(), null)
        fun advance() { playing = queued!!; queued = null; listener!!.onStarted(playing!!, GaplessAudioInfo(), null) }
        fun end() = listener!!.onQueueEnded(playing!!)
        fun fail(message: String = "bad file") = listener!!.onError(playing!!, message)
    }

    private val engine = FakeEngine()
    private val channel = AudioChannel(engine)
    private val events = mutableListOf<GaplessAudioEvent>()

    private fun track(id: String, volume: Float = 1f) = GaplessAudioTrack(id, "file:///$id.mp3", volume)

    private fun names() = events.map { "${it.javaClass.simpleName} ${it.track.id}" }

    private fun runChannel(block: () -> Unit) = runTest(UnconfinedTestDispatcher()) {
        val job = launch { channel.events.collect { events += it } }
        block()
        job.cancel()
    }

    @Test
    fun `a track is started once it sounds, not when it is asked for`() = runChannel {
        channel.play(track("a"))
        assertTrue(events.isEmpty())
        assertNull(channel.current.value)
        assertEquals(0L, channel.positionMs)

        engine.start()
        assertEquals(listOf("Started a"), names())
        assertEquals("a", channel.current.value?.track?.id)
        assertEquals(1_234L, channel.positionMs)
    }

    @Test
    fun `a staged track follows the current one, which completes`() = runChannel {
        channel.play(track("a"))
        engine.start()
        channel.prepareNext(track("b"))
        assertEquals("b", engine.queued?.track?.id)

        engine.advance()
        assertEquals(listOf("Started a", "Completed a", "Ended a", "Started b"), names())
        assertEquals("b", channel.current.value?.track?.id)
    }

    @Test
    fun `staging again replaces the track staged before`() = runChannel {
        channel.play(track("a"))
        engine.start()
        channel.prepareNext(track("b"))
        channel.prepareNext(track("c"))
        assertEquals("c", engine.queued?.track?.id)
    }

    @Test
    fun `staging with nothing playing plays at once`() = runChannel {
        channel.prepareNext(track("a"))
        assertEquals("a", engine.playing?.track?.id)
    }

    @Test
    fun `play cuts off the current track and forgets the staged one`() = runChannel {
        channel.play(track("a"))
        engine.start()
        channel.prepareNext(track("b"))

        channel.play(track("c"))
        assertEquals("c", engine.playing?.track?.id)
        assertNull(engine.queued)
        engine.start()
        assertEquals(listOf("Started a", "Ended a", "Started c"), names())
    }

    @Test
    fun `the last track completes and the channel falls silent`() = runChannel {
        channel.play(track("a"))
        engine.start()
        engine.end()
        assertEquals(listOf("Started a", "Completed a", "Ended a"), names())
        assertNull(channel.current.value)
    }

    @Test
    fun `a failed track is reported, and the staged one plays instead`() = runChannel {
        channel.play(track("a"))
        engine.start()
        channel.prepareNext(track("b"))

        engine.fail()
        assertEquals(listOf("Started a", "Error a", "Ended a"), names())
        assertEquals("b", engine.playing?.track?.id)
    }

    @Test
    fun `a track that fails before it sounds gets no Ended`() = runChannel {
        channel.play(track("a"))
        engine.fail()
        assertEquals(listOf("Error a"), names())
    }

    @Test
    fun `stop ends the track, forgets the staged one and stops the player`() = runChannel {
        channel.play(track("a"))
        engine.start()
        channel.prepareNext(track("b"))
        channel.stop()
        assertEquals(listOf("Started a", "Ended a"), names())
        assertEquals(1, engine.stops)
        assertNull(channel.current.value)
    }

    @Test
    fun `the player's volume is the channel's times the track's`() = runChannel {
        channel.volume = 0.5f
        channel.play(track("a", volume = 0.4f))
        assertEquals(0.2f, engine.volume, 1e-6f)
        channel.prepareNext(track("b", volume = 1f))
        engine.start()
        engine.advance()
        assertEquals(0.5f, engine.volume, 1e-6f)
    }

    @Test
    fun `tags known as a track starts are in its first state`() = runChannel {
        channel.play(track("a"))
        engine.listener!!.onStarted(engine.playing!!, GaplessAudioInfo(title = "Song"), 90_000)
        assertEquals("Song", channel.current.value?.info?.title)
        assertEquals(90_000L, channel.current.value?.durationMs)
    }

    @Test
    fun `a file's tags and length reach the current state`() = runChannel {
        channel.play(track("a"))
        engine.start()
        engine.listener!!.onInfo(engine.playing!!, GaplessAudioInfo(title = "Song", artist = "Band"), 180_000)
        assertEquals("Song", channel.current.value?.info?.title)
        assertEquals("Band", channel.current.value?.info?.artist)
        assertEquals(180_000L, channel.current.value?.durationMs)
    }

    @Test
    fun `close stops and releases the player, and later calls do nothing`() = runChannel {
        channel.play(track("a"))
        channel.close()
        assertTrue(engine.released)
        channel.play(track("b"))
        assertNull(engine.playing)
    }
}
