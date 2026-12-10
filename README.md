# SurfWhack

A lean Android TV app (built for the **Amazon Fire TV Stick 4K**) for casually flicking
through videos and images from Reddit — including **Redgifs** links — with the remote.

## Controls

**Full-screen view (the main Explore page)**

| Remote | Does |
| --- | --- |
| ▼ / ▲ | next / previous media |
| ▶ | more from this item's subreddit |
| ◀ | back to where you were (on the Explore page: opens the menu) |
| OK | actions: ♡ favourite, ☆ star subreddit, more from r/…, grid view, mute, menu |
| hold OK | quick favourite |
| ⏯ / ⏪ / ⏩ | pause, seek ±10 s |
| ☰ | menu |

**Grid view** — OK opens an item full screen, hold OK (or ☰) for actions,
◀ on the first column goes back / opens the menu.

**Subreddits page** (menu → Subreddits) — search box at the top, popular subreddits
(or search results) below, starred ones first. OK opens a subreddit's media;
▶ to the ☆ button then OK (or ⏯ / ☰) stars it.

**Menu** (◀ on the Explore page, or ☰)

- Explore / Subreddits / Favourites
- **Starred only** — the Explore page only shows media from your starred subreddits
  (otherwise it shows r/popular)
- **Show** — videos & images / videos only / images only
- **View** — full screen or grid
- **Sort** — hot / top today / top week / top all / new
- Auto-advance (slideshow), start muted, NSFW

Favourites and starred subreddits are stored on the device.

## Install on a Fire TV Stick

1. Every push builds an APK with GitHub Actions: open the repo's **Actions** tab, pick
   the latest *Build APK* run and download the `SurfWhack-apk` artifact (a zip
   containing `SurfWhack.apk`).
2. On the Fire TV: *Settings → My Fire TV → Developer options* → turn on
   **ADB debugging** and allow installs from unknown apps (for the Downloader app, if used).
3. Either
   - `adb connect <fire-tv-ip>:5555` then `adb install -r SurfWhack.apk`, or
   - put the APK somewhere reachable by URL and install it with the *Downloader* app.

All builds are signed with the same key (`app/debug.keystore`), so newer builds install
over older ones and keep your favourites.

To build locally: `./gradlew assembleRelease` (needs the Android SDK, JDK 17).

## Reddit access

No API key, app registration or account is needed. The app reads Reddit the way a
browser does:

1. the `.json` version of normal pages on `www.reddit.com`,
2. the same on `old.reddit.com` if www refuses,
3. the subreddit's `.rss` feed if both refuse.

When a source gets blocked it is skipped for 10 minutes. The RSS fallback has less detail:
galleries and GIFs are skipped, and since RSS carries no NSFW flag, only Redgifs links
are treated as NSFW while it's in use. Subreddit search needs one of the JSON sources;
if both are blocked you can still type an exact subreddit name and open it directly.

## Redgifs

Posts linking to redgifs are resolved through Redgifs' public API at play time. Most
Redgifs content is marked NSFW on Reddit, so turn on *Menu → NSFW* to see it.

## Performance notes (Fire TV Stick 4K)

- One shared ExoPlayer (one hardware decoder in use), small buffers for fast start.
- Reddit videos are played via HLS (with sound); GIFs are played as MP4, never decoded as GIF.
- Images are fetched at ≤1920 px from Reddit's preview renditions, decoded to 1920×1080
  max, RGB-565 where possible; the next items are prefetched.
- Holding ▼ only shows thumbnails until you stop, so fast scrolling doesn't start a decode per item.
- R8-minified release build.
