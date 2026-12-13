# Making a change

## What to update with the code

| Change | Also update |
| --- | --- |
| A new option in `GaplessVideoConfig` or `GaplessWebConfig` | its KDoc, the options list in [player](../reference/player.md), whether it applies to running players (`withoutLiveSettings`), the sample app's launch extras if it's worth trying on a device, and [configuration](../signage/configuration.md) if it changes advice |
| A new event, or a field on one | its KDoc, the [`GaplessEvent` reference](../reference/events.md), the sample app's event log, and [events](../signage/events.md). A new subclass of the sealed `GaplessEvent` breaks an exhaustive `when` in every app: say so in the release notes |
| A change in what plays, how, or when | the reference page for it, and the signage guide page that gives advice on it |
| A fix for something seen on a device | a unit test from the device's sequence, a device scenario if none would have caught it, and [traps](../signage/traps.md) if apps could hit it |
| A new sample file | `samples/generate.py`, which writes `samples.json`; never edit the manifest by hand, since the next run of the generator overwrites it |
| A new device scenario | `Scenario.kt`, a `@Test` method in `Scenarios.kt`, and [device scenarios](../device-scenarios.md) |
| A device checked | [tested devices](../devices/README.md), and its page from `run.py --publish` |
| An experiment that ends, kept or not | a section in [experiments](experiments.md) with what was tried, the numbers and the decision |

A change to the default of an option changes behaviour for every app that upgrades, without a compile error. Say so in the release notes.

## Commits and pull requests

- One change per pull request. A fix found while doing something else gets its own.
- The pull request says what changed, why, and what was run on which devices, with the numbers that moved.
- CI runs the unit tests and builds the library and sample app.

## Releases

Versions are calendar versions (`YYYY.0M.SEQ`); see [VERSIONING.md](../../VERSIONING.md). A release is a pull request that sets `VERSION` in `gradle.properties`, then a `v<VERSION>` tag pushed from `master`. The Publish workflow builds and publishes it, and writes the GitHub release. Before tagging, run the device scenarios on at least two devices and a soak on one, and read the generated notes for anything that changes behaviour without a compile error.

## Writing for this repo

Docs and comments are plain and specific: what happens, on what, measured how. Name the device and the number rather than "some devices" or "much faster". Keep details of any one test setup out: device addresses, which devices share a screen, local network layout.
