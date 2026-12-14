# Test media

`generate.py` writes the media the sample app plays into `app/src/main/assets/samples/`, along with `samples.json`, which lists every asset and the playlists below. The files are committed, so you only need to run it after changing it.

## What's on screen

Every clip shows:

- its codec, resolution, frame rate, audio and container at the top left
- a timer of the clip's own time, from 0:00.000, computed from the frame number
- `Frame n / total`
- a strip along the bottom that lights one cell per frame and wraps every second
- a black bar that sweeps the width once a second
- a green border and FIRST on its first frame, and a red border and LAST on its last

Film the screen with a phone's slow-motion camera and step through the cut. In a gapless cut, the LAST frame of one clip is followed directly by the FIRST frame of the next. A repeated or missing strip cell shows a dropped or doubled frame. A black frame between them is a gap.

Clips with audio play a chime at the start (a different note from C4 to C5 per clip) and a soft E4 tick on every whole second, so you can hear audio gaps and A/V drift as well. Images show corner squares and a border, so cropping and letterboxing show up. `web_timer.html` counts display frames in the browser instead of video frames.

Launch with `--ez clock true` to draw the device's uptime clock in the bottom right corner. A recording then shows real time next to the clip timer, so a gap can be measured in milliseconds.

## Playing a playlist

```sh
adb shell am start -S -n io.screenly.labs.gapless.sample/.MainActivity --es playlist codecs
```

`-S` stops the running app first. `PlayerActivity` is single-instance, so the new playlist only takes effect on a fresh start. Other extras:

- `--ef volume 0` mutes the videos. The default is `1`.
- `--ez clock true` shows the device clock overlay.
- `--es ids a,b,c` plays just those assets, in that order, instead of a playlist.
- An id that is a URL, such as `--es ids rtsp://camera/live,h264_1080p30`, plays that address as a video for 20 seconds, or for `--ei urlMs` milliseconds. `--ez rtspTcp true` asks for those streams over TCP (`GaplessRtspTransport.Tcp`).
- `--ei rotation 90` rotates the player clockwise (`90`, `180` or `270`), for a screen mounted on its side. With two players they still sit side by side as the viewer sees them.
- `--ez fallback true` turns on `GaplessVideoConfig.enableDecoderFallback` (off by default), so a decoder that can't open falls back to a software one instead of failing.
- `native_clock` is a clock drawn in Compose, shown as a `GaplessAsset.Content`. Name it in `--es ids` like a sample, for example `--es ids h264_1080p30,native_clock,image_1920x1080_jpg`. It plays for 10 seconds.
- `--es audio music` loops the two sample tracks, `audio_track_a` and `audio_track_b`, on a background audio channel beside whatever plays on screen, and logs each track's events and tags under `SampleMusic`. `--ef audio_volume` sets the channel's volume (default 1). The tracks are 15-second MP3s with ID3 tags and cover art; they aren't in `samples.json` because they aren't assets of a player.
- `--es input <id>` adds the TV input with that id as an item named `input`, which plays for 10 seconds wherever `--es ids` names it. `--es input hdmi` picks the first HDMI port with something plugged in. For example `--es input hdmi --es ids h264_1080p30,input,image_1920x1080_jpg`.
- `--ez layouts true` switches between six whole-screen layouts every 3 seconds (`--ei holdMs 5000` to change that; the clips are 6 seconds long, and one that has ended holds its last frame) on two players stacked full screen, changed together the way [changing the whole layout](../docs/reference/players.md#changing-the-whole-layout) describes: two halves, the same clip carried on full screen with a page in a strip over it, one clip alone, a wide and a narrow area, a clip with `web_lower_third` over all of it, and a clip beside `native_clock` in a side panel.
- `--ez surface true` draws video on SurfaceViews (`GaplessVideoConfig.surfaceView`). It has no effect with `--ei rotation`. While a video plays, the top right corner says which view it is drawn on, `SurfaceView` or `TextureView`.
- `--ei configChangeMs N` changes the video config every N ms while playing, in turn a setting that applies to the running players (`stallTimeoutMs`) and one that needs new ones (`minBufferMs`), each logged as `Config change`.
- `--ez trigger true` cuts to the next asset at set points through each one (1.5, 3.2, 4.7, 2.3, 5.7 and 3.9 s in turn), as a button or sensor would, instead of at the end of its slot.
- `--ez resume true` saves the asset on screen and a video's position every 2 seconds (`GaplessController.videoPositionMs`), and after the app is killed or the device restarts, carries on from there with `GaplessAsset.Video.startPositionMs`.
- `--ez reuse true` sets `reuseDecoder`: a file that follows a file plays on the same decoder, queued behind it in the same player, with no second decoder running.
- `--ei decoders N` sets `maxVideoDecoders` on the `GaplessDecoders` every player on the screen shares: how many video decoders they may hold between them. Without it each player uses up to two. `--ei decoders 1` gives hard cuts throughout.
- `--ei largeDecoders N` sets `maxLargeVideoDecoders` on the same `GaplessDecoders`, how many decoders clips above 1080p may hold at once; `0` lifts the limit, so 4K clips are staged on a second decoder.
- `--ei players 2` plays two schedules side by side, each on its own player with its own controller. The right one plays the same list shifted by one clip and is muted; `--es playlist2 <name>` or `--es ids2 a,b,c` give it its own list and `--ef volume2 1` unmutes it. Each player holds two decoders, so two players need four. On a TV with two hardware decoders, each player then switches to hard cuts, or with `--ez fallback true` the rest decode in software, which is why `split_720p` exists. `--ei decoders 2` makes the players share that many instead.
- `--ez uhd false` leaves out videos larger than 1920x1080 (the two 4K clips), for devices that only decode Full HD. `--ez uhd true` keeps them. Without the extra, the app keeps them only if the display has a mode above 1920x1080. Images and broken assets are never left out, so `broken_hevc_4320p` still tests a clip the decoder can't take.
- `--es fit cover` frames every video and image with that fit (`contain`, `cover`, `stretch` or `original`), and `--es background 202020` colours the bars around them. Assets in `samples.json` can set their own `fit` and `background` too.
- `--es server http://host:port/` fetches every bundled sample from an HTTP server serving the samples folder, instead of from the APK, and `--es header "'Name: value'"` sends that header with every asset's requests (the inner quotes keep the device shell from splitting it). With the server on the computer, `adb reverse tcp:8000 tcp:8000` lets the device reach it as `http://127.0.0.1:8000/`. The `network` playlist has one of each kind of request.
- `--ez scripts false` drops every page's script and readiness wait, to compare a page with and without them.
- `--es sync leader` or `--es sync <leader address>` plays in step with other devices on the LAN; see [Synced playback](#synced-playback).

With no extra, the app plays `mixed`. The playlist in use, and whether 4K is on, is logged under the `GaplessPlayer` tag.

| Playlist | What it tests |
| --- | --- |
| `codecs` | Cuts between H.264, HEVC, VP9, AV1, 4K H.264, 4K HEVC 10-bit, MP3 audio and no audio |
| `framerates` | 25, 30 and 60 fps back to back |
| `high_framerates` | 60 fps H.264, HEVC and VP9, 50 fps H.264 and 120 fps H.264 back to back |
| `fast` | Two 1-second clips, so a cut every second |
| `audio` | AAC 48 kHz, MP3 44.1 kHz, Opus and no audio: sample rate and audio codec changes |
| `images` | Every image format and size |
| `mixed` | Video, image and web page in turn, including the 8000x6000 JPEG and the transparent PNG |
| `portrait` | A 1080x1920 clip and image |
| `network` | An HLS stream, an image, a page and an MP4: with `--es server` and `--es header`, one of each kind of request |
| `viewport` | A page that prints the size it was laid out at, first at the player's own size, then laid out at 1920x1080 and scaled to fit |
| `animated` | Looping GIF, the same GIF played 3 times, animated WebP and SVG, with a clip and a still between them |
| `split_720p` | H.264, HEVC and VP9 at 720p, for two players side by side (`--ei players 2`) |
| `soak` | A two-minute loop of every working codec, frame rate and image type, the web page, short clips back to back and three broken assets, for long runs |
| `websites` | 16 real websites, 15 seconds each, with a video or image between them (needs a network) |
| `websites_only` | The same websites back to back |
| `all` | Every working asset |
| `broken` | Each broken asset followed by `h264_1080p30`, so you see the player recover |
| `broken_only` | Only the broken assets |

## Assets

### Videos

All are 6 seconds unless noted, with a keyframe every second.

| Id | Video | Audio | Container |
| --- | --- | --- | --- |
| `h264_1080p30` | H.264 High, 1920x1080, 30 fps | AAC 48 kHz | MP4 |
| `h264_1080p60` | H.264 High, 1920x1080, 60 fps | AAC 48 kHz | MP4 |
| `h264_1080p25` | H.264 High, 1920x1080, 25 fps | AAC 48 kHz | MP4 |
| `h264_720p30_noaudio` | H.264 High, 1280x720, 30 fps | none | MP4 |
| `h264_720p30` | H.264 High, 1280x720, 30 fps | AAC 48 kHz | MP4 |
| `hevc_720p30` | HEVC Main, 1280x720, 30 fps | AAC 48 kHz | MP4 |
| `vp9_720p30` | VP9 Profile 0, 1280x720, 30 fps | Opus 48 kHz | WebM |
| `h264_1080p30_mp3` | H.264 High, 1920x1080, 30 fps | MP3 44.1 kHz | MP4 |
| `h264_1080x1920p30_portrait` | H.264 High, 1080x1920, 30 fps | AAC 48 kHz | MP4 |
| `h264_2160p30` | H.264 High 5.1, 3840x2160, 30 fps | AAC 48 kHz | MP4 |
| `hevc_1080p30` | HEVC Main, 1920x1080, 30 fps | AAC 48 kHz | MP4 |
| `hevc_2160p30_10bit` | HEVC Main 10, 3840x2160, 30 fps | AAC 48 kHz | MP4 |
| `vp9_1080p30` | VP9 Profile 0, 1920x1080, 30 fps | Opus 48 kHz | WebM |
| `av1_1080p30` | AV1 Main, 1920x1080, 30 fps | AAC 48 kHz | MP4 |
| `short_a_1s`, `short_b_1s` | H.264 High, 1920x1080, 30 fps, 1 second | AAC 48 kHz | MP4 |
| `hls_h264_1080p30` | `h264_1080p30` remuxed into an HLS stream of three 2-second segments | AAC 48 kHz | HLS (MPEG-TS) |

AV1 needs a hardware decoder or Media3's AV1 extension. On a device without one, `av1_1080p30` fails like the broken assets do.

### Images

Each is shown for 4 seconds: JPEG, PNG and WebP at 1920x1080, a 1080x1920 portrait JPEG, a 3840x2160 JPEG, an 8000x6000 JPEG that has to be downsampled, a 640x360 PNG that is scaled up, and a 1920x1080 PNG whose left half is transparent.

The animations, `image_animated_gif` and `image_animated_webp`, are 640x360 and count 1 to 12 over 1.2 seconds, with a bar that fills as they go. Each cut should start them at 1. `image_animated_gif_3_loops` is the same GIF with `animationLoops` set to 3: it stops on 12 after 3.6 seconds and logs `Completed`, then holds for the rest of its 6-second slot. `image_svg` is a 1920x1080 vector image.

### Web

`web_timer` is a local page with a running timer, a frame strip and a sweeping bar, driven by `requestAnimationFrame`.

`web_lower_third` is a lower third and a clock with nothing behind them, played with a transparent `background`, to lay over video in a player beneath it. On its own it shows black, the player's background.

More local pages test page scripts and readiness (the `web_scripts` playlist) and page sizes (the `viewport` playlist):

| Asset | What it tests |
| --- | --- |
| `web_script_check` | Its injected script marks that it ran and hides a fake red cookie banner. The page turns green and reads SCRIPT RAN FIRST when the script ran before the page's own; red NO SCRIPT, or the banner, means it didn't. |
| `web_ready_8s` | Shows a red LOADING, then after 8 seconds a green READY and calls `gapless.ready()`. That's longer than the 6-second clip it preloads behind, so it isn't ready at its turn: with `waitForPageReady` the cut waits and the red never reaches the screen, while with `--ez scripts false` the red LOADING shows first. |
| `web_sound` | Beeps twice a second through the Web Audio API and counts the beeps on screen. Behind another asset it must stay silent until it is shown. |
| `web_sound_muted` | The same page with `muted = true`: the count runs and nothing is heard. |
| `web_ready_never` | Never calls `gapless.ready()`, so it is shown only when `play()` stops waiting. |
| `web_viewport_check` | Prints the size it was laid out at, in CSS pixels, and draws a red frame at 1920x1080 with marks at 960, 1280 and 1920. At the player's own size the frame runs off the screen. |
| `web_viewport_1920` | The same page with `width` 1920 and `height` 1080: it lays out at 1920x1080, the red frame sits on the player's edges and the 1920 mark reaches the right edge. Try it with `--es fit` and `--ei players 2`. |

The other `web_*` entries are live websites, loaded over the network: news front pages with ads and consent banners (BBC, the Guardian, CNN, AccuWeather), WebGL (Windy, three.js), maps (OpenStreetMap, Google Maps), a Grafana dashboard, a live clock (time.is), GitHub, Reddit, Amazon, light pages (Wikipedia, Hacker News) and an embedded YouTube video, which needs a video decoder next to ExoPlayer's. They change without notice, so they test how the player copes, not exact output. The BBC, Guardian, CNN and AccuWeather pages have a script that hides their cookie consent banners, and Wikipedia is shown only once fully loaded (`gapless.ready()` on `load`) and scrolls slowly. On a TV with about 1 GB of RAM, heavy sites take 200 to 300 MB in the WebView renderer, run the device out of memory within half an hour, and hold video frames for about half a second around each cut while they load.

### Broken

Each of these should end in a `PlaybackError` or `PreloadError` (or, for some, play partly), and the player should carry on with the next asset. None should crash the app or leave the screen stuck.

| Id | What's wrong |
| --- | --- |
| `broken_hevc_444` | Valid HEVC 4:4:4 (Range Extensions), which almost no Android decoder supports |
| `broken_hevc_4320p` | Valid 7680x4320 HEVC, above most devices' decoder limits |
| `broken_truncated_mp4` | The first 40% of `h264_1080p30`: plays, then fails partway through |
| `broken_corrupt_bitstream_mp4` | A valid container whose H.264 packets have random bytes flipped |
| `broken_garbage_mp4` | Random bytes named `.mp4` |
| `broken_empty_mp4` | A zero-byte file |
| `broken_missing_mp4` | A file that isn't in the APK |
| `broken_image_as_video` | A JPEG with a `video/mp4` MIME type |
| `broken_garbage_jpg` | Random bytes named `.jpg` |
| `broken_truncated_jpg` | The first half of a 4K JPEG; some decoders draw the top half, others fail |
| `broken_empty_png` | A zero-byte file |
| `broken_missing_png` | A file that isn't in the APK |
| `broken_png_bomb` | A 1.2 MB PNG that is 20000x20000, 1.6 GB if decoded at full size |
| `broken_video_as_image` | An MP4 with an `image/jpeg` MIME type |
| `broken_missing_web` | A page that isn't in the APK |
| `broken_unreachable_web` | `https://unreachable.invalid/`, a host that never resolves |
| `broken_hung_web` | A script that never returns, so the WebView renderer hangs before it paints |

## Synced playback

Two or more devices on the same network can play one playlist in step, as for a video wall or screens side by side. Start the leader first; it picks the playlist for everyone:

```sh
adb -s <leader> shell am start -S -n io.screenly.labs.gapless.sample/.MainActivity --es sync leader --es playlist mixed --ez clock true
adb -s <follower> shell am start -S -n io.screenly.labs.gapless.sample/.MainActivity --es sync <leader address> --ez clock true
```

The devices agree on a clock over UDP port 47800: each follower asks the leader for its time about once a second and keeps the exchange with the shortest round trip, as NTP does, and the leader's reply also carries the playlist and when its first slot starts. From then on each device works out the same schedule on its own (slot n starts at the session start plus the durations before it), stages the next asset while the current one plays, and cuts to it when its slot starts. No messages are sent per cut, so a follower that drops off the network keeps playing in step for as long as the clocks agree, and one that starts late joins at the next slot. A failed asset isn't skipped; the device waits for the next slot like the others. Both clocks are monotonic, so the TV correcting its wall clock doesn't move the schedule.

With `--ez clock true` each screen shows the shared clock and how late its last cut was. To measure, log both devices and compare:

```sh
adb -s <leader> logcat -v time GaplessSync:V GaplessTimeline:D '*:S' > leader.txt
adb -s <follower> logcat -v time GaplessSync:V GaplessTimeline:D '*:S' > follower.txt
python3 samples/sync/compare.py leader.txt follower.txt
```

Every slot is logged with how late its asset appeared against the shared schedule; the script pairs the slots up and prints how far apart the devices were, overall and for video, images and web pages.

The clock sync and the schedule are the sample app's own code, an example of what a host can build. Videos are played with their slot's start time through the library's experimental `play(asset, startAtMs)`, which keeps each clip on the shared schedule while it plays: a late start catches up, and drift between the devices' clocks is corrected. See "Synced playback (experimental)" in the main README.

Synced mode also takes `--ez surface true`, `--ei decoders N` and `--ei players 2`, given to every device. With two players the playlist plays in the left half, and again on a second player in the right half one asset ahead and muted (`--ef volume2 1` unmutes it), both on the shared schedule. The second player's slots are logged with `player=1` in front, which `compare.py` would mix up with the first player's, so split the log first: `grep -v "player=1 slot"` for the first player and `grep "player=1 slot"` for the second.

Three more extras are for testing it. `--ez anchor false` plays the videos without start times, for comparison. `--ei lateMs 150` makes a device cut that much after each slot starts, to see it catch up. `--ez wall true` plays only the playlist's first video, looping on a timeline (`GaplessTimeline`) that starts with the session, like a video wall: a device started later joins mid-loop. To measure how far apart the pictures are during clips, not only at the cuts, turn on the library's timeline log on each device before starting:

```sh
adb -s <device> shell setprop log.tag.GaplessTimeline DEBUG
```

and add `GaplessTimeline:D` to the logcat filters above. `compare.py` then adds a section for it.

## Soak test

`soak/soak.sh` plays the `soak` playlist (or `SOAK_PLAYLIST`) on a device for hours and records how it holds up:

```sh
samples/soak/soak.sh 24 300
```

The arguments are the length in hours (24 by default) and the seconds between samples (300). It keeps the computer awake with `caffeinate` and writes into `soak-<date>/` in the current directory:

- `logcat.txt`: the player's logs, reconnecting if adb drops.
- `samples.csv`: every interval, the device's uptime, the player's process id, its memory (total, Java, native, graphics), threads, open files and CPU time, system free memory and swap, load, the codec processes' memory, the WebView renderer's memory including swap, whether the player is on screen, and the memory used by all processes, by the kernel (video and graphics buffers among it) and by compressed swap.
- `processes.csv`: every interval, the ten biggest processes on the device and their memory, to show which one grew when free memory falls.
- `events.txt`: start, end, and anything the script did, such as relaunching the app after the player was off screen for two samples. It checks the screen rather than the process: Android restarts the `:player` process for its service without bringing the activity back.

When the run ends it writes `summary.md` with `soak/report.py`, which you can also run on a run in progress:

```sh
python3 samples/soak/report.py soak-20261122-2114
```

The summary covers:

- how the app was launched, so two runs can be told apart
- reboots, restarts, crashes, ANRs and low-memory kills
- starts and errors per asset, flagging errors on working assets
- what the video engine had to do: hard cuts after a second decoder failed, decoders lost or taken by another player, stalls, the errors it retried, clips played over the decoder limit or refused by it, and on MediaTek TVs how often the hardware video plane opened and closed
- the hold at each video cut
- the first, last, highest and hourly trend of every resource

Set `ANDROID_SERIAL` to pick the device and `SOAK_PLAYLIST` to play another playlist, for example `SOAK_PLAYLIST=websites`. `SOAK_EXTRAS` holds the launch extras and picks the mode under test. It replaces the default `--ef volume 0`, so repeat that if the run should stay muted:

```sh
SOAK_EXTRAS="--ef volume 0 --ez surface true --ei players 2 --ei decoders 2" samples/soak/soak.sh 8
```

With two players the counts add both players up, and the hold at a cut is measured inside each player. The script grants the app permission to draw over other apps, so its watchdog can reopen the player after a kill. The computer has to stay on and on the device's network for the whole run.

## Checking a device

`check/check.sh` answers whether the library works on a device. It builds and installs the sample app, plays it in a fixed set of modes for a few minutes each, and prints a pass or fail report:

```sh
samples/check/check.sh quick     # about 6 minutes
samples/check/check.sh normal    # about 30 minutes
```

The quick check plays the `soak` playlist on TextureViews and then on SurfaceViews. The normal check runs both for longer and adds sound, one-second clips back to back, two players, two players on SurfaceViews sharing two decoders, and layout changes. Each scenario is a short run of `soak/soak.sh`, so its folder holds the same `summary.md` and `logcat.txt`, and the report names the playlist and extras to run it again for longer.

A scenario fails on a crash, an ANR, the app killed or restarted, an error on a working asset, a stalled clip, or nothing playing. It gets a warning for what a device may not manage: hard cuts, cuts more than half a second late, clips over the decoder limit. The logs don't show what the picture looked like, so a pass still wants a person watching a few cuts, or a recording:

```sh
samples/check/record.sh 30
```

That records the screen for 30 seconds, writes a strip of twelve frames around each cut and lists any green or black frames (it needs `ffmpeg`). Recording loads the device, and one short of memory may kill the app while it runs.

For two devices playing in step, `check/sync.sh` starts both, collects their logs and runs `sync/compare.py`, the second player included:

```sh
samples/check/sync.sh <leader serial> <follower serial> 90 --es playlist mixed --ef volume 0
```

`check/device-report.sh` gathers what the device is: model, chip, Android version, memory, display modes, every decoder with the sizes and rates it declares, the WebView version, the app's version and memory, and the logs. Run it with `--verbose` before reproducing a problem, so the library's debug lines are kept, then without, and attach the archive to an issue. See [reporting a problem](../docs/signage/reporting-issues.md).

```sh
samples/check/device-report.sh --verbose
samples/check/device-report.sh
```

Set `ANDROID_SERIAL` to pick the device for `check.sh` and `record.sh`. With Claude Code, the `device-test` skill in `.claude/skills/` runs these and reads the results.

## Regenerating

You need ffmpeg with libx264, libx265, libvpx-vp9, libsvtav1, libopus and libmp3lame (Homebrew's `ffmpeg` has them all), and Pillow:

```sh
python3 -m venv .venv
```

```sh
.venv/bin/pip install -r samples/requirements.txt
```

```sh
.venv/bin/python samples/generate.py
```

`--only <id> ...` regenerates just those assets. The manifest is always rewritten. A full run takes about a minute. Text is drawn with the font bundled in Pillow, so the output doesn't depend on the fonts installed on the machine.
