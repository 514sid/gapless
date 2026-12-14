package io.screenly.labs.gapless

/**
 * Where on the player an asset is shown, as fractions of the player's width and height: [x] and
 * [y] are its top left corner and [width] and [height] its size. The default fills the player.
 *
 * `GaplessPlacement(x = 0f, y = 0.8f, width = 1f, height = 0.2f)` is a strip across the bottom
 * fifth. The asset's [GaplessAsset.fit] and [GaplessAsset.backgroundColor] apply inside this area,
 * and nothing is drawn outside it, so whatever is behind the player shows through there.
 *
 * Positions are as the viewer sees them: with a [GaplessRotation] the placement turns with the
 * content.
 *
 * @throws IllegalArgumentException if the area is empty or reaches outside the player.
 */
public data class GaplessPlacement(
    val x: Float = 0f,
    val y: Float = 0f,
    val width: Float = 1f,
    val height: Float = 1f,
) {
    init {
        require(width > 0f && height > 0f) { "A placement needs a width and height above 0, got $width x $height" }
        require(x >= 0f && y >= 0f && x + width <= 1f + EDGE && y + height <= 1f + EDGE) {
            "A placement must stay inside the player (0..1), got x=$x y=$y width=$width height=$height"
        }
    }

    public companion object {
        /** The whole player. */
        public val Full: GaplessPlacement = GaplessPlacement()

        // Thirds and the like don't add up to exactly 1 in floating point.
        private const val EDGE = 0.0001f
    }
}
