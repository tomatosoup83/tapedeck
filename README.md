# Tapedeck

A Fabric client-side mod that shows the track currently playing on your Minecraft HUD:
**Apple Music** on macOS, **any MPRIS-capable media player** on Linux, or **any SMTC-capable
media player** on Windows.

```
┌───────────────────────────────┐
│ So Easy (To Fall In Love)     │
│ Olivia Dean                   │
│ 0:59 / 3:39                   │
└───────────────────────────────┘
```

The panel is anchored to any of the four screen corners (top-left by default), its border
is pink while playing and amber while paused (Hotwire Dark palette), and it fades in and
out as tracks come and go. It renders only the track metadata, so it never blocks the frame.

## How it works

All three platforms sit behind one interface (`NowPlayingSource`); everything above it — the
HUD, the immutable `NowPlayingInfo` snapshot, the play-position interpolation — is
platform-agnostic.

### macOS: Apple Music via AppleScript

1. A **supervisor thread** checks whether a process named `Music` is alive, using
   `ProcessHandle`. (`NSWorkspace` is not used — it does not list Music when the app runs
   headless or in a background session.)
2. If it is alive, a **single long-lived `osascript -l JavaScript` process** is spawned.
   The embedded JXA script loops forever, calling `playerState`, `currentTrack`,
   `playerPosition` and `duration` once per poll.
3. Each result is written as one `US`-delimited line to stdout via the `NSFileHandle`
   bridge. (JXA's `console.log` writes to *stderr*.)
4. A reader thread parses the lines into an immutable `NowPlayingInfo` record and
   publishes it through an `AtomicReference`.

### Linux: any MPRIS player via D-Bus

1. Players are found by well-known bus name: anything owning
   `org.mpris.MediaPlayer2.*`. A **single long-lived `busctl --user monitor` process**
   reports `PropertiesChanged`, `Seeked` and `NameOwnerChanged`, so while a track plays
   the mod does no work at all.
2. Several players can be on the bus at once, so one is **elected**: `Playing` beats
   `Paused` beats `Stopped`, then the configured `priority` order, then bus name. A
   browser's own player beats KDE's `plasma-browser-integration`, which usually
   re-exports the same audio. The incumbent is kept while tied, so the HUD cannot flap.
3. Every event triggers one `Properties.GetAll` per player. Note that `mpris:length` and
   `Position` are in **microseconds**, and that `xesam:artist` is an array.
4. `Position` is not signalled by the MPRIS specification, so the HUD interpolates
   between updates and the bridge re-reads the position every `resync-ms` while playing.
5. If `busctl monitor` cannot run — a Flatpak or other bus proxy may forbid monitoring —
   the bridge retries with backoff and then falls back to polling every `poll-ms`, which
   is exactly the macOS strategy.

Nothing here needs a native D-Bus binding: all bus access is short-lived `busctl`
processes, and the tiny JSON reader is part of the mod.

### Windows: any SMTC player via GSMTC

1. A **single long-lived Windows PowerShell 5.1 (`powershell.exe`) process** queries the
   built-in WinRT `GlobalSystemMediaTransportControlsSessionManager` API every `poll-ms`
   in-memory (no native DLLs or per-poll process spawns) and writes one UTF-8 JSON line per
   poll to stdout, parsed by the same `Json` reader used on Linux.
2. Windows exposes all active media sessions at once, so they go through the same
   `PlayerElection` policy as Linux: `Playing` beats `Paused` beats `Stopped`, then
   `priority`, then Windows' own `GetCurrentSession()`, then app ID. The incumbent stays
   pinned while tied.
3. Many Windows players (Spotify, Apple Music, UWP apps) freeze `TimelineProperties.Position`
   at `LastUpdatedTime` instead of updating it every second. The bridge extrapolates from
   `LastUpdatedTime` and `PlaybackRate` while playing, and ignores unset `1601-01-01`
   timestamps from players without timeline support.
4. The parent JVM PID is passed into the helper so it exits immediately if Minecraft is
   force-closed, and a watchdog restarts it if a hung media player ever stalls a query.

### Any platform: ListenBrainz fallback

Set `listenbrainz-user` (or type your name into the settings screen) and Tapedeck shows
whatever that ListenBrainz account is listening to whenever the local bridge has no track
to draw — music on your phone, a tablet, or another computer. A local player always wins,
so this never overrides what is actually playing on the machine running the game.

The fallback polls the public API at most once per second, which is ListenBrainz's stated
limit, and needs no token or account setup for a public profile. Two endpoints are tried
in order:

1. `playing-now` — what the account is playing this instant. Only scrobblers that report
   the start of playback submit this, and submitting is optional.
2. `listens?count=1` — the most recent finished listen. ListenBrainz timestamps that with
   the *start* of playback, so a listen whose age is still within its own duration counts
   as playing.

That second path is why this is a fallback rather than an equal to a local bridge: for
clients that only report completed listens, the panel shows the **previous** track until
the current one ends, and there is no pause state at all — ListenBrainz reports playing or
nothing. The panel's timecode is measured from the listen timestamp rather than read from
a player position, so it can drift by a second or two.

## Requirements

- macOS, Linux (Wayland and X11 are both fine; nothing touches the display server), or
  Windows 10 (1809+) / Windows 11
- Minecraft 26.3 with Fabric Loader 0.19.5+
- Java 25
- macOS: Apple Music installed
- Linux: systemd (`busctl`) and a player that speaks MPRIS — Firefox, Chromium, VLC,
  Spotify, Cider, mpv with `mpv-mpris`, …
- Windows: Windows PowerShell 5.1 (built in) and any player that reports to System Media
  Transport Controls — Spotify, Apple Music (Microsoft Store), Cider, Tidal, VLC, Chrome,
  Edge, Firefox, …

## Building

```bash
./gradlew build   # jar lands in build/libs/
./gradlew test    # parser, config and player-election tests
```

## Configuration

`config/tapedeck.properties` is written with commented defaults on first launch:

```properties
# Playing beats Paused; then this order; then the bus name.
priority = firefox, vlc

# Never mirror these. Useful for a phone surfaced by KDE Connect, or for
# plasma-browser-integration duplicating a browser's own player.
ignore = kdeconnect, plasma-browser-integration

# Property re-read interval when the signal monitor is unavailable (ms).
poll-ms = 1000

# How often to correct the interpolated position while playing (ms).
resync-ms = 5000

# auto: signals with a polling fallback; monitor: signals only; poll: timer only.
mode = auto

# HUD size, as a percentage of the default layout (50-200).
hud-size = 100

# Start with the panel hidden (also toggled in game).
hud-hidden = false

# HUD corner: top-left, top-right, bottom-left, or bottom-right.
hud-position = top-left

# ListenBrainz user to mirror when no local player is reporting a track. Leave
# blank to turn the fallback off.
listenbrainz-user =
```

Entries match case-insensitively against the player ID: on Linux the D-Bus bus name (so
`firefox` matches `org.mpris.MediaPlayer2.firefox.instance_1_135`), and on Windows the
`SourceAppUserModelId` (so `spotify`, `chrome`, or `applemusic` match `Spotify.exe`,
`chrome.exe`, or `AppleInc.AppleMusicWin_...`). Ignore entries may be regular expressions;
a malformed one is treated as a literal.

## Commands and keys

All commands are client-side, so they work in single-player and on any server without
permissions:

```
/tapedeck                         show state, position and size, plus usage
/tapedeck toggle                  hide or show the HUD (saved)
/tapedeck position                show the current HUD corner
/tapedeck position <corner>       move the panel (top-left, top-right, bottom-left, bottom-right)
/tapedeck size                    show the current size
/tapedeck size <percent>          resize the panel (50-200), applied immediately and saved
/tapedeck config                  open the Tapedeck settings screen with a live corner preview
```

`size` is a zoom around the active corner: the margin from the adjacent screen edges stays
fixed and the panel grows inward. `size 100` restores the default.

If **Mod Menu** is installed, the same settings screen also opens from the **Config** button
on Tapedeck in the Mods list.

The toggle also has a key binding — **F8** by default — listed under
**Options -> Controls -> Tapedeck**. Rebind, clear, or add a second binding the same way
as any vanilla key; the command and the key share one saved flag, so they never disagree.

## Diagnosing Linux playback

`scripts/mpris-probe.sh` prints exactly what the bridge would see, including its verdict:

```bash
./scripts/mpris-probe.sh              # every player, plus the one Tapedeck would mirror
./scripts/mpris-probe.sh --playing    # one tab-separated line, scriptable
./scripts/mpris-probe.sh --watch      # stream the signals the bridge subscribes to
./scripts/mpris-probe.sh --json       # raw properties, for bug reports and fixtures
```

## Troubleshooting on Linux

- **Probe lists nothing while audio plays.** Firefox and Chromium register MPRIS only
  while a media session is live, and abandon it when playback ends. If a page never
  creates a session, nothing is exported; muted or blocked-autoplay tabs produce none.
- **Apple Music in a browser** may need Widevine, and its web player commonly reports no
  duration — Tapedeck then shows elapsed time only (`0:59`) instead of a total.
- **mpv** needs the `mpv-mpris` plugin; `mpd` needs `mpd-mpris`. Players without MPRIS
  are invisible to the mod.
- **Flatpak launchers** may not see the session bus at all, and may forbid monitoring; the
  bridge logs the reason and falls back to polling.
- **Phone media** mirrored by KDE Connect can win the election. Add `kdeconnect` to
  `ignore`, or pin your player in `priority`.

## Diagnosing Windows playback

`scripts/gsmtc-probe.ps1` prints what the Windows bridge sees, including its verdict:

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\gsmtc-probe.ps1            # every session + verdict
powershell -ExecutionPolicy Bypass -File .\scripts\gsmtc-probe.ps1 -Playing   # one tab-separated line
powershell -ExecutionPolicy Bypass -File .\scripts\gsmtc-probe.ps1 -Watch     # stream live updates
powershell -ExecutionPolicy Bypass -File .\scripts\gsmtc-probe.ps1 -Json      # raw NDJSON frame
```

## Troubleshooting on Windows

- **Finding a player's ID for `priority` / `ignore`.** Run `scripts/gsmtc-probe.ps1` while
  audio is playing and check the app ID in brackets. Desktop apps usually look like
  `Spotify.exe` or `chrome.exe`, Microsoft Store apps use a UWP AUMID like
  `AppleInc.AppleMusicWin_nzyj5cx40ttqa!App`, and Firefox reports an installation hash
  (such as `308046B0AF4A39CB`).
- **Probe lists nothing while audio plays.** Make sure the player integrates with Windows
  System Media Transport Controls (pressing a media key or opening the volume flyout should
  show the track). Some classic players (Foobar2000, MusicBee) need a SMTC plugin, and
  browsers only create a session while media is actively playing in an unmuted tab.
- **Windows N / KN editions.** WinRT media control APIs require the optional **Media Feature
  Pack** (Settings → System → Optional features). Without it, the mod logs a one-time
  warning and stays inactive.
- **PowerShell 7 (`pwsh.exe`).** The mod explicitly runs built-in Windows PowerShell 5.1
  (`powershell.exe`), because .NET 5+ removed WinRT type projection. Run `gsmtc-probe.ps1`
  with `powershell`, not `pwsh`.

## macOS automation permission (TCC)

The first time the mod talks to Music.app, macOS shows an automation consent dialog. If
you dismiss it, no track will ever appear and the log will say so.

The grant is attached to **whatever launched the JVM** — Terminal, IntelliJ, Prism
Launcher — not to Minecraft itself. So switching launchers means re-granting the
permission.

To fix a denial: **System Settings → Privacy & Security → Automation**, find your
launcher, and enable "Music".

If you launch from a terminal in an SSH session or a headless context, the dialog cannot
appear at all; run the game from a logged-in GUI session.

## Limitations

- Text only. Album art is not drawn yet; on Linux `mpris:artUrl` is already a local file,
  so it is the obvious next feature.
- No transport controls (play/pause/next). MPRIS exposes them, so a Linux-only first pass
  would be cheap.
- Playback position is interpolated between updates rather than queried per frame.
- HUD sizes above 100% resample Minecraft's bitmap font, so text is slightly softer at
  non-integer scales; 100% is pixel-exact.
- Radio streams with no metadata show nothing.

## Layout

```
src/main/java/dev/tapedeck/
  TapeDeckMod.java          client entrypoint; picks a source, registers the HUD element
  music/
    NowPlayingSource.java   the platform seam (start / snapshot / diagnostics / close)
    SourceFactory.java      macOS, Linux, Windows, or unsupported
    AppleMusicSource.java   macOS: process supervision, osascript lifecycle, line parsing
    MprisSource.java        Linux: busctl monitor, polling fallback, player tracking
    MprisPlayer.java        one MPRIS player's properties (microseconds preserved)
    GsmtcSource.java        Windows: PowerShell 5.1 WinRT GSMTC helper and watchdog
    GsmtcSession.java       one Windows GSMTC session + LastUpdatedTime extrapolation
    MediaPlayer.java        shared player view for Linux/Windows multi-player election
    PlayerElection.java     which player to mirror when several are active
    TapedeckConfig.java     config/tapedeck.properties
    HudPosition.java        screen corner enum and edge-anchored coordinate math
    Json.java               minimal JSON reader for busctl and GSMTC JSON output
    NowPlayingInfo.java     immutable snapshot + play-position interpolation
  hud/
    NowPlayingHud.java      layout, corner anchoring, preview and drawing
    TapedeckConfigScreen.java  in-game settings UI (position, visibility, size, live preview)
  compat/
    ModMenuIntegration.java optional Mod Menu config-screen entrypoint
src/test/java/dev/tapedeck/music/
  HudPositionTest.java  JsonTest.java  MprisPlayerTest.java  GsmtcSessionTest.java
  PlayerElectionTest.java  TapedeckConfigTest.java
scripts/
  mpris-probe.sh            diagnose the D-Bus side of the Linux bridge
  gsmtc-probe.ps1           diagnose the GSMTC side of the Windows bridge
```

## Tuning

`resync-ms` trades timecode accuracy against bus traffic; the default keeps the panel
correct to well under a second while costing one property read every five seconds.
`poll-ms` only matters when signal monitoring is unavailable. Going much below 500 ms
gains nothing, because players update their own position at roughly 1 Hz anyway.

## License

MIT
