package io.screenly.labs.gapless.internal

import androidx.compose.runtime.Composable
import io.screenly.labs.gapless.GaplessAsset

/**
 * Whether this asset is the same as [other], in the sense of [GaplessAsset]: equal in every field,
 * revision included, except a `Content`'s composable, which a lambda built afresh would never match.
 */
internal fun GaplessAsset.sameAs(other: GaplessAsset?): Boolean =
    other != null && identityOf(this) == identityOf(other)

private val NoContent: @Composable () -> Unit = {}

private fun identityOf(asset: GaplessAsset): GaplessAsset =
    if (asset is GaplessAsset.Content) asset.copy(content = NoContent) else asset
