# Testing a change

There are five kinds of test, from seconds on the computer to a day on a device. A change to playback needs at least the first and third.

| Test | Runs | Takes | Catches |
| --- | --- | --- | --- |
| Unit tests | on the computer | about a minute | logic: what the engine does for each event, in order |
| On-device tests | on a device | about two minutes | whether real decoders, surfaces and WebViews start and finish |
| Device scenarios | on a device | 2 to 40 minutes | how well it plays: cut timing, frames lost, stutters, decoders left open |
| Soak | on a device | 8 to 24 hours | leaks, restarts, faults that take hours |
| Screen recording | on a device | 30 seconds | what a cut looks like: black, green or stale frames |

## Unit tests

```bash
./gradlew :library:testDebugUnitTest
```

CI runs them on every pull request, with a build of the library and sample app. They use Robolectric, and the video engine tests (`DualVideoStateMachineTest`) drive the engine with scripted players instead of ExoPlayer. A `FakePlayer` stands for each slot's player, and the test makes it report events in the order a device would:

- `decoderOpened()`
- `ready()`
- `firstFrame()`
- `releaseFrame()`
- errors

`idle(ms)` moves the main looper's clock, which runs the engine's timers: the first-frame watch, the stall watchdog, and retries.

Write the test from what a device did, not from the code. When a device log shows a sequence that broke the engine, script that sequence. A test that passes on the old code isn't testing the fix: check that it fails when the fix is reverted.

## On-device tests

```bash
ANDROID_SERIAL=<device> ./gradlew :library:connectedDebugAndroidTest
```

These play real media through the device's own decoders and fail on a missing event or any error. See [on-device tests](../device-tests.md).

## Device scenarios

```bash
ANDROID_SERIAL=<device> python3 devicetest/run.py
```

These play every mode (seamless, hard cuts, decoder reuse, triggers, several players, layouts, rebuilds, broken files) and measure each cut and clip. Then they compare the numbers with a baseline from an earlier run on that device. `--only` picks scenarios, and `--quick` a short set. Each scenario needs a `@Test` method in `Scenarios.kt`, or the runner won't find it.

Run them on at least one device before merging a change to playback, and compare with a run from before the change. A number that got worse beyond its margin is a regression, even if every scenario passed. See [device scenarios](../device-scenarios.md) for what each number means.

Test one device at a time per screen. A stick plugged into a TV that is also under test can take the TV's input over HDMI-CEC, and the TV's own numbers are then meaningless.

## Soak and recordings

`samples/soak/soak.sh` runs the sample app for hours and samples memory, threads, open files and the codec and WebView processes. Run one before a release, and after a change that could leak.

`samples/check/record.sh` records the screen and checks every frame for green or black. Logs can't see a wrong picture, so record after a change to how cuts are drawn.

`samples/check/device-report.sh` gathers a device's model, memory, display modes, decoders with what each declares, WebView version and logs into one archive. It's what [reporting a problem](../signage/reporting-issues.md) asks app developers to send, and the quickest way to see what a new device has.

The `device-test` skill in `.claude/skills/` says which of these to run for a given question, and how to read the results.

## Which devices

Weak devices find bugs that strong ones hide. A TV with two decoders and 1 GB of memory finds decoder and memory faults, and a stick with four decoders shows what the engine does when nothing is short. [Tested devices](../devices/README.md) lists what has been checked.
