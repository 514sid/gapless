package io.screenly.labs.gapless.internal.input

import android.media.tv.TvInputManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.screenly.labs.gapless.internal.PlaybackItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InputStateMachineTest {
    private val shown = mutableListOf<UUID>()
    private val errors = mutableListOf<String>()
    private var problem: String? = null
    private val machine = InputStateMachine(ApplicationProvider.getApplicationContext()) { problem }.also {
        it.onShown = { id -> shown += id }
        it.onError = { message -> errors += message }
    }

    private fun hdmi(id: String = "hdmi2") = PlaybackItem.Input(inputId = id)

    private fun idle(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test
    fun `started only once the input's picture arrives`() {
        val item = hdmi()
        machine.play(item)
        idle()
        assertTrue(shown.isEmpty())
        assertEquals("hdmi2", machine.renderState?.inputId)

        machine.onVideoAvailable(item.playbackId)
        machine.onVideoAvailable(item.playbackId)
        assertEquals(listOf(item.playbackId), shown)
    }

    @Test
    fun `a picture for an input no longer shown is ignored`() {
        val first = hdmi()
        machine.play(first)
        machine.play(hdmi("hdmi1"))
        machine.onVideoAvailable(first.playbackId)
        assertTrue(shown.isEmpty())
    }

    @Test
    fun `an input with no picture in 10 seconds is reported`() {
        machine.play(hdmi())
        idle(9_000)
        assertTrue(errors.isEmpty())
        idle(1_500)
        assertEquals(1, errors.size)
    }

    @Test
    fun `an input shown before is not reported late`() {
        val item = hdmi()
        machine.play(item)
        machine.onVideoAvailable(item.playbackId)
        idle(15_000)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `playing the input on screen again starts at once`() {
        val first = hdmi()
        machine.play(first)
        machine.onVideoAvailable(first.playbackId)
        val again = hdmi()
        machine.play(again)
        idle()
        assertEquals(listOf(first.playbackId, again.playbackId), shown)
        idle(15_000)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `a lost picture is reported once, and tuning is not a loss`() {
        val item = hdmi()
        machine.play(item)
        machine.onVideoAvailable(item.playbackId)
        machine.onVideoUnavailable(item.playbackId, TvInputManager.VIDEO_UNAVAILABLE_REASON_TUNING)
        assertTrue(errors.isEmpty())
        machine.onVideoUnavailable(item.playbackId, TvInputManager.VIDEO_UNAVAILABLE_REASON_UNKNOWN)
        machine.onVideoUnavailable(item.playbackId, TvInputManager.VIDEO_UNAVAILABLE_REASON_UNKNOWN)
        assertEquals(1, errors.size)
    }

    @Test
    fun `an input the device doesn't have is reported and nothing is tuned`() {
        problem = "No TV input \"hdmi9\" on this device"
        machine.play(hdmi("hdmi9"))
        assertEquals(listOf("No TV input \"hdmi9\" on this device"), errors)
        assertNull(machine.renderState)
    }

    @Test
    fun `clear takes the input off and stops its timeout`() {
        machine.play(hdmi())
        machine.clear()
        idle(15_000)
        assertNull(machine.renderState)
        assertTrue(errors.isEmpty())
    }
}
