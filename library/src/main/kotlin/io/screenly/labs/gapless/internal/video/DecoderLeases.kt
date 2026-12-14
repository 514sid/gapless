package io.screenly.labs.gapless.internal.video

/** The decoders the engine's two slots hold from the [DecoderBudget] the players share. */
internal class DecoderLeases(
    private val budget: DecoderBudget,
    /** Another player's clip on screen took the decoder [slot]'s staged clip was holding. */
    private val onRevoked: (slot: Int) -> Unit,
) {
    private val leases = arrayOfNulls<DecoderBudget.Lease>(2)

    /**
     * Takes a decoder for [slot]. False for a staged clip when no
     * decoder is spare: it is then parked and cut to hard, as on a device that can't open a second
     * decoder. False for a [playing] clip when every decoder is held by clips on screen.
     */
    fun acquire(slot: Int, playing: Boolean): Boolean {
        leases[slot]?.let {
            if (playing) budget.promote(it)
            return true
        }
        leases[slot] = budget.acquire(playing) {
            leases[slot] = null
            onRevoked(slot)
        } ?: return false
        return true
    }

    fun release(slot: Int) {
        val lease = leases[slot] ?: return
        leases[slot] = null
        budget.release(lease)
    }

    /**
     * Whether a clip can be put on screen here within the budget. A decoder already held is enough:
     * the playing clip's is freed for the next one at a hard cut, and a staged clip's is its own.
     */
    fun canPlay(): Boolean = leases.any { it != null } || budget.hasRoomToPlay()
}
