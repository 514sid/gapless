# Developing gapless

These pages are for people, and AI agents, working on the library itself. If you're building a signage app on top of it, read [docs/signage](../signage/README.md) instead.

- [Principles](principles.md): what belongs in the library and what doesn't, and how to keep it that way.
- [How it's built](architecture.md): the controller and player, the shared decoders, and the video, image and web engines, with the threads they run on.
- [Testing a change](testing.md): unit tests, the device scenarios, soaks and screen recordings, and which to run when.
- [Making a change](changes.md): what to update alongside the code, from public API to docs, and how releases go out.
- [Experiments](experiments.md): what has been tried, what was measured, and what went in or was dropped. Check it before trying an idea, and add to it when an experiment ends.

## The short version

- The library makes sure what it's asked to play plays, and reports what happened. Policy goes to the app.
- Most bugs are in the video engine, `internal/video/DualVideoStateMachine.kt`, and most of them only show on a device. A unit test can prove the logic. Only a device run proves the behaviour.
- `./gradlew :library:testDebugUnitTest` before every commit; the device scenarios before every change to playback.
- A change in behaviour updates the README, and the signage guide if it changes advice.
