# Experiments

What has been tried in the library, what was measured, and what was decided. Read this before trying an idea that sounds obvious: it may already have been measured. Add to it whenever an experiment ends, whether the change went in or not, with the numbers and the devices.

Numbers come from the bench devices described in [docs/devices](../devices/README.md): a TCL Android TV (MediaTek T56, Android 14), a Xiaomi TV Stick 4K (Amlogic S4, Android 11) and a Fire TV Stick 4K (MediaTek MT8696, Android 11), unless a section says otherwise. They vary between identical runs, on the TCL by as much as two to one for stutters, so only large differences count.

## Kept

### Two players instead of one (#32, #42)

The engine stages the next clip on a second ExoPlayer and cuts by swapping which one is shown. A single-player engine, which loaded each clip into the one player at the cut, was measured against it on the TCL TV and removed:

| | Two players | One player |
| --- | --- | --- |
| Hold at a cut, same codec | about 15 ms | 380 to 440 ms |
| Hold at a cut, codec change | about 15 ms | 540 to 800 ms |
| CPU, % of one core | 88% | 102% |
| System memory used | about 235 MB | about 180 MB |

The single engine also had a race where the end-of-clip pause landed on the next clip and froze it. Devices that can't run two decoders are covered by hard cuts instead.

### Decoder fallback off by default (#45)

When a second hardware decoder won't open, Media3 can fall back to a software decoder. On the TCL TV, with two players, the software codec took 122% of a core at 1080p and playback stuttered badly. With fallback off, the engine switches to hard cuts and stays on hardware, which plays smoothly. Formats only a software decoder supports still play in software.

### A hard cut draws into the outgoing clip's TextureView (#103)

On the Xiaomi stick, hard cuts between 4K HEVC clips froze after 9 to 15 cuts: the stick ran out of video memory, because a TextureView holding a frozen frame keeps most of its decoder's memory. Probes from a clean boot:

| Setup | Result |
| --- | --- |
| One player on one TextureView, decoder kept | 46 clips, clean |
| One player on one TextureView, decoder closed and reopened per clip | 42 clips, clean |
| Two players on two TextureViews | out of memory at the 3rd clip |
| Same, old player detached from its view after the cut | same failure |

Waiting for the old decoder to be released before opening the new one, even by 460 ms, didn't help. So the incoming clip now draws into the view the outgoing clip is frozen on.

### Started after a few frames, on TextureView hard cuts (#120)

After a hard cut, the app's reaction to `Started` (preparing the next clip, logging, redrawing) held off the TextureView's next draws, and the frames that arrived meanwhile were never shown. Reporting `Started` once three frames are shown, or after 250 ms, cut the frames lost from 3 to 5 to 0 to 2. Deferring only the next clip's preparation helped less, since it doesn't cover what else an app does on `Started`.

### reuseDecoder (#121)

A clip encoded exactly like the one on screen is queued in the same player and plays on its decoder. Frames lost per clip on TextureView: 4.3 to 1.8 on the TCL, 1.0 to 0 on the Xiaomi. With clips encoded alike, the last frame isn't held past its time at all, and on a device that needs hard cuts the quarter-second freeze goes away. Off by default, since it only helps playlists encoded alike; [the signage guide](../signage/content.md#encode-every-clip-alike) recommends it with content encoded alike.

## Moved to the app

These were built in the library and taken out, because they decide policy for the app. See [principles](principles.md).

- **Switching to hard cuts after the clip on screen lost its decoder twice** (removed in #132). Each loss is reported as `GaplessEvent.Recovered` with `otherDecoderOpen`, and the app decides, and can remember the choice per device.
- **Staging without a decoder when memory runs low.** Built and taken out before merging. A heuristic that judged a 954 MB TV short of memory was wrong for a TV that plays two decoders fine. The README shows an app doing it from `onTrimMemory`.
- **A desktop user agent for web pages** (default removed in #132). The app picks the user agent.
- **Refusing sound-only files given as video** (reversed in #132). They play with the asset's background colour; whether to give them to the library is the app's choice.

## Tried and dropped

### Media3 settings (December 2026, Media3 1.11.1)

Each setting was turned on by itself, through a throwaway switch, on `high_fps_texture`, `high_fps_surface` and `mixed_texture`. The library otherwise sets only decoder fallback, buffer sizes and request headers.

| Setting | Result |
| --- | --- |
| Asynchronous decoder queueing (`forceEnableMediaCodecAsynchronousQueueing`) on Android 11, where Media3 doesn't turn it on | SurfaceView on the Fire stick a little better (HEVC 60 fps from 25% to 31% of frames shown), TextureView stutters up on both sticks. Not worth it. |
| Tunneling (`setTunnelingEnabled`, SurfaceView with sound) | Broke playback on all three: clips never reported starting, and the Xiaomi's audio decoder failed. The engine's frame tracking and two players don't fit tunneled playback. |
| Dynamic scheduling (`experimentalSetDynamicSchedulingEnabled`) | No difference beyond run-to-run noise. |
| Dropping late decoder input (`experimentalSetLateThresholdToDropDecoderInputUs`, 30 ms) | No difference beyond noise. |
| Handing frames to the display earlier (`setVideoRendererEarlySchedulingThresholdUs`, 100 ms instead of 50) | SurfaceView at 60 fps on the Fire stick and the Xiaomi from 19 to 25% of frames shown to over 90%, stutters from about 100 to under 10. No change on TextureView or the TCL. Being confirmed with a sweep before it goes in. |

### Renderer prewarming (December 2026, Media3 1.11.1)

With `experimentalSetEnableMediaCodecVideoRendererPrewarming`, a player opens the next playlist item's decoder on a second renderer within 10 s of the transition, decodes its first frames into a placeholder surface, and switches that decoder onto the screen's surface at the cut. The experiment let `reuseDecoder` queue clips of any format that way, instead of only clips encoded alike.

How late the outgoing clip's last frame stayed up, per cut, on TextureView with mixed formats:

| Device | Two players (today) | Prewarmed | The cut after a prewarmed one |
| --- | --- | --- | --- |
| TCL TV | 4 to 31 ms | 42 to 64 ms | hard cut, 269 to 332 ms |
| Xiaomi stick | 1 to 12 ms | 32 to 51 ms | hard cut, 242 to 289 ms |
| Fire stick | 1 to 17 ms | 34 to 60 ms | hard cut, 240 to 328 ms |

- The incoming decoder needs two or three frames after the surface hand-over before it shows on screen, where the engine's own staged clip is already drawing on its view.
- The second decoder the player keeps blocks the next clip from being staged, so every prewarmed cut was followed by a hard cut.
- On SurfaceView none of the prewarmed clips reported `Started`.
- It still runs two decoders during the overlap, so it does nothing for a device that can only run one.

Dropped: the two-player engine already cuts better for mixed formats, and `reuseDecoder` with content encoded alike cuts better than both. Worth measuring again once Media3 takes the API out of experimental.

### Green frames at hard cuts (#131)

Some decoders show a green frame when they draw before their first full picture. Recording forced hard cuts on TextureView, every frame checked, found none on the TCL TVs or the Xiaomi stick. The frame scanner stays in `samples/check/record.sh` for future recordings.
