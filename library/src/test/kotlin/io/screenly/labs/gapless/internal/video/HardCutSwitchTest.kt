package io.screenly.labs.gapless.internal.video

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HardCutSwitchTest {
    private val clip = UUID.randomUUID()

    @Test
    fun `it is off until the device shows it can't run two decoders`() {
        assertFalse(HardCutSwitch().on)
    }

    @Test
    fun `a staged clip that fails to open its decoder puts the switch on trial`() {
        val switch = HardCutSwitch()

        switch.onStagedDecoderFailed(clip)

        assertTrue(switch.on)
        assertTrue(switch.isOnTrial(clip))
        assertFalse(switch.isOnTrial(UUID.randomUUID()))
        assertFalse(switch.isOnTrial(null))
    }

    @Test
    fun `the parked clip drawing at its cut confirms the switch`() {
        val switch = HardCutSwitch()
        switch.onStagedDecoderFailed(clip)

        switch.onParkedClipDrew(clip)

        assertTrue(switch.on)
        assertFalse(switch.isOnTrial(clip))
        switch.reset()
        assertTrue("a confirmed switch outlives a clear", switch.on)
    }

    @Test
    fun `another clip drawing confirms nothing`() {
        val switch = HardCutSwitch()
        switch.onStagedDecoderFailed(clip)

        switch.onParkedClipDrew(UUID.randomUUID())

        assertTrue(switch.isOnTrial(clip))
    }

    @Test
    fun `ending the trial goes back to seamless cuts`() {
        val switch = HardCutSwitch()
        switch.onStagedDecoderFailed(clip)

        switch.endTrial("the clip was at fault")

        assertFalse(switch.on)
        assertFalse(switch.isOnTrial(clip))
    }

    @Test
    fun `a clear drops a switch that is still on trial`() {
        val switch = HardCutSwitch()
        switch.onStagedDecoderFailed(clip)

        switch.reset()

        assertFalse(switch.on)
    }
}
