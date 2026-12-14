@file:OptIn(GaplessDiagnosticsApi::class)

package io.screenly.labs.gapless.devicetest

import android.media.MediaCodecList
import android.os.Build
import io.screenly.labs.gapless.GaplessDiagnosticsApi
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Writes a run's results as JSON into the app's files, under results/, where the host script
 * (devicetest/run.py) reads them.
 */
object Results {
    private val dir: File
        get() = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "results").apply { mkdirs() }

    fun write(scenario: Scenario, run: ScenarioRunner.Run, analysis: Analysis, failures: List<String>) {
        val json = JSONObject()
            .put("scenario", scenario.name)
            .put("config", scenario.config.toString())
            .put("device", device())
            .put("refresh_hz", analysis.refreshHz)
            .put("frame_source", JSONObject(analysis.frameSource.mapKeys { it.key.toString() }))
            .put("failures", JSONArray(failures))
            .put("problems", JSONArray(run.problems))
            .put("known_issue", scenario.knownIssue ?: JSONObject.NULL)
            .put("event_order", JSONArray(analysis.eventOrder))
            .put("display_modes", JSONArray(run.recorder.modes.map { "${it.width}x${it.height} @ ${"%.2f".format(it.hz)} Hz" }.distinct()))
            .put("display_mode_changes", JSONArray(analysis.modeChanges))
            .put("actions", JSONArray(run.recorder.actions.map { it.name }))
            .put("errors", JSONArray(analysis.unexpectedErrors))
            .put("summary", JSONObject().apply { analysis.summary.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } })
            .put("cuts", JSONArray(analysis.cuts.map { c ->
                JSONObject()
                    .put("player", c.player).put("from", c.from).put("to", c.to).put("kind", c.kind)
                    .put("reason", c.reason ?: JSONObject.NULL)
                    .put("late_ms", c.lateMs ?: JSONObject.NULL)
                    .put("freeze_extra_ms", c.extraFreezeMs ?: JSONObject.NULL)
                    .put("lost_frames", c.lostAtStart ?: JSONObject.NULL)
                    .put("started_late_ms", c.startedLateMs ?: JSONObject.NULL)
                    .put("ui_stall_ms", c.uiStallMs ?: JSONObject.NULL)
                    .put("excused", c.excused)
            }))
            .put("clips", JSONArray(analysis.clips.map { c ->
                JSONObject()
                    .put("player", c.player).put("asset", c.assetId).put("fps", c.fps)
                    .put("released", c.released)
                    .put("shown", c.shown ?: JSONObject.NULL)
                    .put("not_shown", c.notShown ?: JSONObject.NULL)
                    .put("lost_at_start", c.lostAtStart ?: JSONObject.NULL)
                    .put("skipped_at_start", c.skippedAtStart ?: JSONObject.NULL)
                    .put("stutters", c.stutters ?: JSONObject.NULL)
                    .put("max_gap_ms", c.maxGapMs ?: JSONObject.NULL)
                    .put("on_screen_ms", c.onScreenMs ?: JSONObject.NULL)
                    .put("dropped", c.dropped ?: JSONObject.NULL)
                    .put("skipped", c.skipped ?: JSONObject.NULL)
                    .put("max_consecutive_dropped", c.maxConsecutiveDropped ?: JSONObject.NULL)
            }))
            .put("decoders", JSONArray(run.recorder.decoders.filter { it.opened }.map { "${it.name} (${it.initMs} ms)" }.distinct()))
        File(dir, "${scenario.name}.json").writeText(json.toString(2))
        File(dir, "${scenario.name}.frames.json").writeText(frames(run, analysis).toString())
    }

    /** Every frame, cut and refresh recorded, for looking into a number. Times are nanoseconds. */
    private fun frames(run: ScenarioRunner.Run, analysis: Analysis): JSONObject {
        val r = run.recorder
        val ids = HashMap<String, Int>()
        fun idOf(id: Any?) = id?.toString()?.let { ids.getOrPut(it) { ids.size } } ?: -1
        val starts = r.events.mapNotNull { it.event as? io.screenly.labs.gapless.GaplessEvent.Started }
        starts.forEach { idOf(it.playbackId) }
        return JSONObject()
            .put("clips", JSONArray(starts.map { JSONObject().put("asset", it.asset.id).put("id", idOf(it.playbackId)) }))
            .put("plays", JSONArray(r.plays.map { JSONArray(listOf(it.player, it.assetId, it.dueNs)) }))
            .put("released", JSONArray(analysis.releases.map { JSONArray(listOf(it.player, idOf(it.playbackId), it.ptsUs, it.releaseNs)) }))
            .put("drawn", JSONArray(r.drawn.map { JSONArray(listOf(it.player, it.releaseNs, it.shownNs)) }))
            .put("rendered", JSONArray(r.rendered.map { JSONArray(listOf(it.player, it.releaseNs, it.shownNs)) }))
            .put("cuts", JSONArray(r.cuts.map { JSONArray(listOf(it.player, idOf(it.playbackId), it.kind.name, it.reason ?: "", it.atNs)) }))
            .put("events", JSONArray(r.events.map { JSONArray(listOf(it.event::class.simpleName, it.atNs)) }))
            .put("refreshes", JSONArray(r.refreshes.toList()))
    }

    /** Clears what an earlier run left. */
    fun clear(name: String) {
        File(dir, "$name.json").delete()
        File(dir, "$name.frames.json").delete()
    }

    private fun device(): JSONObject = JSONObject()
        .put("manufacturer", Build.MANUFACTURER)
        .put("model", Build.MODEL)
        .put("device", Build.DEVICE)
        .put("hardware", Build.HARDWARE)
        .put("soc", if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.BOARD)
        .put("sdk", Build.VERSION.SDK_INT)
        .put("release", Build.VERSION.RELEASE)
        .put("video_decoders", JSONArray(
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { !it.isEncoder && it.supportedTypes.any { t -> t.startsWith("video/") } }
                .map { it.name },
        ))
}
