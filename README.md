# SurfWhack

A lean Android TV app (built for the **Amazon Fire TV Stick 4K**) for casually flicking
through **Redgifs** or **4chan** clips and images with the remote (switch with Menu → 🌐 Source). No account needed.

## Controls

**Full-screen view (the main Explore page)**

| Remote | Does |
| --- | --- |
| ▼ / ▲ | next / previous |
| ▶ | more from this clip's creator |
| ◀ | back to where you were (on the Explore page: opens the menu) |
| OK | actions: ♡ favourite, ☆ follow creator, more from @creator, # niches…, 🚫 not interested…, grid view, mute, auto-scroll, menu |
| hold OK | quick favourite |
| ⏯ / ⏪ / ⏩ | pause, seek ±10 s |
| hold ⏯ | **quick hide**: stops everything and blanks the screen (locks if a passcode is set) |
| ☰ | menu |

**Grid view**: OK opens an item full screen. Hold OK (or ☰) for actions. ◀ on the first
column goes back or opens the menu.

**Niches & creators** (menu → Niches & creators): there's a search box at the top. Followed
niches and creators come first, then trending niches and all niches (most popular first).
When you search, you get a "search clips" row, then matching creators and niches.
OK opens one. Press ▶ to reach the ☆ button and OK to follow it (⏯ or ☰ also follows).

**Menu** (◀ on the Explore page, or ☰)

- Explore / Niches & creators / Favourites / **History** (recently watched)
- **Hide clips I've seen** (on by default, Explore only)
- **Shuffle** for Favourites and the Following-only Explore page
- **Hidden**: everything you marked "not interested" (creators, niches, tags). Choose an
  entry to show it again, or add a tag to hide.
- **Following only**: the Explore page only shows your followed niches and creators,
  interleaved. When it's off, Explore shows Redgifs trending.
- **Show**: videos & images / videos only / images only
- **View**: full screen or grid
- **Sort**: trending / top week / top month / top all time / newest
- **Fill screen**: zoom to fill the TV (crops portrait clips) instead of black bars
- **Quality**: HD or SD
- **Auto-scroll**: when a clip ends, move to the next one. Images move on after the
  **Image time** (3–60 s, default 7 s).
  Off = clips loop. Also on the OK action bar.
- Start muted
- **Passcode**: set a 4–8 digit code. When one is set, the app asks for it every time it's
  opened or brought back from the background. Use the on-screen keypad (or number keys if
  your remote has them). Change or remove it here after entering the current code. With no
  passcode set, the app opens straight away.

- **Auto-lock when idle** (5–60 min without a button press; needs a passcode)
- **Sleep timer** (15–120 min): stops playback and blanks or locks the screen
- **Pick up where I left off**: reopens the feed and clip you were watching
- **Backup & restore**: while this screen is open, the TV shows an address like
  `http://192.168.1.20:8080/abc123/`. Open it on a phone or computer on the same Wi-Fi to
  download a backup file, or upload one to restore. Restoring merges and never deletes.
  (If your VPN app blocks local network access, allow LAN traffic in its settings.)
- Clear watch history

Favourites, follows and the passcode are stored on the device only. The passcode is kept
as a salted hash, not the digits. After 5 wrong attempts the keypad locks for 30 seconds.
If you forget it, clear the app's data in Fire TV settings (this also clears favourites).

## Install on a Fire TV Stick

The latest build of `main` is always at [`apk/SurfWhack.apk`](apk/SurfWhack.apk), committed
automatically after each build. For the Fire TV *Downloader* app, use
`https://raw.githubusercontent.com/matt159/surfwhack/main/apk/SurfWhack.apk`. This only
works while the repository is **public**, because Downloader can't log in to GitHub.

1. Every push builds an APK with GitHub Actions. Open the repo's **Actions** tab, pick
   the latest *Build APK* run and download the `SurfWhack-apk` artifact. It's a zip
   containing `SurfWhack.apk`.
2. On the Fire TV, go to *Settings → My Fire TV → Developer options*. Turn on
   **ADB debugging** and allow installs from unknown apps (for the Downloader app, if you
   use it).
3. Install it one of two ways:
   - Run `adb connect <fire-tv-ip>:5555`, then `adb install -r SurfWhack.apk`.
   - Put the APK somewhere reachable by URL and install it with the *Downloader* app.

All builds are signed with the same key (`app/debug.keystore`), so newer builds install
over older ones and keep your favourites.

### Updates

When the app opens (at most every 6 hours) it reads `apk/version.json` from `main`. If
there's a newer build it offers to install it: it downloads the APK, then Fire TV shows its
install screen, where you press **Install**. The first time, Fire TV asks you to allow
SurfWhack to install apps. Menu → ⬆ Check for updates checks straight away, and
Menu → 🔔 turns the check on start off.

To build locally, run `./gradlew assembleRelease`. It needs the Android SDK and JDK 17.

## How it talks to Redgifs

It uses the same web API the Redgifs website uses (`api.redgifs.com/v2`), with an
anonymous temporary token. The token is tied to your IP address, so the app fetches a new
one automatically if it's rejected (for example after your VPN changes server).

Some US states have adult-site age-verification laws. If Redgifs refuses access, switch
your VPN to a server in a different state.

## 4chan source

Menu → 🌐 Source switches between Redgifs and 4chan. With 4chan:

- Explore shows /gif/ and /wsg/, or your followed boards when "Following only" is on.
- Menu → Boards lists every board; follow some with ☆.
- A board's feed goes through its threads one at a time, showing every file posted in each.
  ▶ on a clip opens the whole thread.
- Sort: Hot = bump order, New = newest threads, Top = threads with the most files.
- Search matches thread subjects and opening posts on your followed boards (or /gif/ and /wsg/).
- Threads can't be followed because they expire within hours. Favourites keep working
  until 4chan deletes the file.
- It uses the official read-only API (`a.4cdn.org`) at one request a second, per 4chan's
  rules, so a new thread takes a moment to load.

## Performance notes (Fire TV Stick 4K)

- One shared ExoPlayer, so only one hardware decoder is in use. Small buffers for a fast
  start.
- While a clip plays, the first ~2.5 MB of the next two clips are downloaded into a 300 MB
  on-disk video cache, so ▼ starts almost instantly and ▲ / rewatching doesn't re-download.
- Plain MP4s from Redgifs' CDN. SD quality is available if your connection struggles.
- Images are decoded at 1920×1080 at most, RGB-565 where possible. The next items are
  prefetched.
- Holding ▼ only shows thumbnails until you stop, so fast scrolling doesn't start a decode
  per item.
- R8-minified release build.
