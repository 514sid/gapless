# Tested devices

What gapless does on each device it has been run on: how cuts look, which video path to use, what the chip can decode, a config to start from, and what goes wrong. The numbers come from the device scenarios (`devicetest/run.py`, see [device-scenarios.md](../device-scenarios.md)) or, where noted, from the sample app's checks (`samples/check/check.sh`). Each device with a scenario run has a page of its own with every number.

| Device | Chip | Android | Video cuts | Last checked |
| --- | --- | --- | --- | --- |
| [Amazon Fire TV Stick 4K](#amazon-fire-tv-stick-4k) | MediaTek MT8696 | 11 | Seamless, two layers too | 2026-12-12 |
| [Xiaomi TV Stick 4K](#xiaomi-tv-stick-4k) | Amlogic S4 | 11 | Seamless, two layers too | 2026-12-12 |
| [TCL Smart TV (G13)](#tcl-smart-tv-g13) | MediaTek T56 | 14 | Seamless; hard cuts with two layers | 2026-12-12 |
| [X88 Mini 14](#x88-mini-14) | Rockchip RK3528 | 14 | Seamless | 2026-12-11 |
| [MBOX](#mbox) | Allwinner H616 | 10 | Seamless | 2026-12-11 |

How to read the figures below:

- **Late** is how long after a cut was due the new clip's first frame was on screen, as the median and the 95th percentile. A seamless cut on TextureView lands within a refresh or so.
- **Hard cut** means the outgoing clip holds its last frame while the next clip's decoder opens, because the device can't run the two decoders together.

On every device here TextureView cuts are closer to their time than SurfaceView cuts, so TextureView, the default, is the one to start with. SurfaceView is for apps whose video sits next to busy pages; see the README's notes on `surfaceView`.

## Amazon Fire TV Stick 4K

Model AFTKM, MediaTek MT8696, Fire OS on Android 11. Checked on a 1080p display at 60 Hz. [All numbers](amazon-aftkm.md).

What works:

- Seamless cuts on TextureView, 11 ms late at the median and 12 ms at the 95th percentile. Cuts a second apart, cuts with sound, and two layers side by side are seamless too.
- SurfaceView cuts are seamless but land about 78 ms late, and with mixed codecs it drops frames (about 190 a minute go unshown).
- 60 fps on SurfaceView shows 93% of its frames. Before the library handed frames to a SurfaceView 100 ms early, HEVC and VP9 at 60 fps showed about a fifth of them.
- Hard cuts, when forced, take about 260 ms.
- `reuseDecoder` plays files that share a format on one decoder, on time.
- Pages and images, including animated ones; a page's sound stops at its cut.
- Hardware decoders for H.264, HEVC, VP9 and AV1, and Dolby Vision.

Config to start from: the defaults.

Known issues:

- Don't use SurfaceView on it. Each clip that plays on a SurfaceView loses 1 to 2 MB of video memory, and the memory stays lost after the app is stopped, until the device reboots. A 25-minute run with a cut every few seconds lost about 400 MB, and a longer one left the device killing apps for memory. The trigger is in Media3: a player whose decoder starts with no surface and is given a SurfaceView later, which is how the library stages the next clip on a SurfaceView. A plain player given its surface before it starts doesn't leak. `reuseDecoder` doesn't avoid it when the clips change format, since each new decoder is staged the same way. TextureView, the default, doesn't leak. Reported as [androidx/media#3634](https://github.com/androidx/media/issues/3634); issue #148 tracks it here.
- After the device has been up for a long time it can start playing with under 200 MB free, and Android then kills the app for memory. A reboot clears it. Recording the screen while playing has the same effect.
- Its HEVC decoder throws when stopped after a clip beyond its capabilities was refused. The library releases it anyway; before that was fixed the decoder's release went unreported.
- 4K wasn't checked: the display had no mode above 1080p, so the scenarios left the 4K clips out.

## Xiaomi TV Stick 4K

Model MiTV-AYFR0, Amlogic S4, Android 11, 2 GB. Checked on a 1080p display at 60 Hz. [All numbers](xiaomi-mitv-ayfr0.md).

What works:

- Seamless cuts on TextureView, 3 ms late at the median and 4 ms at the 95th percentile. Cuts a second apart, sound, and two layers side by side are seamless too: it runs four decoders at once.
- SurfaceView cuts are seamless but about 96 ms late, and the outgoing clip's last frame stays up about 400 ms longer than it should at the 95th percentile. With sound or mixed codecs it drops many frames. Use TextureView here.
- 60 fps on SurfaceView shows 94% of its frames; before the library handed frames to a SurfaceView 100 ms early, VP9 at 60 fps showed about a quarter of them.
- Hard cuts, when forced, take about 250 ms on TextureView and 325 ms on SurfaceView.
- 4K HEVC plays, and two 4K HEVC decoders ran side by side when the 4K limit was lifted. With the default `maxLargeVideoDecoders = 1`, cuts between 4K clips are hard cuts.
- Hardware decoders for H.264, HEVC, VP9 and AV1 at 1080p.

Refused, with an error naming the format:

- 4K H.264, since its H.264 decoder declares 1080p.
- 4096x2160 HEVC, which its HEVC decoder declares it can't play.

Config to start from: the defaults. `maxLargeVideoDecoders = 2` gives seamless cuts between 4K clips; it held up in a short check, not a soak.

Known issues:

- On SurfaceView the first frame after a hard cut can be on screen for only a few milliseconds ([#115](https://github.com/Screenly-Labs/gapless/issues/115)).

## TCL Smart TV (G13)

MediaTek T56, Android 14, about 1 GB of memory, two hardware video decoders. Checked on its own 1080p panel at 60 Hz. [All numbers](tcl-smart-tv.md).

What works:

- Seamless cuts on TextureView, 6 ms late at the median and 16 ms at the 95th percentile, including cuts a second apart and with sound.
- SurfaceView cuts are seamless and smooth but about 97 ms late, and 153 ms with sound.
- Hard cuts, when forced, take about 260 ms.
- `reuseDecoder` plays files that share a format on one decoder, on time.
- Pages and images, including animated ones; a page's sound stops at its cut.
- Hardware decoders for H.264, HEVC, VP9 and AV1.

Two layers of video need four decoders and it has two, so each layer falls back to hard cuts, about 310 ms late on TextureView. The library finds this out on the first cut, says so with a `Recovered` event, and plays on.

Config to start from: the defaults for one layer. With two layers of video, `maxVideoDecoders = 2` makes the layers share the two decoders instead of finding the limit by failing.

Known issues:

- Video on TextureView next to busy pages on another layer stutters (about 370 stutters a minute in the two-layer pages scenario). SurfaceView isn't slowed down by pages.
- About one frame is still lost after a hard cut on TextureView ([#115](https://github.com/Screenly-Labs/gapless/issues/115)).
- 4K wasn't checked: the panel has no mode above 1080p.

## X88 Mini 14

Rockchip RK3528, Android 14, 2 GB, on a 1080p display. Checked with the sample app's normal check (`check.sh normal`) on 2026-12-11, before the fixes from #105 on, and not rechecked since.

What works:

- Seamless cuts on TextureView and SurfaceView, about 40 ms late at the median and 200 ms at the 95th percentile. One-second clips on SurfaceView are slower, 148 ms at the median against 42 ms on TextureView.
- Sound, two layers, layouts.
- An 8-hour soak on TextureView, muted, with the soak playlist: 5537 assets started with no crashes, ANRs, restarts, low-memory kills, hard cuts, lost decoders or stalls. Cuts 7 ms late at the median, 18 at the 95th percentile and 30 at the 99th. Player memory flat at 91 to 103 MB, with no climb in codecs or open files; the WebView renderer grew from 130 to 191 MB over 5 hours, then settled at about 175. Player CPU 53% of one core.
- Synced playback ran with the MBOX below, but on different hardware, so the figures (7 ms apart at the median) say little about sync between like screens.
- Peak player memory about 120 to 130 MB in the normal check.

Known issues:

- No AV1 decoder that handles 1080p, so AV1 clips are refused.

## MBOX

Allwinner H616, Android 10, 4 GB, on a 720p display. Checked with the sample app's normal check on 2026-12-11, before the fixes from #105 on, and not rechecked since.

What works:

- Seamless cuts on TextureView and SurfaceView, about 25 ms late at the median and under 100 ms at the 95th percentile everywhere.
- Sound, two layers, layouts, synced playback.
- An 8-hour soak on TextureView, muted, with the soak playlist: no crashes, ANRs, restarts, low-memory kills, hard cuts, lost decoders or stalls. Cuts 8 ms late at the median, and 28 ms at the 95th percentile in a 15-minute rerun with a larger log buffer. Available memory settled at about 2.45 GB after the first 2 hours. Native heap (17 to 21 MB) and the hardware codec process (14.5 to 17 MB) grew slowly, about 0.5 and 0.3 MB an hour; a 24-hour soak would show whether they level off. Player CPU 63% of one core.

Known issues:

- No AV1 decoder that handles 1080p, so AV1 clips are refused.
- Its log buffer is 4 MiB, and the vendor codec and graphics services fill it, so Android pruned thousands of the player's own lines in a soak. The check scripts now raise it to 16 MiB; an app that reads its own logs on this box should do the same.
- An earlier measurement found a video-to-video cut holding about 150 ms and dropping 3 frames ([#62](https://github.com/Screenly-Labs/gapless/issues/62)); the normal check above didn't show it.
- The sample's check scripts couldn't read its memory figures.

## Adding a device

Run the scenarios on it with `devicetest/run.py --publish`, which writes its page next to this file, then add its row and a section here: what works, the config to start from, and what goes wrong. [device-scenarios.md](../device-scenarios.md) explains each number.
