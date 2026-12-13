package io.screenly.labs.gapless.sample

import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import io.screenly.labs.gapless.GaplessAsset
import io.screenly.labs.gapless.GaplessController
import io.screenly.labs.gapless.GaplessPlacement
import io.screenly.labs.gapless.GaplessWebConfig
import io.screenly.labs.gapless.GaplessPlayer
import io.screenly.labs.gapless.GaplessRotation
import io.screenly.labs.gapless.GaplessVideoConfig

class PlayerActivity : ComponentActivity() {
    companion object {
        private const val TAG = "GaplessPlayer"
        const val EXTRA_PLAYLIST = "playlist"
        const val EXTRA_VOLUME = "volume"
        const val EXTRA_CLOCK = "clock"
        const val EXTRA_UHD = "uhd"
        const val EXTRA_IDS = "ids"
        const val EXTRA_PLAYERS = "players"
        const val EXTRA_LAYERS = "layers"
        const val EXTRA_KINDS2 = "kinds2"
        const val EXTRA_LAYOUTS = "layouts"
        const val EXTRA_INPUT = "input"
        const val EXTRA_AUDIO = "audio"
        const val EXTRA_AUDIO_VOLUME = "audio_volume"
        const val EXTRA_SURFACE = "surface"
        const val EXTRA_RTSP_TCP = "rtspTcp"
        const val EXTRA_URL_MS = "urlMs"
        const val EXTRA_HOLD_MS = "holdMs"
        const val EXTRA_FALLBACK = "fallback"
        const val EXTRA_DECODERS = "decoders"
        const val EXTRA_LARGE_DECODERS = "largeDecoders"
        const val EXTRA_REUSE = "reuse"
        const val EXTRA_TRIGGER = "trigger"
        const val EXTRA_CONFIG_CHANGE_MS = "configChangeMs"
        val TRIGGER_POINTS_MS = listOf(1_500L, 3_200L, 4_700L, 2_300L, 5_700L, 3_900L)
        const val EXTRA_REJECT_OVER_LIMIT = "rejectOverLimit"
        const val EXTRA_ROTATION = "rotation"
        const val EXTRA_PLAYLIST2 = "playlist2"
        const val EXTRA_IDS2 = "ids2"
        const val EXTRA_VOLUME2 = "volume2"
        const val EXTRA_SYNC = "sync"
        const val EXTRA_ANCHOR = "anchor"
        const val EXTRA_LATE_MS = "lateMs"
        const val EXTRA_WALL = "wall"
        const val EXTRA_RESUME = "resume"
        const val EXTRA_LAYOUT_SYNC = "layoutSync"
        const val EXTRA_SCRIPTS = "scripts"
        const val EXTRA_FIT = "fit"
        const val EXTRA_BACKGROUND = "background"
        const val EXTRA_SERVER = "server"
        const val EXTRA_HEADER = "header"
        private const val DEFAULT_PLAYLIST = "mixed"
    }

    private var music: BackgroundMusic? = null

    override fun onDestroy() {
        music?.close()
        music = null
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        ServiceWorkerController.getInstance().apply {
            serviceWorkerWebSettings.allowContentAccess = true
            serviceWorkerWebSettings.allowFileAccess = true
            setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? = null
            })
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val powerManager = getSystemService(PowerManager::class.java)
        if (powerManager.isSustainedPerformanceModeSupported) {
            window.setSustainedPerformanceMode(true)
        }

        // Which generated playlist to loop, and at what volume. Passed through from MainActivity:
        // adb shell am start -S -n io.screenly.labs.gapless.sample/.MainActivity --es playlist codecs
        // --ez scripts false drops the page scripts and readiness waits, to compare without them.
        // --es fit cover and --es background 202020 frame every video and image that way.
        // --es server http://host:8000/ fetches the samples from an HTTP server serving the samples
        // folder, and --es header "Authorization: Bearer x" sends that header with every request.
        val manifest = SampleManifest.load(this).let {
            if (intent.getBooleanExtra(EXTRA_SCRIPTS, true)) it else it.withoutScripts()
        }.framed(
            fit = intent.getStringExtra(EXTRA_FIT)?.let(SampleManifest::parseFit),
            backgroundColor = intent.getStringExtra(EXTRA_BACKGROUND)?.let(SampleManifest::parseColor),
        ).served(intent.getStringExtra(EXTRA_SERVER), intent.getStringExtra(EXTRA_HEADER))
            // --es input <id> adds the TV input with that id as "input", to name in --es ids;
            // --es input hdmi picks the first HDMI port with something plugged in.
            .withInput(resolveInput(intent.getStringExtra(EXTRA_INPUT)))
            // native_clock, a clock drawn in Compose, can be named in --es ids like any sample.
            .withNativeClock()
        // --es audio music loops two tracks on a background audio channel, beside whatever plays
        // on screen; --ef audio_volume sets its volume (default 1).
        if (intent.getStringExtra(EXTRA_AUDIO) == "music") {
            music = BackgroundMusic(applicationContext, lifecycleScope, intent.getFloatExtra(EXTRA_AUDIO_VOLUME, 1f)).also { it.start() }
        }
        val playlistName = intent.getStringExtra(EXTRA_PLAYLIST) ?: DEFAULT_PLAYLIST
        val volume = intent.getFloatExtra(EXTRA_VOLUME, 1f)
        val showClock = intent.getBooleanExtra(EXTRA_CLOCK, false)
        // Videos above Full HD: on if asked, otherwise only if the display itself goes above it.
        val allowUhd =
            if (intent.hasExtra(EXTRA_UHD)) intent.getBooleanExtra(EXTRA_UHD, true) else displayIsAboveFullHd()
        // Synced playback across devices: "leader" on one, the leader's address on the others.
        intent.getStringExtra(EXTRA_SYNC)?.let { sync ->
            startSynced(manifest, sync, volume, showClock)
            return
        }

        // One player. With two layers, each plays its own schedule in its half of the screen.
        val layers = intent.getIntExtra(EXTRA_LAYERS, intent.getIntExtra(EXTRA_PLAYERS, 1)).coerceIn(1, 2)
        val first = resolvePlaylist(manifest, EXTRA_IDS, EXTRA_PLAYLIST, DEFAULT_PLAYLIST, volume, allowUhd)
        val controller = GaplessController(scope = lifecycleScope, preloadMs = 3_000)
        // Layouts instead of playlists: whole screens of assets, switched in one cut.
        val layoutMode = intent.getBooleanExtra(EXTRA_LAYOUTS, false)
        val runners = if (layoutMode) emptyList() else buildList {
            if (layers == 1) {
                // Cuts at points through each clip, as a button would, instead of at its end.
                val triggers = if (intent.getBooleanExtra(EXTRA_TRIGGER, false)) TRIGGER_POINTS_MS else emptyList()
                val resume = if (intent.getBooleanExtra(EXTRA_RESUME, false)) prefsResumeStore() else null
                add(PlaylistRunner(lifecycleScope, "", first, controller, triggerAtMs = triggers, resume = resume))
            } else {
                val left = GaplessPlacement(x = 0f, y = 0f, width = 0.5f, height = 1f)
                val right = GaplessPlacement(x = 0.5f, y = 0f, width = 0.5f, height = 1f)
                add(PlaylistRunner(lifecycleScope, "left", first.map { it.placed(left, layer = 0) }, controller, layer = 0))
                // The second layer stays muted unless asked, so the two soundtracks don't mix.
                val volume2 = intent.getFloatExtra(EXTRA_VOLUME2, 0f)
                // Without its own list, it plays the first one shifted by one, so the two differ.
                val second = if (intent.hasExtra(EXTRA_IDS2) || intent.hasExtra(EXTRA_PLAYLIST2)) {
                    resolvePlaylist(manifest, EXTRA_IDS2, EXTRA_PLAYLIST2, DEFAULT_PLAYLIST, volume2, allowUhd)
                } else {
                    (first.drop(1) + first.take(1)).map { it.withVolume(volume2) }
                }
                add(PlaylistRunner(lifecycleScope, "right", second.map { it.placed(right, layer = 1) }, controller, layer = 1))
            }
        }
        // The kinds of asset the second layer plays, such as "image,web"; all of them if not given.
        val kinds2 = intent.getStringExtra(EXTRA_KINDS2)?.split(',')?.mapNotNull { name ->
            GaplessAsset.Kind.entries.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
        }?.toSet()
        Log.d(
            TAG,
            "Layers: $layers (uhd=$allowUhd, rotation=${intent.getIntExtra(EXTRA_ROTATION, 0)}, " +
                "fallback=${intent.getBooleanExtra(EXTRA_FALLBACK, false)}, " +
                "decoders=${intent.getIntExtra(EXTRA_DECODERS, 0)}, kinds2=$kinds2)",
        )
        runners.forEach { it.start() }
        if (layoutMode) {
            fun asset(id: String, placement: GaplessPlacement, layer: Int = 0) =
                manifest.items(listOf(id), volume, allowUhd = true)!!.single().placed(placement, layer).asset
            val leftHalf = GaplessPlacement(width = 0.5f)
            val rightHalf = GaplessPlacement(x = 0.5f, width = 0.5f)
            val strip = GaplessPlacement(y = 0.8f, height = 0.2f)
            val layouts = listOf(
                listOf(asset("h264_1080p30", leftHalf), asset("image_1920x1080_jpg", rightHalf, layer = 1)),
                // The same clip carries on full screen, with a page in a strip over its bottom.
                listOf(asset("h264_1080p30", GaplessPlacement.Full), asset("web_timer", strip, layer = 1)),
                // One clip alone: the strip's layer is cleared.
                listOf(asset("hevc_1080p30", GaplessPlacement.Full)),
                listOf(
                    asset("vp9_1080p30", GaplessPlacement(width = 0.7f)),
                    asset("image_1920x1080_alpha_png", GaplessPlacement(x = 0.7f, width = 0.3f), layer = 1),
                ),
                // A see-through page over the whole of a clip: a lower third and a clock.
                listOf(asset("h264_1080p30", GaplessPlacement.Full), asset("web_lower_third", GaplessPlacement.Full, layer = 1)),
                // A clock drawn in Compose in a side panel, not a page.
                listOf(
                    asset("hevc_1080p30", GaplessPlacement(width = 0.7f)),
                    asset("native_clock", GaplessPlacement(x = 0.7f, width = 0.3f), layer = 1),
                ),
            )
            LayoutRunner(lifecycleScope, controller, layouts, holdMs = intent.getIntExtra(EXTRA_HOLD_MS, 3_000).toLong()).start()
        }

        // Clockwise, for a screen mounted on its side: 0, 90, 180 or 270.
        val rotation = when (intent.getIntExtra(EXTRA_ROTATION, 0)) {
            90 -> GaplessRotation.Deg90
            180 -> GaplessRotation.Deg180
            270 -> GaplessRotation.Deg270
            else -> GaplessRotation.Deg0
        }

        val baseConfig = videoConfig()
        val configChangeMs = intent.getIntExtra(EXTRA_CONFIG_CHANGE_MS, 0).toLong()

        setContent {
            // With configChangeMs, the config changes that often while playing: in turn a setting
            // that applies to the running players and one that needs new ones.
            var changes by remember { mutableIntStateOf(0) }
            if (configChangeMs > 0) {
                LaunchedEffect(Unit) {
                    while (true) {
                        delay(configChangeMs)
                        changes++
                        Log.d("GaplessPlayer", "Config change $changes: " + if (changes % 2 == 1) "live" else "new players")
                    }
                }
            }
            val videoConfig = remember(changes) {
                baseConfig.copy(
                    stallTimeoutMs = baseConfig.stallTimeoutMs + (changes + 1) / 2 % 2,
                    minBufferMs = baseConfig.minBufferMs + changes / 2 % 2,
                )
            }
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
                    GaplessPlayer(
                        modifier = Modifier.fillMaxSize(),
                        controller = controller,
                        rotation = rotation,
                        videoConfig = videoConfig,
                        webConfig = webConfig,
                        layerKinds = kinds2?.let { mapOf(1 to it) } ?: emptyMap(),
                    )
                    // The library falls back to TextureView when the player is rotated.
                    VideoPathLabel(controller, layers, surfaceView = videoConfig.surfaceView && rotation == GaplessRotation.Deg0)
                    if (showClock) DeviceClock()
                }
            }
        }
    }

    /** The video settings the launch extras ask for. */
    private fun videoConfig() = GaplessVideoConfig(
        // true: a decoder that can't open falls back to a software one instead of failing.
        enableDecoderFallback = intent.getBooleanExtra(EXTRA_FALLBACK, false),
        // How many video decoders the layers share; without it each uses up to two.
        maxVideoDecoders = intent.getIntExtra(EXTRA_DECODERS, 0).takeIf { it > 0 },
        rejectOverDecoderLimit = intent.getBooleanExtra(EXTRA_REJECT_OVER_LIMIT, false),
        // How many decoders clips above 1080p may hold at once; 0 for no limit. The library's default is 1.
        maxLargeVideoDecoders = if (intent.hasExtra(EXTRA_LARGE_DECODERS)) {
            intent.getIntExtra(EXTRA_LARGE_DECODERS, 1).takeIf { it > 0 }
        } else {
            1
        },
        // Video on SurfaceViews, which a busy page can't slow down. Only when not rotated.
        surfaceView = intent.getBooleanExtra(EXTRA_SURFACE, false),
        // true: a file after a file plays on the same decoder when it can.
        reuseDecoder = intent.getBooleanExtra(EXTRA_REUSE, false),
        // maxBufferMs >= the clip length so ExoPlayer can preload the next clip across the
        // whole slot instead of only its final few seconds.
        minBufferMs = 2_000,
        maxBufferMs = 12_000,
    )

    /**
     * Plays in step with other devices: [role] is "leader", which also picks the playlist for
     * everyone, or the leader's address. See [ClockSync] and [SyncedRunner].
     *
     * With two layers the playlist plays in the left half, and again in the right half one asset
     * ahead and muted, each layer on the shared schedule.
     */
    /** Saves where the playlist was in the app's preferences, to carry on there after a restart. */
    private fun prefsResumeStore(): ResumeStore {
        val prefs = getSharedPreferences("resume", MODE_PRIVATE)
        return object : ResumeStore {
            override fun load(): Pair<String, Long>? =
                prefs.getString("asset", null)?.let { it to prefs.getLong("positionMs", 0L) }

            override fun save(assetId: String, positionMs: Long) {
                prefs.edit().putString("asset", assetId).putLong("positionMs", positionMs).apply()
            }
        }
    }

    private fun startSynced(manifest: SampleManifest, role: String, volume: Float, showClock: Boolean) {
        val sync = if (role == "leader") {
            ClockSync.leader(resolvePlaylist(manifest, EXTRA_IDS, EXTRA_PLAYLIST, DEFAULT_PLAYLIST, volume, allowUhd = true).map { it.asset.id })
        } else {
            ClockSync.follower(role)
        }
        val anchor = intent.getBooleanExtra(EXTRA_ANCHOR, true)
        val lateMs = intent.getIntExtra(EXTRA_LATE_MS, 0).toLong()
        val layers = intent.getIntExtra(EXTRA_LAYERS, 1).coerceIn(1, 2)
        val volume2 = intent.getFloatExtra(EXTRA_VOLUME2, 0f)
        // The leader's list as is: filtering it here could leave this device on a different schedule.
        val wall = intent.getBooleanExtra(EXTRA_WALL, false)
        // With two layers: both change in one timed layout cut, or each on a schedule of its own.
        val layoutSync = layers == 2 && intent.getBooleanExtra(EXTRA_LAYOUT_SYNC, false)
        val partners: ((List<String>) -> List<SampleItem>?)? = if (!layoutSync) null else { ids ->
            manifest.items(ids.drop(1) + ids.take(1), volume2, allowUhd = true)
                ?.map { it.placed(GaplessPlacement(x = 0.5f, width = 0.5f), layer = 1) }
        }
        val runner = SyncedRunner(lifecycleScope, sync, anchor, lateMs, wall = wall, partners = partners) { ids ->
            val items = manifest.items(ids, volume, allowUhd = true)
            if (layers == 1) items else items?.map { it.placed(GaplessPlacement(width = 0.5f), layer = 0) }
        }
        val runners = buildList {
            add(runner)
            if (layers == 2 && !layoutSync) add(
                SyncedRunner(lifecycleScope, sync, anchor, lateMs, layer = 1, controller = runner.controller) { ids ->
                    manifest.items(ids.drop(1) + ids.take(1), volume2, allowUhd = true)
                        ?.map { it.placed(GaplessPlacement(x = 0.5f, width = 0.5f), layer = 1) }
                }
            )
        }
        Log.d(TAG, "Synced playback as ${if (sync.isLeader) "leader" else "follower of $role"}, layers: $layers")
        runners.forEach { it.start() }
        val videoConfig = videoConfig()

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
                    GaplessPlayer(
                        modifier = Modifier.fillMaxSize(),
                        controller = runner.controller,
                        videoConfig = videoConfig,
                        webConfig = webConfig,
                    )
                    VideoPathLabel(runner.controller, layers, surfaceView = videoConfig.surfaceView)
                    if (showClock) SharedClock(sync, runner)
                }
            }
        }
    }

    /**
     * The assets named by the [idsExtra] (comma-separated ids) or [playlistExtra] launch extra,
     * falling back to [default] when neither names anything known.
     */
    private fun resolvePlaylist(
        manifest: SampleManifest,
        idsExtra: String,
        playlistExtra: String,
        default: String,
        volume: Float,
        allowUhd: Boolean,
    ): List<SampleItem> {
        val ids = intent.getStringExtra(idsExtra)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        if (ids != null) {
            val urlMs = intent.getIntExtra(EXTRA_URL_MS, SampleManifest.URL_DURATION_MS.toInt()).toLong()
            manifest.items(ids, volume, allowUhd, intent.getBooleanExtra(EXTRA_RTSP_TCP, false), urlMs)?.let {
                Log.d(TAG, "Playlist $idsExtra: ${it.map { item -> item.asset.id }}")
                return it
            }
            Log.e(TAG, "Unknown ids in $ids")
        }
        val name = intent.getStringExtra(playlistExtra) ?: default
        val list = manifest.playlist(name, volume, allowUhd) ?: run {
            Log.e(TAG, "No playlist \"$name\"; have ${manifest.playlists.keys}")
            manifest.playlist(default, volume, allowUhd)!!
        }
        Log.d(TAG, "Playlist $name: ${list.map { it.asset.id }}")
        return list
    }

    /** Whether any mode of the main display is larger than 1920x1080. */
    private fun displayIsAboveFullHd(): Boolean {
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?: return true
        return display.supportedModes.any {
            maxOf(it.physicalWidth, it.physicalHeight) > 1920 || minOf(it.physicalWidth, it.physicalHeight) > 1080
        }
    }
}

/**
 * The shared clock and the sync status, drawn over the player. With the devices side by side, a
 * photo shows whether their clocks and clips agree.
 */
@Composable
private fun SharedClock(sync: ClockSync, runner: SyncedRunner) {
    var ms by remember { mutableLongStateOf(sync.now()) }
    val status by runner.status.collectAsState()
    LaunchedEffect(Unit) {
        while (true) withFrameMillis { ms = sync.now() }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomEnd) {
        Text(
            text = "shared %d:%02d.%03d\n%s".format(ms / 60_000 % 60, ms / 1000 % 60, ms % 1000, status),
            color = Color.White,
            fontSize = 28.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .padding(16.dp)
                .background(Color.Black.copy(alpha = 0.7f))
                .padding(horizontal = 12.dp, vertical = 4.dp),
        )
    }
}

/**
 * Which view video is drawn on, shown in the top right corner while a video is on screen in any
 * layer, so a photo or a recording of the screen says which path it shows.
 */
@Composable
private fun VideoPathLabel(controller: GaplessController, layers: Int, surfaceView: Boolean) {
    var showingVideo = false
    for (layer in 0 until layers) {
        val state by controller.currentState(layer).collectAsState()
        if (state?.asset is GaplessAsset.Video) showingVideo = true
    }
    if (!showingVideo) return
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
        Text(
            text = if (surfaceView) "SurfaceView" else "TextureView",
            color = Color.White,
            fontSize = 24.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .padding(16.dp)
                .background(Color.Black.copy(alpha = 0.7f))
                .padding(horizontal = 12.dp, vertical = 4.dp),
        )
    }
}

/**
 * The device's own clock, drawn over the player, so a camera recording shows real time next to
 * the clip's timer and a stall or gap can be measured.
 */
@Composable
private fun DeviceClock() {
    var ms by remember { mutableLongStateOf(SystemClock.uptimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) withFrameMillis { ms = SystemClock.uptimeMillis() }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomEnd) {
        Text(
            text = "device %d:%02d.%03d".format(ms / 60_000 % 60, ms / 1000 % 60, ms % 1000),
            color = Color.White,
            fontSize = 28.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .padding(16.dp)
                .background(Color.Black.copy(alpha = 0.7f))
                .padding(horizontal = 12.dp, vertical = 4.dp),
        )
    }

}

/** Sites lay themselves out for a desktop browser, as a TV screen needs, not their mobile layout. */
private val webConfig = GaplessWebConfig(
    userAgent = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36",
)

/** The TV input [name] names: an input id, or `hdmi` for the first HDMI port in use. */
private fun android.content.Context.resolveInput(name: String?): String? {
    if (name != "hdmi") return name
    val manager = getSystemService(android.media.tv.TvInputManager::class.java) ?: return name
    return manager.tvInputList.firstOrNull {
        it.type == android.media.tv.TvInputInfo.TYPE_HDMI && it.parentId == null &&
            manager.getInputState(it.id) == android.media.tv.TvInputManager.INPUT_STATE_CONNECTED
    }?.id ?: name
}
