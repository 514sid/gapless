# Gapless

An Android library for playing video, images, web pages and other content back to back with no black frame between them, for digital signage, kiosks and any screen that must never show a gap. It's built on Jetpack Compose and Media3 ExoPlayer.

The library is infrastructure for signage players, not a player. Your app decides what plays and when; gapless loads the next asset behind the one on screen, cuts to it with no gap, and reports what happened through events.

Gapless was created by [514sid](https://github.com/514sid), who wrote and maintained it as `io.github.514sid:gapless` before it moved to Screenly Labs. See [Credits](#credits).

## Features

Playback

- Cuts with no gap: the next asset is loaded and waiting, paused on its first frame, before the current one ends. Video, images and pages each keep two slots and swap them in one UI frame.
- Mixed content in one playlist: video (MP4, WebM, HLS, DASH, RTSP), images, web pages, the app's own Compose UI, and a TV's HDMI inputs.
- TextureView or SurfaceView for video, with hard cuts on devices that can't open a second decoder, and a mode that reuses one decoder across clips encoded alike.
- Rotation by 90, 180 or 270 degrees without changing the composable's layout bounds.
- Background audio on a channel of its own, gapless from track to track, with each track's tags and cover art.

Layouts

- Several players on screen at once, laid out with Compose and stacked or side by side, such as a video with a ticker under it or a clock in a corner. Each asset can be placed anywhere in its player.
- Whole-layout changes with every player cut at the same moment.
- See-through web pages and images over video, for lower thirds and overlays.
- Decoder limits shared by every player on the screen, so a device with two decoders isn't asked for three.

In step and on time

- Cuts at a time on a clock the app shares between screens, for video walls and screens side by side, with clips kept on that timeline as they play.
- Timed layout changes, and a video's own timeline that it keeps wherever it plays.
- Resuming a long clip at its position after the app restarts.

Reliability

- A bad asset or a flaky device costs one asset, not the app: network and decoder errors are retried, a stalled clip is restarted, and a hung web renderer is replaced.
- Events for everything the app might act on: started, ended, completed, ready, errors, recoveries, and when the player falls back to hard cuts.
- Tested on real signage hardware, with on-device scenarios that measure every cut frame by frame.

## Installation

```kotlin
dependencies {
    implementation("io.screenly.labs:gapless:2026.12.0")
}
```

The library was published as `io.github.514sid:gapless` up to 0.2.0. [Installation](docs/reference/installation.md) has the upgrade notes, and setup for GitHub Packages and JitPack.

## Quick start

```kotlin
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        data class Asset(val spec: GaplessAsset, val durationMs: Long)

        val assets = listOf(
            Asset(GaplessAsset.Video(id = "promo-video", uri = "https://example.com/promo.mp4"), 15_000L),
            Asset(GaplessAsset.Image(id = "poster",      uri = "https://example.com/poster.jpg"), 8_000L),
        )

        var index = 0
        var timerJob: Job? = null
        val controller = GaplessController(scope = lifecycleScope)
        controller.play(assets[index++].spec)

        lifecycleScope.launch {
            controller.events.collect { event ->
                if (event is GaplessEvent.Started) {
                    timerJob?.cancel()
                    val current = assets.first { it.spec.id == event.asset.id }
                    val next = assets[index++ % assets.size]
                    controller.prepareNext(next.spec)
                    // Started can arrive a little after the clip began; time from its timestamp.
                    val elapsed = System.currentTimeMillis() - event.timestamp
                    timerJob = launch {
                        delay(current.durationMs - elapsed)
                        controller.play(next.spec)
                    }
                }
            }
        }

        setContent {
            GaplessPlayer(modifier = Modifier.fillMaxSize(), controller = controller)
        }
    }
}
```

## Documentation

- [API reference](docs/reference/README.md): the controller, the player and its options, assets, events, several players, synced playback, web pages and background audio.
- [Signage guide](docs/signage/README.md): building a signage player on the library, including what it leaves to your app, configuring it per device, preparing content, and the traps found on real devices.
- [Tested devices](docs/devices/README.md): what works on each device tried, a config to start from, and the known issues.
- [Library development](docs/development/README.md): the principles that decide what belongs in the library, how it's built, and how to test a change.
- [Sample app](app/README.md) and [test media](samples/README.md): a player that runs in its own process under a watchdog, and the clips, images and pages used to check playback.

## Tested on

Amazon Fire TV Stick 4K, Xiaomi TV Stick 4K, a TCL Android TV, and boxes on Rockchip RK3528 and Allwinner H616 chips. [Tested devices](docs/devices/README.md) has what works on each.

## Credits

Gapless was written by **[514sid](https://github.com/514sid)**, its original author, who designed the playback engine and maintained the library up to 0.2.0 under [`514sid/gapless`](https://github.com/514sid/gapless) and the `io.github.514sid` Maven group. It is now developed at Screenly Labs, with 514sid's work as its foundation. Thank you!

## License

MIT. See [LICENSE.md](LICENSE.md).
