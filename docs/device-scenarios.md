# Device scenarios

The `devicetest` module plays every way the library can be used, on a real device, and measures each one frame by frame. Run it after a change to see whether playback got worse, and on a new device to see how well it plays there.

Each scenario is a playlist, a player config, a way of cutting, and sometimes something done to the app while it plays: two decoders or one, TextureView or SurfaceView, cuts at a clip's end or part way through or at a set start time, one player or two, the app sent to the background or recreated. A scenario fails when playback broke. How well it played goes into numbers, which `devicetest/run.py` compares with the numbers saved for that device the last time.

## Running

```bash
ANDROID_SERIAL=<device serial> devicetest/run.py
```

That builds and installs the scenario app, plays every scenario in turn on the device's screen (about 40 minutes), and writes `devicetest-results/<device>-<time>/` with `report.md` and two JSON files per scenario. Other ways to run it:

| Command | Runs |
| --- | --- |
| `devicetest/run.py --quick` | five scenarios, about 4 minutes: seamless cuts on both video paths, images and a page between videos, one decoder reused, and 1080p and 4K in turn |
| `devicetest/run.py --repeat 3` | everything three times, comparing the median of each number; use it to save a baseline |
| `devicetest/run.py --only same_texture,fast_surface` | the scenarios named |
| `devicetest/run.py --save-baseline` | everything, then keeps the scenarios that passed as the device's baseline on this computer |
| `devicetest/run.py --publish` | everything, then writes the device's page in `docs/devices/` |
| `devicetest/run.py --skip-build` | reinstalls the APKs already built |
| `devicetest/run.py --report <folder>` | rebuilds the report from an earlier run's folder, with no device; add `--save-baseline` or `--publish` to do those from it |

The script uses `adb` as it is set up, so `ANDROID_SERIAL` and `ANDROID_ADB_SERVER_PORT` work as usual. It exits with 1 when a scenario failed and 3 when every scenario passed but a number got worse than the device's baseline.

The scenarios also run as ordinary instrumented tests (`./gradlew :devicetest:connectedDebugAndroidTest`), which gives pass or fail but no report.

## The scenarios

### Ways of cutting

| Scenario | Plays | Cuts between videos must be |
| --- | --- | --- |
| `same_texture`, `same_surface` | one 1080p30 H.264 file, seven times | seamless |
| `mixed_texture`, `mixed_surface` | a different codec, frame rate or size at every cut | seamless |
| `high_fps_texture`, `high_fps_surface` | 60 fps H.264, HEVC and VP9, 50 fps H.264, and one 120 fps clip | seamless. Every clip has to play at its own speed and show at least 75% of the frames the display can show of it. The 120 fps clip may be refused instead, if no decoder declares it. |
| `fast_texture`, `fast_surface` | one-second clips back to back | seamless |
| `content_texture`, `content_surface` | images and a page between videos | |
| `app_content_texture`, `app_content_surface` | a clock drawn in Compose (`GaplessAsset.Content`) between videos, a page and an image | start each cut to the clock within 250 ms of when it was due |
| `sound_texture`, `sound_surface` | clips with their sound on | |
| `unstaged_texture` | each clip played with nothing staged, loading at the cut | |
| `short_cut_texture` | clips given a `durationMs` of 3 s, half their file | seamless |
| `synced_texture`, `synced_reuse_texture`, `synced_surface`, `synced_mixed_surface` | each clip played when due, with that time as its start, as screens in step do | seamless, or queued or by seek with `reuseDecoder` |
| `trigger_texture`, `trigger_surface`, `trigger_reuse_texture` | cuts at 40% of each clip, as a button would | seamless, or by seek with `reuseDecoder` |

### Decoders

| Scenario | Plays | Cuts between videos must be |
| --- | --- | --- |
| `reuse_same_texture`, `reuse_same_surface`, `reuse_fast_texture` | `reuseDecoder` | queued or by seek |
| `reuse_mixed_texture` | `reuseDecoder` with clips that can't share a decoder | |
| `reuse_hard_cuts_texture` | `reuseDecoder` and `maxVideoDecoders = 1` | queued or by seek |
| `one_decoder_texture`, `one_decoder_surface` | `maxVideoDecoders = 1` | hard |
| `one_decoder_images_texture` | `maxVideoDecoders = 1` with images between videos | seamless after an image |
| `uhd_texture`, `uhd_surface` | 4K H.264 and HEVC | |
| `uhd_unsized_texture` | the same, with the assets not giving the clips' size | |
| `uhd_mixed_texture` | 1080p and 4K in turn | |
| `uhd_shapes_texture`, `uhd_shapes_surface` | 4K in other shapes (4096x2160, 2160x3840 portrait, 3840x1600) between 1080p clips and back to back. Each has to show, or be refused cleanly where its decoder doesn't declare it, and the clips after it play | |
| `beyond_caps_texture` | an 8K clip no decoder declares it can play, which must be refused | |
| `beyond_caps_tried_texture` | the same with `playBeyondDecoderCapabilities`, which tries it. Runs only with `--risky`: a decoder pushed past what it declares can stay broken until a reboot, and spoil every scenario after it. Run it on its own: `run.py --risky --only beyond_caps_tried_texture` | |

### Several players and layouts

| Scenario | Plays | Must |
| --- | --- | --- |
| `players_texture`, `players_surface` | two players side by side, each with its own controller and clips | |
| `page_video_under_texture` | a page playing its own video, with an image above part of it in a second player stacked over it; screenshots every 800 ms | keep the image unchanged in every screenshot while the page's video moves: a page that hands its video to the hardware video plane can draw over the players above it |
| `players_budget_texture`, `players_budget_surface` | the same, sharing a `GaplessDecoders` with `maxVideoDecoders = 2` | |
| `players_reject_texture` | two players sharing one decoder | refuse the second player's clips with `DecoderLimitReached` |
| `strip_texture`, `strip_surface` | video above a strip of pages and images in a second player | |
| `rotated` | a player turned 90 degrees, asked for SurfaceViews | play on TextureViews |
| `layouts_texture` | four whole-screen layouts on two players changed together: what changes is staged with `prepareNext` and played with the same start time, and a player empty in the next layout is stopped then | keep the clip that stays in a layout playing, not restart it |

### Things done while playing

| Scenario | Does | Must |
| --- | --- | --- |
| `config_change_texture`, `config_change_surface` | a setting changed in place, then one that rebuilds the players | keep playing |
| `background_texture`, `background_surface` | sends the app to the background for 5 s | play again within 3 s of coming back |
| `recreate_texture` | recreates the activity twice, as a configuration change does | play again within 3 s |
| `trim_memory_texture` | tells the app memory is critically low, twice | keep playing |
| `broken_texture` | three broken files between good ones | get past them |
| `broken_pages_texture` | a page whose renderer crashes and one that hangs | get past them |
| `audio_only_texture` | an M4A and an MP3 with no video track, given as videos | play both over the player's background, report each started, and play the clips after them |
| `animated_texture` | animated GIF and WebP, 4 loops | complete a GIF set to play 3 times on every loop, miss no preload, start no later than on the first loop |
| `images_texture` | every image type back to back, twice | |
| `pages_texture` | pages back to back, starting with one | |
| `page_sound_texture` | a page that beeps, then a clip with no sound and an image | go quiet within half a second of the page leaving the screen |
| `players_pages_texture` | pages, images and video on both of two players | |

A scenario whose clips no decoder on the device declares it can play is skipped, not failed: the 4K ones on a 1080p chip, for example.

The media is the sample app's, from `app/src/main/assets/samples`.

## When a scenario fails

It fails when:

- an asset never started, or didn't start within 8 s of being due
- a file that should play gave an error
- a cut between videos was made a way the tables above don't allow
- the screen never showed a frame of a clip
- the controller's events for a playback came out of order: two `Started`, an `Ended` or `Completed` with no `Started` before it, or two of an end
- a video decoder was still open a second after the player closed
- a check of the scenario's own failed, as in the Must columns

The report lists each one under Failures. Cuts due while the app was in the background or being recreated, and the 3 s after, aren't timed or counted.

A scenario can be marked with a known bug's issue number (`knownIssue`). It then passes while it fails, and fails once it passes, so whoever fixes the bug takes the mark off and the scenario becomes an ordinary test.

## What is measured

The library reports, through `GaplessDiagnostics`, every frame the decoder sends to the screen, every cut and how it was made, and the decoder's frame counts. The scenario app adds the screen's side:

- On TextureViews, it reads the view on screen at every refresh and records each new frame it drew.
- On SurfaceViews, it uses the codec's reports of when the display showed each frame. Some devices don't send them. The report's frames column says which source each scenario had: `drawn`, `codec`, or `none`, when only event timings could be measured.

From those, for every cut and clip:

| Number | Means |
| --- | --- |
| late | from the cut being due to the new clip's first frame on screen. On TextureViews this includes one refresh, since a draw is seen at the refresh after it. |
| freeze | how long the last frame before a cut stayed up beyond its own duration. 0 is a perfect cut. |
| lost | frames of the new clip sent to the screen before the first one shown. 0 means the clip starts on its first frame. |
| skipped | frames of the new clip that never showed in its first half second, after the first one did |
| stutters/min | times a frame stayed up longer than one and a half of its clip's frame durations, per minute of video, leaving out each clip's first half second |
| unshown/min | frames sent to the screen that never showed, per minute of video, leaving out each clip's first half second |
| drop run max | the most frames in a row missing from the screen in any clip, its start included, beyond those the display had no refresh for |
| bursts/min | times 3 or more frames in a row went missing, per minute of video: a hitch someone watching would see, which scattered single frames aren't |
| fps shortfall | at the worst clip, the share of the frames the display could have shown of it that it didn't: 0 when a 60 fps clip shows 60 frames a second on a 60 Hz display |

A clip with more frames a second than the display has refreshes, such as 60 fps on a 30 Hz mode or 120 fps on 60 Hz, can't show them all. The decoder may already skip some of them; of the frames it released, those the display had no refresh for aren't counted as unshown or skipped. A frame changes only at a refresh, so 50 fps on 60 Hz holds each frame for one or two refreshes: a stutter is a frame held at least half a refresh longer than its clip's natural hold.
| dropped/min | frames the decoder dropped for arriving late, per minute of video |
| UI stall | the longest the app's main thread went without a refresh within half a second of a cut, 95th percentile over the cuts. Whole-run jank isn't used: on SurfaceViews the window barely draws, so it says nothing about the video. |

The JSON files also have the decoders that opened, the display's modes and any change of mode while playing, and what was done to the app and when.

`report.md` shows those for every scenario. A number the device couldn't measure is shown as a dash and listed under Not measured, never counted as a pass. A display mode change while playing is listed under Notes, since a blank screen then is the display's, not the library's. Each scenario's JSON file has the summary, every cut and every clip; the `.frames.json` file has every frame, cut and refresh recorded, in nanoseconds, for looking into one number.

## Baselines

A baseline is the summary numbers of a run you keep to compare later runs with. Baselines stay on the computer that made them, in `devicetest/baselines/` (git-ignored) or the folder in `GAPLESS_BASELINES`, because they hold one bench's numbers: its devices, their firmware and settings, and its network. Each is named after the device's model, Android version and a short hash of its firmware build, so a system update starts a new one. `--label tv2` adds a name, to keep two units of one model apart.

A later run is compared with its baseline, and a number counts as worse only beyond a margin: the largest of a quarter of the baseline, a fixed amount (17 ms for a median time, 34 ms for a 95th percentile or a maximum, one frame, three per minute), and three times how far that number spread between the baseline's rounds. Timings on a TV vary by a frame or so between runs, and some numbers vary far more.

Save a baseline from a run of three rounds or more (`--repeat 3 --save-baseline`) on a known good commit, on a device left alone while it ran, so that it records each number's spread. Save again after a change that is meant to make a number move.

## Device pages

`--publish` writes a page for the device into `docs/devices/<model>.md`, with what it has, which scenarios it passed and its numbers for each, and the same numbers in `<model>.json`. Commit those, and add the device to [docs/devices/README.md](devices/README.md), with what works, a config to start from and the known issues. Publish when a device is first qualified and at a release, not after every run.

A run on a device with no baseline on that computer is compared with its model's published numbers instead. That comparison is a guide: another unit, firmware or display can differ, so a worse number there is reported but doesn't fail the run.

## Adding a scenario

Add it to `Scenario.all` in `devicetest/src/androidTest/.../Scenario.kt`, and a test method of the same name to `Scenarios.kt`, marked `@Quick` if it belongs in the quick run. A scenario is a list of assets per player (`Media.asset(name, n)`) or a list of layouts, a `GaplessVideoConfig`, and optionally:

- how far through each clip the next is played, or start times as synced screens give
- actions at set times: a config change, the background, a recreation, low memory
- the ways its cuts must go, and a check of its own on the analysis
- the samples it needs a decoder for, and the ones meant to fail
- decoder limits (`maxVideoDecoders`, `maxLargeVideoDecoders`), which all its players share through one `GaplessDecoders`
- a known bug's issue number

## Traps

- The run plays on the device's screen for its whole length. Leave the device alone: a remote press, a notification or another app changes the numbers.
- Timings depend on the display's refresh rate, which the report gives. Some devices switch rate for video on SurfaceViews.
- On a device that sends no codec reports, SurfaceView scenarios have no frame numbers. Their cuts are still timed from the events.
- On some devices (the Fire TV Stick 4K and Xiaomi TV Stick 4K), the last 10 or so frames a SurfaceView shows before a hard cut are never reported, because the decoder is released first. They do reach the screen: the display shows a new frame every 33 ms up to the cut. Each clip's numbers stop at its last reported frame, so these frames count nowhere.
- On TextureViews, a frame is seen by reading the view at each refresh of the app's window, so two frames drawn between two refreshes would count as one shown and one unshown. At 60 Hz with clips of 30 fps or less that is rare: on a TCL TV it happened in 4 of 2,800 refreshes. A 60 fps clip on a 60 Hz display is where it can show.
- The per-minute numbers come from short runs, a few tenths of a minute of video each, so a handful of frames moves them a lot. Compare a number with its own baseline, from as many rounds as you can spare.
