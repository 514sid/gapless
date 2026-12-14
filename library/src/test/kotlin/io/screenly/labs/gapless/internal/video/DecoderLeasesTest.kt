package io.screenly.labs.gapless.internal.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DecoderLeasesTest {
    private val revoked = mutableListOf<Int>()

    private fun leases(budget: DecoderBudget) = DecoderLeases(budget, onRevoked = { revoked += it })

    @Test
    fun `with no limit every slot gets a decoder`() {
        val leases = leases(DecoderBudget(DecoderBudget.UNLIMITED))

        assertTrue(leases.acquire(0, playing = true))
        assertTrue(leases.acquire(1, playing = false))
        assertTrue(leases.canPlay())
        leases.release(0)
    }

    @Test
    fun `a staged clip gets a decoder only while one is spare`() {
        val budget = DecoderBudget(1)
        val leases = leases(budget)

        assertTrue(leases.acquire(0, playing = true))
        assertFalse(leases.acquire(1, playing = false))
        assertEquals(1, budget.inUse)

        leases.release(0)
        assertTrue(leases.acquire(1, playing = false))
    }

    @Test
    fun `asking again for a slot that holds a decoder takes no second one`() {
        val budget = DecoderBudget(2)
        val leases = leases(budget)

        leases.acquire(0, playing = false)
        leases.acquire(0, playing = true)

        assertEquals(1, budget.inUse)
    }

    @Test
    fun `a staged clip's decoder can be taken by another player, and the slot is told`() {
        val budget = DecoderBudget(1)
        val leases = leases(budget)
        leases.acquire(1, playing = false)

        budget.acquire(playing = true) {}

        assertEquals(listOf(1), revoked)
        assertEquals("the slot no longer counts as holding one", 1, budget.inUse)
        leases.release(1) // nothing left to give back
        assertEquals(1, budget.inUse)
    }

    @Test
    fun `once its clip plays, the decoder can't be taken`() {
        val budget = DecoderBudget(1)
        val leases = leases(budget)
        leases.acquire(1, playing = false)
        leases.acquire(1, playing = true)

        budget.acquire(playing = true) {}

        assertTrue(revoked.isEmpty())
    }

    @Test
    fun `a clip beyond the budget is refused`() {
        val budget = DecoderBudget(1)
        budget.acquire(playing = true) {}
        val leases = leases(budget)

        assertFalse(leases.canPlay())
        assertFalse(leases.acquire(0, playing = true))
        assertEquals(1, budget.inUse)
    }

    @Test
    fun `a raised limit makes room at once`() {
        val budget = DecoderBudget(1)
        budget.acquire(playing = true) {}
        val leases = leases(budget)
        assertFalse(leases.canPlay())

        budget.maxVideoDecoders = 2

        assertTrue(leases.acquire(0, playing = true))
    }

    @Test
    fun `a slot that holds a decoder can still play`() {
        val budget = DecoderBudget(1)
        val leases = leases(budget)
        leases.acquire(0, playing = true)

        assertTrue(leases.canPlay())
    }
}
