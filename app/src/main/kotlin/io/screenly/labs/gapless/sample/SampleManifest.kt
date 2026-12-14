package io.screenly.labs.gapless.sample

import android.content.Context
import io.screenly.labs.gapless.GaplessAsset
import io.screenly.labs.gapless.GaplessFit
import io.screenly.labs.gapless.GaplessPlacement
import io.screenly.labs.gapless.GaplessRtspTransport
import org.json.JSONObject

/** An asset and how long the sample app shows it. */
data class SampleItem(val asset: GaplessAsset, val durationMs: Long) {
    /** The item with a video's or an input's volume set to [volume]; other assets have none. */
    fun withVolume(volume: Float): SampleItem = when (asset) {
        is GaplessAsset.Video -> copy(asset = asset.copy(volume = volume))
        is GaplessAsset.Input -> copy(asset = asset.copy(volume = volume))
        else -> this
    }

    /** The item shown in [placement] of its player. */
    fun placed(placement: GaplessPlacement): SampleItem = copy(
        asset = when (asset) {
            is GaplessAsset.Video -> asset.copy(placement = placement)
            is GaplessAsset.Image -> asset.copy(placement = placement)
            is GaplessAsset.Web -> asset.copy(placement = placement)
            is GaplessAsset.Input -> asset.copy(placement = placement)
            is GaplessAsset.Content -> asset.copy(placement = placement)
        },
    )
}

/**
 * The generated test media in assets/samples, described by samples.json. See samples/README.md
 * for what each asset and playlist is for.
 */
class SampleManifest(
    private val items: Map<String, SampleItem>,
    private val broken: Set<String>,
    val playlists: Map<String, List<String>>,
) {

    /**
     * The items of [name] in play order, or null if there is no such playlist. Without [allowUhd],
     * working videos larger than Full HD are left out; images and broken assets stay in.
     */
    fun playlist(name: String, volume: Float, allowUhd: Boolean): List<SampleItem>? =
        playlists[name]?.let { items(it, volume, allowUhd) }

    /** The named items in order, or null if any id is unknown. */
    fun items(
        ids: List<String>,
        volume: Float,
        allowUhd: Boolean,
        rtspTcp: Boolean = false,
        urlDurationMs: Long = URL_DURATION_MS,
    ): List<SampleItem>? =
        ids.takeIf { it.all { id -> "://" in id || id in items } }
            ?.map { id -> items[id] ?: SampleItem(GaplessAsset.Video(id = id, uri = id, rtspTransport = if (rtspTcp) GaplessRtspTransport.Tcp else GaplessRtspTransport.Udp), urlDurationMs) }
            ?.filter { allowUhd || it.asset.id in broken || !it.asset.isUhdVideo() }
            ?.map { it.withVolume(volume) }

    /**
     * The same media with an item named `input`, the TV input [inputId], which plays for 10 seconds
     * wherever a list of ids names it. Unchanged when [inputId] is null.
     */
    fun withInput(inputId: String?): SampleManifest = if (inputId == null) this else SampleManifest(
        items + ("input" to SampleItem(GaplessAsset.Input(id = "input", inputId = inputId), INPUT_DURATION_MS)),
        broken,
        playlists,
    )

    /** The same media with the native clock as an item named `native_clock`, playing for 10 seconds. */
    fun withNativeClock(): SampleManifest = SampleManifest(
        items + ("native_clock" to SampleItem(nativeClockAsset, NATIVE_CLOCK_DURATION_MS)),
        broken,
        playlists,
    )

    /** The same media with every page script and readiness wait removed, for comparison. */
    fun withoutScripts(): SampleManifest = mapAssets { a ->
        if (a is GaplessAsset.Web) a.copy(javaScript = null, waitForPageReady = false) else a
    }

    /** The same media with every asset given [fit] and [backgroundColor], where set. */
    fun framed(fit: GaplessFit?, backgroundColor: Int?): SampleManifest = mapAssets { a ->
        val bg = backgroundColor ?: a.backgroundColor
        when (a) {
            is GaplessAsset.Video -> a.copy(fit = fit ?: a.fit, backgroundColor = bg)
            is GaplessAsset.Image -> a.copy(fit = fit ?: a.fit, backgroundColor = bg)
            is GaplessAsset.Web -> a.copy(fit = fit ?: a.fit, backgroundColor = bg)
            is GaplessAsset.Input -> a.copy(fit = fit ?: a.fit, backgroundColor = bg)
            is GaplessAsset.Content -> a.copy(backgroundColor = bg)
        }
    }

    /**
     * The same media fetched from [server], an HTTP server serving the samples folder, instead of
     * from the APK, with [header] (`Name: value`) sent with every request. For testing networked
     * playback and request headers. Websites keep their own addresses.
     */
    fun served(server: String?, header: String?): SampleManifest {
        if (server == null && header == null) return this
        val base = server?.let { if (it.endsWith("/")) it else "$it/" }
        val extra = header?.let {
            val name = it.substringBefore(':').trim()
            require(name.isNotEmpty() && ':' in it) { "Header \"$it\" isn't Name: value" }
            mapOf(name to it.substringAfter(':').trim())
        }.orEmpty()
        fun moved(uri: String) = if (base != null && uri.startsWith(ASSET_PREFIX)) base + uri.removePrefix(ASSET_PREFIX) else uri
        return mapAssets { a ->
            when (a) {
                is GaplessAsset.Video -> a.copy(uri = moved(a.uri), requestHeaders = a.requestHeaders + extra)
                is GaplessAsset.Image -> a.copy(uri = moved(a.uri), requestHeaders = a.requestHeaders + extra)
                is GaplessAsset.Web -> a.copy(uri = moved(a.uri), requestHeaders = a.requestHeaders + extra)
                // An input is on the device, not fetched.
                is GaplessAsset.Input -> a
                is GaplessAsset.Content -> a
            }
        }
    }

    private fun mapAssets(transform: (GaplessAsset) -> GaplessAsset) = SampleManifest(
        items.mapValues { (_, item) -> item.copy(asset = transform(item.asset)) },
        broken,
        playlists,
    )

    private fun GaplessAsset.isUhdVideo(): Boolean {
        if (this !is GaplessAsset.Video) return false
        val w = width ?: return false
        val h = height ?: return false
        return maxOf(w, h) > 1920 || minOf(w, h) > 1080
    }

    companion object {
        const val INPUT_DURATION_MS = 10_000L
        const val NATIVE_CLOCK_DURATION_MS = 10_000L
        const val PATH = "samples/samples.json"
        private const val ASSET_PREFIX = "file:///android_asset/samples/"

        /** Stream types the samples may use, besides `video/` types. */
        private val STREAM_TYPES = setOf(
            "application/x-mpegurl",
            "application/vnd.apple.mpegurl",
            "application/dash+xml",
            "application/vnd.ms-sstr+xml",
            "application/x-rtsp",
        )

        /** How long an asset given as a bare URL, such as an RTSP stream, plays before the next. */
        const val URL_DURATION_MS = 20_000L

        /** `contain`, `cover`, `stretch` or `original`, in any case. */
        fun parseFit(name: String): GaplessFit =
            GaplessFit.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: throw IllegalArgumentException("Unknown fit \"$name\"; use contain, cover, stretch or original")

        /**
         * `RRGGBB` or `AARRGGBB`, with or without a leading `#`. The device shell reads `#` as the
         * start of a comment, so launch extras leave it out.
         */
        fun parseColor(hex: String): Int =
            android.graphics.Color.parseColor(if (hex.startsWith("#")) hex else "#$hex")

        private fun parseAsset(id: String, a: JSONObject): GaplessAsset {
            val uri = a.getString("uri")
            val mimeType = a.getString("mimeType")
            val width = a.optInt("width").takeIf { it > 0 }
            val height = a.optInt("height").takeIf { it > 0 }
            val fit = a.optString("fit").takeIf { it.isNotEmpty() }?.let(::parseFit) ?: GaplessFit.Contain
            val background = a.optString("background").takeIf { it.isNotEmpty() }
                ?.let(::parseColor) ?: 0xFF000000.toInt()
            val base = mimeType.substringBefore(';').trim().lowercase()
            return when {
                base.startsWith("video/") || base in STREAM_TYPES -> GaplessAsset.Video(
                    id, uri, mimeType = mimeType, width = width, height = height,
                    // Clipped to its slot, so a longer clip ends where the slot does.
                    durationMs = a.getLong("durationMs"),
                    fit = fit, backgroundColor = background,
                )
                base.startsWith("image/") -> GaplessAsset.Image(
                    id, uri, animationLoops = a.optInt("animationLoops").takeIf { it > 0 },
                    fit = fit, backgroundColor = background,
                )
                base == "text/html" || base == "application/xhtml+xml" -> GaplessAsset.Web(
                    id, uri, viewportWidth = width, viewportHeight = height,
                    javaScript = a.optString("javaScript").takeIf { it.isNotEmpty() },
                    waitForPageReady = a.optBoolean("waitForPageReady"),
                    muted = a.optBoolean("muted"),
                    fit = fit, backgroundColor = background,
                )
                else -> throw IllegalArgumentException("Sample \"$id\" has unsupported mimeType \"$mimeType\"")
            }
        }

        fun load(context: Context): SampleManifest {
            val json = JSONObject(context.assets.open(PATH).bufferedReader().use { it.readText() })
            val list = json.getJSONArray("assets")
            val broken = mutableSetOf<String>()
            val assets = (0 until list.length()).associate { i ->
                val a = list.getJSONObject(i)
                val id = a.getString("id")
                if (a.optBoolean("broken")) broken += id
                id to SampleItem(parseAsset(id, a), a.getLong("durationMs"))
            }
            val lists = json.getJSONObject("playlists")
            val playlists = lists.keys().asSequence().associateWith { name ->
                val ids = lists.getJSONArray(name)
                (0 until ids.length()).map { ids.getString(it) }
            }
            return SampleManifest(assets, broken, playlists)
        }
    }
}
