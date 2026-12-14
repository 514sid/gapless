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

When a second hardware decoder won't open, Media3 can fall back to a software decoder. On the TCL TV, with two players, the software codec took 122% of a core at 1080p and playback stuttered badly. With fallback off, the clip whose second decoder failed gets a hard cut and stays on hardware, which plays smoothly. Formats only a software decoder supports still play in software.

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

### SurfaceView on the Fire TV Stick 4K (#148, December 2026, Media3 1.11.1)

On the Fire stick, gapless on a SurfaceView lost video memory below the app: in 25 minutes of six clips cut every 1.5 to 5.7 s, unmapped ION memory went from 49 MB to 542 MB, and about 400 MB of it stayed after the app was stopped. The same playlist on TextureView stayed flat. To find the trigger, a throwaway screen created and released players and decoders in a loop, each run from a fresh boot:

| Loop | Players | Kept after the app stopped |
| --- | --- | --- |
| ExoPlayer, surface set before `prepare()` | 660 | none |
| ExoPlayer, prepared with no surface, SurfaceView set after 400 ms | 400 | 820 MB |
| The same, moved off the view again before `release()`, as the library does | 480 | 980 MB |
| ExoPlayer on the view, moved off before `release()` | 400 | none |
| `MediaCodec` started on a placeholder surface, moved to the SurfaceView after 3 or 12 frames, frames drawn or dropped | 1,080, 510, 510 | none |
| `MediaCodec` on a TextureView, a SurfaceView or no surface | 1,360 to 1,510 | none |
| Gapless, SurfaceView, `reuseDecoder`, six clips of different formats | 287 | about 200 MB |
| Two SurfaceViews, each player created on its own view and shown with alpha at its cut | 106 (cut short by the screensaver) | none |

The Xiaomi stick runs the same loops without losing anything. So the leak needs ExoPlayer's renderer path and a decoder that starts on the placeholder and moves to a SurfaceView; the same `MediaCodec` calls on their own don't do it. Media3's `codecNeedsSetOutputSurfaceWorkaround` lists other Fire models but not AFTKM. Reported as [androidx/media#3634](https://github.com/androidx/media/issues/3634).

Not changed in the library: forcing that workaround, or preparing only on the view, would turn every SurfaceView cut into a hard cut. The advice is TextureView on that stick. Two SurfaceViews, one per player, looked clean in the short run and is worth a full run before it's considered as an option.

## Moved to the app

These were built in the library and taken out, because they decide policy for the app. See [principles](principles.md).

- **Switching to hard cuts after the clip on screen lost its decoder twice** (removed in #132). Each loss is reported as `GaplessEvent.Recovered` with `otherDecoderOpen`, and the app decides, and can remember the choice per device.
- **Switching a player to hard cuts for good after one staged decoder failed** (`HardCutSwitch`, removed after #165). Only the clip whose decoder failed gets a hard cut now; the next is staged again unless the app lowers `maxVideoDecoders` on its `Recovered`. A lazily built video engine had made healthy clips draw nothing on a TCL TV, which would have put a healthy device on hard cuts permanently.
- **Staging without a decoder when memory runs low.** Built and taken out before merging. A heuristic that judged a 954 MB TV short of memory was wrong for a TV that plays two decoders fine. The [failure handling reference](../reference/failures.md) shows an app doing it from `onTrimMemory`.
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
| Handing frames to the display earlier (`setVideoRendererEarlySchedulingThresholdUs`) | Kept for SurfaceView. Fixes 60 fps on both sticks. See [early scheduling](#how-early-frames-go-to-the-display-december-2026) below. |

### How early frames go to the display (December 2026)

Media3 hands each decoded frame to the display up to 50 ms before it's due (`MediaCodecVideoRenderer.DEFAULT_EARLY_SCHEDULING_THRESHOLD_US`). On SurfaceView, the Fire stick and the Xiaomi showed only about a fifth of the frames of 60 fps HEVC and VP9 at that default, which is what `high_fps_surface` fails on.

The sweep, on `high_fps_surface`, `high_fps_texture` and `mixed_texture`: share of frames shown over the whole run (worst clip in brackets), and stutters.

| Threshold | Fire, SurfaceView | Xiaomi, SurfaceView | Fire, TextureView | Xiaomi, TextureView | TCL, TextureView |
| --- | --- | --- | --- | --- | --- |
| 50 ms (default) | 65% (18%), 117 | 77% (22%), 69 | 95%, 44 | 97%, 20 | 95%, 33 |
| 75 ms | 88% (78%), 19 | 95% (89%), 9 | 64%, 598 | 64%, 565 | 60%, 529 |
| 100 ms | 93% (82%), 7 | 93% (85%), 14 | 95%, 36 | 96%, 23 | 94%, 44 |
| 150 ms | 94% (89%), 3 | 92% (79%), 18 | 94%, 39 | 95%, 23 | 91%, 59 |
| 200 ms | 94% (90%), 2 | 95% (90%), 13 | 94%, 31 | 94%, 30 | 91%, 45 |

The TCL's SurfaceView showed every frame at every threshold. Cut timing in `mixed_texture` didn't move: the worst cut was about 15 ms late at every value.

#### The 75 ms trap

At 75 ms, TextureView lost a third of its frames and stuttered 15 to 25 times as often, on all three devices, while 50, 100, 150 and 200 ms were all fine. A second run on the TCL confirmed the reason: 67 ms (4 refreshes at 60 Hz) showed 94% of frames with 40 stutters, 83 ms (5 refreshes) 93% with 51, and 75 ms (4.5) 61% with 510. A frame changes only at a refresh, and 75 ms is 4.5 refreshes at 60 Hz, so frames land on one refresh or the next and a TextureView, which shows only the newest frame at each draw, drops one and holds the other. 50, 100, 150 and 200 ms are whole numbers of refreshes. So the bad values move with the display mode: at 25 Hz, 100 ms is 2.5 refreshes. Never pick a value that isn't a whole number of refreshes, and don't hand the value to apps.

#### What else 100 ms changes

| Check | Result |
| --- | --- |
| SurfaceView cuts with the same and mixed formats, one-second clips, hard cuts on both views, one decoder on SurfaceView, triggered cuts, sound | No change on any of the three devices. |
| Sync between the two TCL TVs, 120 s, SurfaceView | Pictures apart at cuts: median 8 ms, worst 24 at 50 ms; median 14, worst 22 at 100 ms. During clips 11 / 27 against 10 / 26. No difference. |
| Same, TextureView | A short run first looked worse at 100 ms, on 7 and 8 cuts. Five minutes at each value: pictures apart at cuts median 2 ms, worst 11, at both 50 and 100 ms; during clips 4 / 10 at 50 ms and 4 / 7 at 100 ms. No difference. |
| An hour's soak on the Fire stick, SurfaceView, the `soak` playlist | 749 assets started, no crashes, ANRs, player restarts, errors on working assets, hard cuts, lost decoders or stalls. 358 video cuts: median 4 ms, 95th percentile 40 ms, worst 213 ms. Player memory flat (trend -3 MB an hour), CPU 24% of one core. |
| Synced scenarios on one device | Looked broken at 100 ms (a clip "never on screen" in 7 of 9 runs, against 2 of 9 at 50 ms), but the scenarios were wrong, not the library. The runner called `play(asset, startAtMs)` 1.5 s before each clip was due, and that call cuts at once, so every clip started early and then seeked back to its zero: 1.5 s, then 3 s from its start again. How the extra seek landed decided which clip lost its frames. With `play` called when due, all four synced scenarios pass on the Xiaomi at the shipped thresholds, with every clip shown whole. |

100 ms costs nothing measured on either view, but the gain is all on SurfaceView, and on TextureView a value that isn't a whole number of refreshes is a trap. Kept: 100 ms rounded up to whole refreshes of the display mode on SurfaceView, and Media3's default on TextureView. With it, `high_fps_surface` passes on all three devices: 93% of frames shown on the Fire stick, 94% on the Xiaomi, 100% on the TCL.

#### Hard cuts on SurfaceView after the change

On the Xiaomi, 42 clips each with SurfaceView hard cuts (`hard_cuts_surface` and `one_decoder_surface`, three rounds), counting runs of 3 or more frames missing from the screen:

| | Bursts | At a clip's start |
| --- | --- | --- |
| 50 ms | 56, of 4 frames, a second apart in the middle of clips | 0 |
| 100 ms | 5 | 4, each the 5 frames after the first |
| 100 ms, clip held until the window has drawn | 2 | 0 |

At 100 ms the clip of a hard cut started as soon as its first frame was decoded, in the same moment as the view's layout changed for it, and its next frames, queued 100 ms ahead, were sometimes dropped. It now waits two refreshes on its first frame before running, on SurfaceView only. Cost: hard cuts about 30 ms later (median 361 against 326 ms on `hard_cuts_surface`). Kept.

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

### Committing a timed video cut early, and a display delay per video path (#145, December 2026)

`play(asset, startAtMs)` holds a cut until its start time. Two additions were tried on top, on two TCL TVs of one model playing the mixed playlist in step for 150 s each:

- A lead: each layer learned how long its staged cuts took from commit to `Started`, apart for video and for other assets, and committed timed cuts that much early.
- `GaplessVideoConfig.displayDelayMs`: how much later than its position a screen's video reaches the display, added to the position the timeline keeps and to `Started`'s time, to line up a SurfaceView screen with a TextureView one.

| Run | Video at cuts, apart, median / 95th | Pictures during clips, median / 95th | Images, median |
| --- | --- | --- | --- |
| Before (#145), TextureView and TextureView | 4 / 34 ms | n/a | 2 ms |
| Lead for video and stills, TextureView and TextureView | 41 / 351 ms | 9 / 201 ms | 4 ms |
| Lead for stills only, TextureView and TextureView | 6 / 29 ms | 4 / 16 ms | 1 ms |
| Lead, TextureView and SurfaceView, no delay | 38 / 97 ms | 10 / 72 ms | 2 ms |
| Lead, TextureView and SurfaceView with a 40 ms delay | 24 / 152 ms | 8 / 76 ms | 3 ms |
| Lead for stills only, TextureView and SurfaceView with a 40 ms delay | 76 / 222 ms | 25 / 184 ms | 4 ms |

Each device's own lateness against the schedule, at the median:

| Build | Images | Pages | Video |
| --- | --- | --- | --- |
| Lead for video and stills | 1 to 4 ms | 4 to 6 ms | 23 to 37 ms early |
| Lead for stills only | 3 ms | 5 to 7 ms | 68 to 72 ms late |
| No lead | 12 to 15 ms late | 16 ms late | 69 to 72 ms late |

A video starts moving as soon as its cut is committed, so a lead starts it early, and the time a clip takes to start varies by codec on these TVs (HEVC is slower), so one slow start taught a lead that put the next clip far ahead. The timeline already catches a late clip up, and both screens are late alike, so it doesn't part them. For images and pages the lead takes away about a frame of lateness and doesn't part the screens either.

The display delay couldn't be judged. `samples/sync/compare.py` works from what each player reports, its positions and start times, and the delay deliberately shifts those, so the measure moves with the setting whether or not the pictures line up. It needs a measure of what's on the screen, such as a camera or a light sensor on both. The same limit applies to #145's 25 to 45 ms.

Dropped: the lead for video, and the display delay. Kept: the hold for every kind of asset, the lead for images, pages and other assets that aren't video, and calling `play` a few hundred milliseconds ahead.

Later moved out of the library. The lead was a decision the library made by itself from what it had seen, so it now reports each cut's latency in `Started.cutLatencyMs` and the app asks for an image or page that much early. The sample's sync runner learns the lead the same way the library did. On the two TCL TVs, mixed playlist, 150 s: images 2 to 4 ms late and pages 8 to 10 ms late at the median, against 3 ms and 5 to 7 ms with the lead in the library and 12 to 16 ms with none. The TVs stayed within a frame of each other on all 30 slots.

### Green frames at hard cuts (#131)

Some decoders show a green frame when they draw before their first full picture. Recording forced hard cuts on TextureView, every frame checked, found none on the TCL TVs or the Xiaomi stick. The frame scanner stays in `samples/check/record.sh` for future recordings.

### Video with alpha as a video asset (December 2026, Media3 1.11.1)

A VP9 WebM with alpha and an HEVC file with alpha (Apple's format, from VideoToolbox) were played as video assets with a transparent `backgroundColor`, in a layer over a page, on the Xiaomi stick. Both covered the page with the whole frame on TextureView and on SurfaceView: the decoders drop the alpha plane. The HEVC file also failed to open as a second decoder on TextureView, so the engine switched that layer to hard cuts. The same VP9 file in a `<video>` tag inside a see-through page showed over the page as intended.

Native alpha would need the colour and the alpha in one opaque frame (stacked one above the other), composited in GL into a TextureView that isn't opaque. That is engine work for a niche the WebView already covers, so it wasn't started. Media3 tracks alpha support in androidx/media#1388.

## A video's own timeline, and joining it late

Kept. A `GaplessTimeline` on a video keeps it to the shared clock wherever it plays, and a looping one wraps on its length. Measured on two TCL TVs on TextureView, one clip looping on a timeline started with the session, with the second TV restarted twice mid-loop.

The first build only prepared a late joiner at its timeline position. That was 4 to 5 s stale by the time the clip showed, because the TV took that long from the call to the first frame, and the clip seeked once it was playing: a visible jump. Seeking the clip, still hidden, onto its timeline just before it's shown fixed it:

| | Off the timeline when first measured | In step (under 10 ms) after |
| --- | --- | --- |
| Prepared at the position only | 4.0 to 4.4 s, then a seek | 10 to 12 s |
| Placed again just before it's shown | 32 to 353 ms | 4 to 7 s |

The remaining few hundred milliseconds is how long the seek took on that TV; the timeline's speed change closes it. The TV that never restarted stayed within 5 ms through every wrap of the 6 s loop.

## Changing layout at a time on synced screens

Kept, then removed with layers: an app now changes a layout itself, timing a `play` on each player for the same start (see [several players](../reference/players.md#changing-the-whole-layout)). The measurement below still holds for that recipe. `play(list, startAtMs)` held a layout change until its start time and cuts each layer as a single timed `play` would. Measured on two TCL TVs on TextureView, two layers of the mixed playlist with `maxVideoDecoders = 2`, 150 s each, against the earlier way of running a timed schedule per layer:

| | Layer 0, TVs apart (median / 95th) | Layer 1, TVs apart (median / 95th) |
| --- | --- | --- |
| A timed `play` per layer | 14 / 307 ms | 26 / 372 ms |
| One timed `play(list)` | 15 / 176 ms | 35 / 369 ms |

The two TVs stay as close with one call as with a schedule per layer. On each TV, images and pages landed within a few milliseconds of the start, but video landed 190 to 290 ms late in both modes: with video in both layers and two decoders, the next clip can't be staged on a decoder of its own, so it loads at the cut. That is the decoder limit, not the timing, and a device with more decoders or `reuseDecoder` with clips encoded alike avoids it.

