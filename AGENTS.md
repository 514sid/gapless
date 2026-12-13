# Notes for AI agents

Gapless is an Android library (Kotlin, Jetpack Compose, Media3 ExoPlayer) for playing video, images and web pages back to back with no gap, for digital signage. `library/` is the library, `app/` the sample app, `devicetest/` the device scenarios, `samples/` the sample media and test scripts.

There are two guides, for two kinds of work.

## Building a signage app on the library

Read [docs/signage](docs/signage/README.md). It covers what the library does and what the app has to do, how to choose a configuration for a device, how to prepare content, how to react to events, keeping a player alive on a device, and the traps found on real hardware. [docs/reference](docs/reference/README.md) is the API reference; the README is a features overview. [docs/devices](docs/devices/README.md) has what works on each device tested.

## Working on the library

Read [docs/development](docs/development/README.md): the principles that decide what belongs in the library, how the engines are built, how to test a change on the computer and on devices, and what to update alongside the code. Before trying a performance idea, check [experiments](docs/development/experiments.md): it may already have been measured. When an experiment ends, record it there, kept or dropped.

The rule that matters most: the library is infrastructure for signage players, not a player. It plays what it's asked to and reports what happened through `GaplessEvent`. Choices that depend on the content, the customer or the device fleet belong in the app. A new automatic decision in the library is usually better as an event or option the app acts on.

When looking into a problem on a device, start from `samples/check/device-report.sh` (see [reporting a problem](docs/signage/reporting-issues.md)): it has the device's decoders, memory, display and logs in one place.

Before committing:

- `./gradlew :library:testDebugUnitTest`
- `./gradlew :app:assembleDebug :devicetest:assembleDebug :devicetest:assembleDebugAndroidTest` for changes to the sample or scenario apps
- `devicetest/run.py` on a device for any change to playback

Keep both guides current. A change that alters behaviour updates the API reference in `docs/reference`, the README's features list if it adds or removes a feature, and the signage guide too if it changes advice for app developers. Keep details of any one test setup out of the repo: device addresses, which devices share a TV, local network layout.
