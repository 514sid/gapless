package io.screenly.labs.gapless.internal.content

import io.screenly.labs.gapless.internal.PlaybackItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class ContentStateMachineTest {
    private val shown = mutableListOf<UUID>()
    private val machine = ContentStateMachine().also { it.onShown = { id -> shown += id } }

    private fun item() = PlaybackItem.Content(content = {})

    @Test
    fun `staged content is ready once laid out`() {
        val next = item()
        machine.prepare(next)
        assertFalse(machine.isPrepareComplete)
        machine.onLaidOut(next.playbackId)
        assertTrue(machine.isPrepareComplete)
    }

    @Test
    fun `staged content goes in the slot not on screen and is shown at its cut`() {
        val first = item()
        machine.play(first)
        val active = machine.renderState.activeSlot
        val next = item()
        machine.prepare(next)
        assertEquals(first.playbackId, machine.renderState.slots[active]?.playbackId)
        assertEquals(next.playbackId, machine.renderState.slots[1 - active]?.playbackId)

        machine.play(next)
        assertEquals(1 - active, machine.renderState.activeSlot)
        assertEquals(next.playbackId, machine.renderState.showing)
    }

    @Test
    fun `started once drawn, and only once`() {
        val first = item()
        machine.play(first)
        assertTrue(shown.isEmpty())
        machine.onDrawn(first.playbackId)
        machine.onDrawn(first.playbackId)
        assertEquals(listOf(first.playbackId), shown)
    }

    @Test
    fun `a draw for content no longer showing is ignored`() {
        val first = item()
        machine.play(first)
        machine.play(item())
        machine.onDrawn(first.playbackId)
        assertTrue(shown.isEmpty())
    }

    @Test
    fun `content cut away from is dropped once the new one is drawn`() {
        val first = item()
        machine.play(first)
        machine.onDrawn(first.playbackId)
        val next = item()
        machine.play(next)
        machine.onDrawn(next.playbackId)
        assertNull(machine.renderState.slots[1 - machine.renderState.activeSlot])
    }

    @Test
    fun `content staged before the current one is drawn keeps its slot`() {
        val first = item()
        machine.play(first)
        val next = item()
        machine.prepare(next)
        machine.onDrawn(first.playbackId)
        assertEquals(next.playbackId, machine.renderState.slots[1 - machine.renderState.activeSlot]?.playbackId)
    }

    @Test
    fun `clear empties both slots`() {
        machine.play(item())
        machine.prepare(item())
        machine.clear()
        assertTrue(machine.renderState.slots.all { it == null })
        assertFalse(machine.isPrepareComplete)
    }
}
