package io.screenly.labs.gapless

import java.util.UUID

/**
 * How far into a video playback is; see [GaplessController.videoPosition].
 *
 * @property asset The video playing.
 * @property playbackId This playback of it, as in [GaplessEvent.Started.playbackId].
 * @property positionMs Its position, in milliseconds from the start of the clip.
 */
public data class GaplessVideoPosition(
    val asset: GaplessAsset.Video,
    val playbackId: UUID,
    val positionMs: Long,
)
