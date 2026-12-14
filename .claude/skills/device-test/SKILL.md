---
name: device-test
description: Test the gapless library on a real Android device (TV, stick, signage player) and report what was measured. Use when asked to test, check, verify or soak the library or the sample app on a device or on new hardware, to compare devices, to check synced playback between devices, or to add a device to the tested devices list. Covers four kinds of test (quick, normal, soak, sync), a screen recording for visual bugs, what each one measures and how to read the result.
---

# Testing the library on a device

Everything runs from the repo root against a device reachable over adb. The scripts live in `samples/check/` and `samples/soak/`, and the launch extras and playlists they use are described in `samples/README.md`.

## Before any test

1. Find the device: `adb devices`. For a device on the network, `adb connect <ip>:5555` first. A device listed as `unauthorized` needs the prompt on its screen accepted by the person; ask them.
2. With more than one device attached, set `ANDROID_SERIAL` for every command.
3. Ask which test the person wants if they didn't say. Default to quick.
4. Tell the person what will happen on the screen and for how long. The sound scenario in the normal test plays audio.

Don't run two tests on one device at once, and don't start a test on a device another session is using.

## Which test

Start with the device scenarios (see `docs/device-scenarios.md`). They play every mode (two decoders or one reused, TextureView and SurfaceView, hard cuts, triggered cuts, two players, 4K, sound, config changes, broken files), measure every cut and clip frame by frame, and compare the numbers with the device's saved baseline. Run the quick set after any change to the library, all of them before a release and on any new device. Save a baseline (`--save-baseline`) on a device that has none, once a run on a known good commit passes. Baselines stay on this computer and are never committed. When a device passes everything for the first time, offer to publish its page (`--publish`, written to `docs/devices/`) and add it to `docs/devices/README.md`; don't publish unasked.

The on-device tests in `library/src/androidTest` (`docs/device-tests.md`) are a two-minute pass or fail on whether clips start, end and survive a rebuild, with no numbers.

| Test | Time | Answers | Command |
| --- | --- | --- | --- |
| Scenarios, quick | 4 min | Do seamless cuts, images and pages between videos, a reused decoder and 4K still work, and as well as before? | `devicetest/run.py --quick` |
| Scenarios | 40 min | The same for every mode, recovery from the background, recreation and low memory, with frame-level numbers against the baseline | `devicetest/run.py` |
| Quick | 6 min | Does the library play on this device at all, on textures and on surfaces? | `samples/check/check.sh quick` |
| Normal | 30 min | Does every mode work: sound, a cut a second, two players, a decoder limit, layout changes? | `samples/check/check.sh normal` |
| Soak | 8 to 24 h | Does it hold up: leaks, restarts, kills, errors that only show after hours? | `samples/soak/soak.sh 8` |
| Sync | 2 min a run | How far apart are two devices playing one playlist in step? | `samples/check/sync.sh <leader> <follower>` |
| Recording | 30 s | What does a cut look like, frame by frame? | `samples/check/record.sh` |

The `check.sh` tiers came before the scenarios and measure from the log, cut by cut. Run its quick tier after a change to the video engine or on a device nobody has tried. Run normal before a release and before adding a device to the tested devices list. Run a soak on the mode the device will ship with, after normal passes. Sync and the recording are for their own questions and are never part of a routine check.

Long runs go in the background (`run_in_background`); don't poll them. The check prints one line as each scenario starts.

## Quick and normal

`check.sh` builds and installs the sample app (`CHECK_SKIP_INSTALL=1` skips that), plays each scenario and writes `check-<tier>-<date>/report.md`. It exits with 1 if a scenario failed.

Scenarios in the quick test:

- `texture`: the soak playlist on TextureViews, the default
- `surface`: the same on SurfaceViews (`--ez surface true`)

The normal test runs those two for longer and adds:

- `sound`: the audio playlist with sound on, which changes audio codec and sample rate at every cut
- `fast-cuts` and `fast-cuts-surface`: one-second clips back to back
- `players`: two players side by side, each with its own controller and schedule (`--ei players 2`)
- `players-surface`: two players on SurfaceViews sharing two decoders (`--ei decoders 2`)
- `layouts`: six whole-screen layouts on two stacked players, switched every 3 seconds

The soak playlist is a two-minute loop of every codec, frame rate and image type, a web page, one-second clips and three broken assets. Errors on the broken assets are expected and aren't counted.

### Reading the report

A scenario fails on anything that means the library didn't play what it was given: a crash, an ANR, the app killed or restarted, an error on a working asset, a stalled clip, nothing started. Open that scenario's `summary.md`, then its `logcat.txt`, and find the cause before reporting.

A warning is something the device may simply not manage. Report it, and say what it means for someone shipping on that device:

- No decoder for an asset: the chip can't decode that codec at that size (AV1 is the usual one). The hardware decides this, and the library reports the clip and moves on. Say which codecs the device lacks.
- Hard cuts: the device can't run two video decoders at once, so each cut between videos shows the last frame for a moment while the next clip's decoder opens. Common on low-end TVs.
- Late cuts: the 95th percentile hold is over 500 ms. Check whether it comes with hard cuts.
- Clips over the decoder limit, or a staged clip losing its decoder to the other player: expected with two players on a device with few decoders. `--ei decoders N` should match what the device has.
- The hardware video plane closed (MediaTek TVs, SurfaceView only): each close can be a black blink. See `docs/surfaceview-cuts.md`, and make a recording.
- Killed for low memory counts as a failure, but check free memory in `summary.md` first: on a device with under 1 GB the cause may be the scenario, not a leak. Two players with web pages is the heaviest.

The hold at a cut is how long after a clip's scheduled end the next asset began. Compare `texture` with `surface` on the same device: that difference is what tells an integrator which video path to use.

A pass means the logs are clean. It doesn't mean the picture is right: a stale frame, a wrong size or a blink leaves no trace in the log. If the person can see the screen, ask them to watch a few cuts, or make a recording.

## Soak

```bash
ANDROID_SERIAL=<device> samples/soak/soak.sh 8
```

Arguments are hours and the seconds between samples (default 24 and 300). `SOAK_PLAYLIST` and `SOAK_EXTRAS` pick the mode, with the same values as the scenarios in `check.sh`. `SOAK_EXTRAS` replaces the default `--ef volume 0`, so repeat it to stay muted. The computer has to stay awake and on the device's network for the whole run; the script keeps a Mac awake.

It writes `soak-<date>/summary.md`. In a long run look at:

- restarts, crashes, ANRs and low-memory kills: all should be 0
- the trend per hour of player memory, native heap, threads and open files: a steady climb over hours is a leak, a climb that flattens after the first hour isn't
- the trend of the hardware codec process and the WebView renderer, which leak outside the app's own process
- hold at video cuts, 99th percentile and worst: these show the rare bad cut that a short run misses
- errors the engine retried: the count should stay flat per hour, and one asset collecting most of them points at that codec on this device

## Sync

```bash
samples/check/sync.sh <leader serial> <follower serial> 90 --es playlist mixed --ef volume 0
```

Both devices play the same playlist against a shared clock. The script prints, for every kind of asset, how late each device was against the schedule and how far apart the two were, and writes the logs into `sync-<date>/`. Run it once muted on TextureViews as the baseline, then change one thing at a time: `--ef volume 1`, `--ez surface true`, `--ei players 2`.

Reference figures from a TCL TV (MediaTek, Android 14, 2 decoders) leading a Fire TV Stick 4K, on six-second clips:

| Mode | Pictures apart, median | 95th percentile |
| --- | --- | --- |
| TextureView, muted | 4 ms | 19 ms |
| TextureView, sound | 58 ms | 113 ms |
| SurfaceView, muted | 27 ms | 107 ms |
| SurfaceView, sound | 168 ms | 206 ms |

Clips with sound start 150 to 365 ms late and catch up at 5% speed at most, so they stay behind for most of a short clip. That is known. With two players, pass `--ei decoders N` for the device's real decoder count, or every cut to a video becomes a hard cut that starts late and then seeks.

## Recording a cut

```bash
samples/check/record.sh 30
```

Records the screen of an app that is already playing and writes one strip of twelve frames per cut. Read the strips with the Read tool and look for a black frame, the previous clip's frame at the new clip's size, or a frame filling the whole player when the clip shouldn't. It then scans every frame for green or black and lists the times of any it finds; a decoder can show a frame of bright green at a cut on some chips. Scene detection misses cuts between clips that look alike, but the scan covers every frame. To check hard cuts, launch with `--ei decoders 1`.

Launch the app in the mode under test first, with `--ez clock true` so each frame shows the time.

Traps:

- Recording loads the device. A Fire TV Stick 4K kills the app while recording, and the script warns when the player process changed. A TV with more headroom records fine at the script's 640x360.
- Don't try timed screenshots instead. `screencap` takes about 0.7 s and lands 1.5 to 2.7 s late, so it misses every cut.

## Device traps

- Some devices have a small log buffer (4 MiB on an Allwinner H616 box) that vendor services fill, and Android prunes the chattiest apps, the player included. A soak report then shows long holds and more Ended than Started lines. `soak.sh` and `sync.sh` raise the buffer to 16 MiB with `adb logcat -G 16M`, which lasts until a reboot; the soak report warns when the log has silences and leaves cuts across them out. `adb logcat -S` shows what was pruned.
- Some devices drop debug logs. The scripts set `log.tag.GaplessPlayer` and `log.tag.GaplessVideo` to `VERBOSE` on each run. The setting is lost on reboot, so a device that reboots mid-soak logs less afterwards.
- The device's shell does 32-bit arithmetic. Do the maths on the computer, not in `adb shell`.
- `PlayerActivity` is single-instance: a new playlist or extra only takes effect with `am start -S`.
- A network adb connection drops when the device sleeps or changes network. `soak.sh` reconnects; the other scripts don't.
- The app plays the two 4K clips only if the display has a mode above 1920x1080. `--ez uhd false` leaves them out and `--ez uhd true` keeps them.

## Reporting

Give the person the verdict first, then the report's table, then each failure and warning with its cause. Name what wasn't checked: the picture, if nobody watched or recorded it, and any tier that didn't run.

If a failure looks like a library bug, say which scenario shows it and give the one command that reproduces it (the playlist and extras are in the report). Don't fix it as part of the test unless asked.

For a device that passed, offer to add it to `docs/devices/README.md`: publish its page with `devicetest/run.py --publish`, then write its section there (what works and how, a config to start from, known issues) and its row in the table. Don't add it unasked, and keep details of the test setup (addresses, other devices on the same TV) out of it.
