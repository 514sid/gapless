package io.screenly.labs.gapless.devicetest

import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.view.Display
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.screenly.labs.gapless.GaplessAsset
import io.screenly.labs.gapless.GaplessController
import io.screenly.labs.gapless.GaplessDecoders
import io.screenly.labs.gapless.GaplessPlacement
import io.screenly.labs.gapless.GaplessDiagnosticsApi
import io.screenly.labs.gapless.GaplessEvent
import io.screenly.labs.gapless.ExperimentalGaplessApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Plays a [Scenario] on screen the way an app would, recording everything, and returns the
 * recording. Each player has its own controller. It starts its first asset, stages the next as soon
 * as one starts, and plays it when the one before is due to end (or as far through as
 * [Scenario.cutAt] says), timed from the [GaplessEvent.Started] of the one before.
 */
@OptIn(GaplessDiagnosticsApi::class, ExperimentalGaplessApi::class)
class ScenarioRunner(private val scenario: Scenario) {

    class Run(
        val recorder: Recorder,
        /** The [System.nanoTime] at a wall-clock millisecond, to put event timestamps on that clock. */
        val nanoAtWall: (Long) -> Long,
        val pssBeforeKb: Long,
        val pssAfterKb: Long,
        /** What went wrong driving the scenario: an asset that never started, and the like. */
        val problems: List<String>,
        /**
         * Times when the app wasn't showing, or was being rebuilt, because of an [Scenario.Action]:
         * cuts due then aren't measured, and assets played then needn't start on time.
         */
        val excused: List<LongRange>,
        /** Decoders still open a second after the player was closed. */
        val decodersLeftOpen: Int,
        /** The coarse pictures taken by [Scenario.Action.Screenshot], with their labels, in order. */
        val screens: List<Pair<String, IntArray>> = emptyList(),
    )

    private val recorder = Recorder()
    private val events = MutableStateFlow<List<GaplessEvent>>(emptyList())
    private val problems = mutableListOf<String>()
    private val excused = mutableListOf<LongRange>()

    private val wallAtStart = System.currentTimeMillis()
    private val nanoAtStart = System.nanoTime()
    private fun nanoAtWall(wallMs: Long) = nanoAtStart + (wallMs - wallAtStart) * 1_000_000
    private fun wallAtNano(ns: Long) = wallAtStart + (ns - nanoAtStart) / 1_000_000

    private lateinit var activity: ActivityScenario<ScenarioActivity>
    private lateinit var controllers: List<GaplessController>
    private val decoders = GaplessDecoders(scenario.maxVideoDecoders, scenario.maxLargeVideoDecoders)
    private var config = scenario.config

    fun run(): Run = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val count = maxOf(scenario.players.size, scenario.steps.maxOfOrNull { it.size } ?: 0, 1)
        controllers = List(count) { GaplessController(scope) }
        for (controller in controllers) {
            scope.launch {
                controller.events.collect { event ->
                    recorder.event(event)
                    events.value += event
                }
            }
        }
        activity = ActivityScenario.launch(ScenarioActivity::class.java)
        val displays = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(DisplayManager::class.java)
        val modeListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) recordMode(displays)
            }
        }
        val pssBefore: Long
        val pssAfter: Long
        try {
            show()
            recordMode(displays)
            displays.registerDisplayListener(modeListener, Handler(Looper.getMainLooper()))
            withContext(Dispatchers.Main) { recorder.start() }
            // Let the window settle before anything plays.
            delay(SETTLE_MS)
            pssBefore = Debug.getPss()

            val audio = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(AudioManager::class.java)
            val listening = scope.launch {
                while (true) {
                    recorder.sound(audio.activePlaybackConfigurations.isNotEmpty())
                    delay(SOUND_EVERY_MS)
                }
            }
            val actions = scope.launch {
                var at = 0L
                for ((time, action) in scenario.actions) {
                    delay(time - at)
                    at = time
                    act(action)
                }
            }
            if (scenario.steps.isNotEmpty()) {
                driveSteps()
            } else {
                scenario.players.mapIndexed { player, assets ->
                    scope.launch {
                        delay(player * scenario.staggerMs)
                        drive(player, assets)
                    }
                }.joinAll()
            }
            actions.cancel()
            listening.cancel()
            delay(TAIL_MS)
            withContext(Dispatchers.Main) { recorder.stop() }
            pssAfter = Debug.getPss()
        } finally {
            displays.unregisterDisplayListener(modeListener)
            controllers.forEach { it.close() }
            scope.cancel()
            activity.close()
        }
        delay(CLOSE_MS)
        Run(recorder, ::nanoAtWall, pssBefore, pssAfter, problems.toList(), excused.toList(), recorder.decodersOpen.get(), screens.toList())
    }

    private fun show() {
        activity.onActivity {
            it.videoConfig.value = config
            it.show(controllers.mapIndexed { i, c -> c to recorder.forPlayer(i) }, decoders, scenario.rotation)
        }
    }

    private fun recordMode(displays: DisplayManager) {
        val mode = displays.getDisplay(Display.DEFAULT_DISPLAY)?.mode ?: return
        recorder.mode(mode.physicalWidth, mode.physicalHeight, mode.refreshRate)
    }

    private suspend fun act(action: Scenario.Action) {
        recorder.action(action.toString())
        val from = System.nanoTime()
        when (action) {
            is Scenario.Action.Config -> {
                config = action.config
                activity.onActivity { it.videoConfig.value = config }
            }
            is Scenario.Action.Background -> {
                withContext(Dispatchers.IO) { activity.moveToState(Lifecycle.State.CREATED) }
                delay(action.ms)
                withContext(Dispatchers.IO) { activity.moveToState(Lifecycle.State.RESUMED) }
                excused += from..System.nanoTime() + RECOVER_MS * 1_000_000
            }
            Scenario.Action.Recreate -> {
                withContext(Dispatchers.IO) { activity.recreate() }
                show()
                excused += from..System.nanoTime() + RECOVER_MS * 1_000_000
            }
            is Scenario.Action.Screenshot -> withContext(Dispatchers.IO) {
                val shot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
                if (shot == null) {
                    problems += "couldn't take a screenshot for ${action.label}"
                } else {
                    screens += action.label to grid(shot, action.region)
                    shot.recycle()
                }
            }
            is Scenario.Action.TrimMemory -> withContext(Dispatchers.IO) {
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                val pkg = instrumentation.targetContext.packageName
                instrumentation.uiAutomation.executeShellCommand("am send-trim-memory $pkg ${action.level}").close()
            }
        }
    }

    private fun isExcused(ns: Long) = excused.any { ns in it }

    private val screens = mutableListOf<Pair<String, IntArray>>()

    /** The mean colour, as packed RGB, of each cell of a 4 by 4 grid over [region] of [shot]. */
    private fun grid(shot: android.graphics.Bitmap, region: GaplessPlacement): IntArray {
        val bitmap = if (shot.config == android.graphics.Bitmap.Config.HARDWARE) shot.copy(android.graphics.Bitmap.Config.ARGB_8888, false) else shot
        val x0 = (region.x * bitmap.width).toInt()
        val y0 = (region.y * bitmap.height).toInt()
        val w = (region.width * bitmap.width).toInt().coerceAtLeast(4)
        val h = (region.height * bitmap.height).toInt().coerceAtLeast(4)
        return IntArray(16) { cell ->
            val cx = x0 + (cell % 4) * w / 4
            val cy = y0 + (cell / 4) * h / 4
            var r = 0L; var g = 0L; var b = 0L; var n = 0
            // Every fourth pixel of the cell is plenty for a mean.
            for (y in cy until (cy + h / 4).coerceAtMost(bitmap.height) step 4) for (x in cx until (cx + w / 4).coerceAtMost(bitmap.width) step 4) {
                val p = bitmap.getPixel(x, y)
                r += (p shr 16) and 0xff; g += (p shr 8) and 0xff; b += p and 0xff; n++
            }
            if (n == 0) 0 else ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()
        }.also { if (bitmap !== shot) bitmap.recycle() }
    }

    private suspend fun drive(player: Int, assets: List<GaplessAsset>) {
        val controller = controllers[player]
        var current = assets.first()
        recorder.play(player, current.id, System.nanoTime())
        var mark = events.value.size
        controller.start(current)
        var startedAt = awaitStart(current, STARTUP_MS, mark) ?: run {
            if (!failing(current)) problems += "${current.id} never started"
            System.nanoTime()
        }
        for (next in assets.drop(1)) {
            if (scenario.staged) controller.prepareNext(next)
            val playFor = (Media.playsFor(current) * scenario.cutAt).toLong()
            val due = startedAt + playFor * 1_000_000
            if (scenario.synced) {
                // Played when due, with that time as the clip's zero. play() cuts at once, so a
                // call ahead of time started the clip early and then seeked it back to its start.
                delay(((due - System.nanoTime()) / 1_000_000).coerceAtLeast(0))
                recorder.play(player, next.id, due)
                mark = events.value.size
                controller.play(next, wallAtNano(due))
            } else {
                delay(((due - System.nanoTime()) / 1_000_000).coerceAtLeast(0))
                recorder.play(player, next.id, System.nanoTime())
                mark = events.value.size
                controller.play(next)
            }
            val playedAt = System.nanoTime()
            startedAt = awaitStart(next, CUT_TIMEOUT_MS, mark) ?: run {
                if (!failing(next) && !isExcused(playedAt)) problems += "${next.id} didn't start within $CUT_TIMEOUT_MS ms of being due"
                System.nanoTime()
            }
            current = next
        }
        // The last one plays to its end.
        val end = startedAt + Media.playsFor(current) * 1_000_000
        delay(((end - System.nanoTime()) / 1_000_000).coerceAtLeast(0))
    }

    /**
     * Plays [Scenario.steps] in turn, each a whole-screen layout over the players, the way the
     * reference says to change one: the assets that change are staged ahead, and every player is
     * cut with the same start time. An asset already on screen in its player is left playing, and
     * a player with nothing in the layout is stopped at that time.
     */
    private suspend fun driveSteps() {
        val seen = HashSet<String>()
        for ((i, step) in scenario.steps.withIndex()) {
            if (i > 0) delay(scenario.stepMs - STAGE_AHEAD_MS)
            val changing = controllers.indices.filter { p ->
                val asset = step.getOrNull(p)
                asset != null && asset != controllers[p].currentState.value?.asset
            }
            changing.forEach { p -> controllers[p].prepareNext(step[p]!!) }
            val due = System.nanoTime() + STAGE_AHEAD_MS * 1_000_000
            val fresh = changing.filter { p -> seen.add(step[p]!!.id) }
            fresh.forEach { p -> recorder.play(p, step[p]!!.id, due) }
            val mark = events.value.size
            changing.forEach { p -> controllers[p].play(step[p]!!, wallAtNano(due)) }
            delay(STAGE_AHEAD_MS)
            controllers.indices.filter { step.getOrNull(it) == null }.forEach { controllers[it].stop() }
            for (p in fresh) {
                val asset = step[p]!!
                if (awaitStart(asset, CUT_TIMEOUT_MS, mark) == null && !failing(asset)) problems += "${asset.id} didn't start within $CUT_TIMEOUT_MS ms of its layout"
            }
        }
        delay(scenario.stepMs)
    }

    private fun failing(asset: GaplessAsset) = asset.id.substringBefore('#') in scenario.failing

    /**
     * The [System.nanoTime] [asset] started at, by its [GaplessEvent.Started], or null if it
     * failed or didn't start within [timeoutMs]. Only events from index [from] count, taken just
     * before the asset was played: a preload error from staging is no outcome of the play() that
     * loads the asset again.
     */
    private suspend fun awaitStart(asset: GaplessAsset, timeoutMs: Long, from: Int): Long? {
        val outcome = withTimeoutOrNull(timeoutMs) {
            events.first { all -> all.drop(from).any { it.isOutcomeOf(asset) } }.drop(from).first { it.isOutcomeOf(asset) }
        }
        return (outcome as? GaplessEvent.Started)?.let { nanoAtWall(it.timestamp) }
    }

    private fun GaplessEvent.isOutcomeOf(asset: GaplessAsset) = when (this) {
        is GaplessEvent.Started -> this.asset.id == asset.id
        is GaplessEvent.PlaybackError -> this.asset.id == asset.id
        is GaplessEvent.PreloadError -> this.asset.id == asset.id
        else -> false
    }

    private companion object {
        const val SETTLE_MS = 1_500L
        const val SOUND_EVERY_MS = 100L
        const val TAIL_MS = 1_000L
        const val CLOSE_MS = 1_000L
        const val STARTUP_MS = 15_000L
        const val CUT_TIMEOUT_MS = 8_000L
        /** How long after the app is back, or rebuilt, it has to be playing again. */
        const val RECOVER_MS = 3_000L
        /** How early a layout is staged before it is played. */
        const val STAGE_AHEAD_MS = 1_500L
    }
}
