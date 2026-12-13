package io.screenly.labs.gapless.devicetest

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.fail
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Every playback scenario, played and measured on the device. A test fails when playback broke:
 * an asset that never started, an error on a file that should play, a cut made the wrong way, a
 * clip that never reached the screen, events out of order, or a decoder left open. How well it
 * played, the numbers, goes to the results that devicetest/run.py compares with the device's
 * baseline.
 *
 * One test per scenario in [Scenario.all], in the same order; keep the two in step.
 */
@RunWith(AndroidJUnit4::class)
class Scenarios {
    @Quick
    @Test fun same_texture() = check("same_texture")

    @Quick
    @Test fun same_surface() = check("same_surface")

    @Test fun mixed_texture() = check("mixed_texture")

    @Test fun mixed_surface() = check("mixed_surface")

    @Test fun high_fps_texture() = check("high_fps_texture")

    @Test fun high_fps_surface() = check("high_fps_surface")

    @Test fun fast_texture() = check("fast_texture")

    @Test fun fast_surface() = check("fast_surface")

    @Quick
    @Test fun content_texture() = check("content_texture")

    @Test fun content_surface() = check("content_surface")

    @Test fun sound_texture() = check("sound_texture")

    @Test fun sound_surface() = check("sound_surface")

    @Test fun unstaged_texture() = check("unstaged_texture")

    @Test fun short_cut_texture() = check("short_cut_texture")

    @Test fun synced_texture() = check("synced_texture")

    @Test fun synced_surface() = check("synced_surface")

    @Test fun synced_mixed_surface() = check("synced_mixed_surface")

    @Test fun synced_reuse_texture() = check("synced_reuse_texture")

    @Quick
    @Test fun reuse_same_texture() = check("reuse_same_texture")

    @Test fun reuse_same_surface() = check("reuse_same_surface")

    @Test fun reuse_fast_texture() = check("reuse_fast_texture")

    @Test fun reuse_mixed_texture() = check("reuse_mixed_texture")

    @Test fun reuse_hard_cuts_texture() = check("reuse_hard_cuts_texture")

    @Test fun trigger_texture() = check("trigger_texture")

    @Test fun trigger_surface() = check("trigger_surface")

    @Test fun trigger_reuse_texture() = check("trigger_reuse_texture")

    @Test fun one_decoder_texture() = check("one_decoder_texture")

    @Test fun one_decoder_surface() = check("one_decoder_surface")

    @Test fun one_decoder_images_texture() = check("one_decoder_images_texture")

    @Test fun hard_cuts_texture() = check("hard_cuts_texture")

    @Test fun hard_cuts_surface() = check("hard_cuts_surface")

    @Test fun layers_texture() = check("layers_texture")

    @Test fun layers_surface() = check("layers_surface")

    @Test fun page_video_under_texture() = check("page_video_under_texture")

    @Test fun layers_budget_texture() = check("layers_budget_texture")

    @Test fun layers_budget_surface() = check("layers_budget_surface")

    @Test fun layers_reject_texture() = check("layers_reject_texture")

    @Test fun strip_texture() = check("strip_texture")

    @Test fun strip_surface() = check("strip_surface")

    @Test fun rotated() = check("rotated")

    @Test fun app_content_texture() = check("app_content_texture")

    @Test fun app_content_surface() = check("app_content_surface")

    @Test fun layouts_texture() = check("layouts_texture")

    @Test fun uhd_texture() = check("uhd_texture")

    @Test fun uhd_surface() = check("uhd_surface")

    @Test fun uhd_unsized_texture() = check("uhd_unsized_texture")

    @Quick
    @Test fun uhd_mixed_texture() = check("uhd_mixed_texture")

    @Test fun uhd_shapes_texture() = check("uhd_shapes_texture")

    @Test fun uhd_shapes_surface() = check("uhd_shapes_surface")

    @Test fun beyond_caps_texture() = check("beyond_caps_texture")

    @Test fun beyond_caps_tried_texture() = check("beyond_caps_tried_texture")

    @Test fun config_change_texture() = check("config_change_texture")

    @Test fun config_change_surface() = check("config_change_surface")

    @Test fun background_texture() = check("background_texture")

    @Test fun background_surface() = check("background_surface")

    @Test fun recreate_texture() = check("recreate_texture")

    @Test fun trim_memory_texture() = check("trim_memory_texture")

    @Test fun animated_texture() = check("animated_texture")

    @Test fun images_texture() = check("images_texture")

    @Test fun pages_texture() = check("pages_texture")

    @Test fun page_sound_texture() = check("page_sound_texture")

    @Test fun layers_pages_texture() = check("layers_pages_texture")

    @Test fun audio_only_texture() = check("audio_only_texture")

    @Test fun broken_texture() = check("broken_texture")

    @Test fun broken_pages_texture() = check("broken_pages_texture")

    private fun check(name: String) {
        val scenario = Scenario.all.getValue(name)
        Results.clear(name)
        assumeTrue(
            "can leave the decoders broken until a reboot: run it on its own with --risky",
            !scenario.risky || InstrumentationRegistry.getArguments().getString("risky") == "true",
        )
        val missing = scenario.needs.filterNot(Media::canDecode)
        assumeTrue("no decoder declares it can play $missing", missing.isEmpty())

        val run = ScenarioRunner(scenario).run()
        val analysis = Analysis(scenario, run)
        val failures = run.problems +
            analysis.unexpectedErrors.map { "error: $it" } +
            analysis.wrongCuts.map { "wrong cut: $it" } +
            analysis.unseenClips.map { "never on screen: $it" } +
            analysis.eventOrder.map { "events: $it" } +
            (if (run.decodersLeftOpen > 0) listOf("${run.decodersLeftOpen} decoders left open after the player closed") else emptyList()) +
            scenario.check(analysis)
        Results.write(scenario, run, analysis, failures)
        val issue = scenario.knownIssue
        when {
            issue == null -> if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
            // A known bug: expected to fail until it's fixed, then the mark comes off.
            failures.isEmpty() -> fail("#$issue looks fixed: this scenario no longer fails, so take its knownIssue off")
        }
    }
}
