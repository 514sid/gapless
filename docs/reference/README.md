# API reference

What each part of the library does and how to use it. For advice on building a signage player with it, see the [signage guide](../signage/README.md).

| Page | Covers |
| --- | --- |
| [Installation](installation.md) | Maven coordinates, the move from `io.github.514sid`, GitHub Packages and JitPack |
| [`GaplessController`](controller.md) | Starting, staging and cutting assets, and reading what plays |
| [`GaplessPlayer`](player.md) | The composable, its video, web and image options, `GaplessDecoders`, and video resolution |
| [`GaplessAsset`](assets.md) | Videos, images, pages, the app's own Compose content and TV inputs |
| [`GaplessEvent`](events.md) | What the library reports, cut ids, and deciding when to cut with `Ready` |
| [Failure handling](failures.md) | Retries, rebuilt players, and resuming a long clip after a restart |
| [Several players](players.md) | Several things on screen at once, layout changes, and sharing video decoders |
| [Synced playback](sync.md) | Cuts at a time on a shared clock, timed layout changes, and a video's own timeline |
| [Shuffle](shuffle.md) | Shuffling a playlist in the app, reshuffled every cycle |
| [Background audio](audio.md) | Music and announcements on a channel of their own |
| [Web pages](web.md) | Viewports, scripts, readiness, and HTML apps |

## How it works

Each media type uses a different strategy to eliminate the gap:

Video uses two ExoPlayers, each drawing to its own `TextureView`. While one plays, the other loads the next clip and waits, paused, on its first frame, already sized to the clip's shape. The cut swaps which view is visible in one UI frame and clears the old player, so nothing is copied or resized on screen. On a device that can't open a second decoder, the player switches to hard cuts: the outgoing clip's last frame stays up while the next clip's decoder opens.

Images maintain two Coil slots (A and B) in the Compose hierarchy at all times. While one slot is visible, the other enqueues the next image with Coil in the background. On transition, the active slot index flips. Both slots stay composed so Coil keeps the decoded bitmap warm.

Web pages keep two WebView instances (A always-on, B created lazily). While one is visible, the other loads the next URL. On transition, the active slot flips and the previous WebView is either blanked (`about:blank`) or destroyed, so only one view holds live content at a time.
