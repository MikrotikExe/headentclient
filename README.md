<p align="center">
  <img src="banner.png" alt="Headent Client" width="100%">
</p>

<p align="center">
  <img src="https://img.shields.io/badge/platform-Android%20%7C%20Android%20TV-3ddc84" alt="Platform">
  <img src="https://img.shields.io/badge/built%20with-Kotlin%20%C2%B7%20Compose%20%C2%B7%20libVLC%20%C2%B7%20ExoPlayer-7f52ff" alt="Built with">
  <img src="https://img.shields.io/badge/languages-31-1d9e75" alt="Languages">
  <img src="https://img.shields.io/badge/license-MIT-blue" alt="License">
</p>

# Headent Client

Android client for [Tvheadend](https://tvheadend.org/) — live TV, EPG, recordings (DVR)
and radio, built for **Android TV boxes and phones**. Written in Kotlin Multiplatform with
Jetpack Compose, libVLC and ExoPlayer.

> **Disclaimer:** Headent Client is an independent client application and is **not** an
> official product of the Tvheadend project. The app contains **no** TV channels or
> media content — it only connects to a Tvheadend server that **you** have access to and
> configure yourself. A running Tvheadend server and valid credentials are required.

## Features

- Live TV from your Tvheadend server (HTTP and HTSP)
- **Two players** — VLC (the default) and, as an experimental choice, ExoPlayer, which uses
  the device's own decoders; chosen separately for live TV and for recordings, and VLC takes
  over by itself when ExoPlayer cannot play something
- EPG grid (TV guide) with fast scrolling and instant now/next from cache; the guide is
  kept current by the server while the app runs
- **Search in the TV guide** — the whole guide on the server, in titles or in descriptions
  too, ignoring case and diacritics
- **Recording (DVR):** schedule and cancel from the guide, a programme detail or
  the player; stop running recordings and delete finished ones from the archive
- **Recording timers** (optional) — scheduled recordings, rules by programme guide and
  timers by time, and *Record series* in the programme detail
- **Recording indicators:** badges for recording / recorded / scheduled, and a red
  dot on channels currently being recorded
- **DVR profile per server** — choose which recording profile the server uses,
  or leave it to the server
- Recording playback with resume (ask, continue without asking, or always from the
  beginning) and a categorized archive — series, genre groups, an
  optional *By profile* view, and *Recording now* that plays from the start while the
  recording is still running
- **Large archives** — recordings by pages (50 / 100 / 200 / All); over the HTTP API the
  server does the title search and the per-channel lists, and memory stays low even with
  tens of thousands of recordings
- **Resume position shared through the server** — stored in the same `playposition`
  field Kodi / pvr.hts uses, so playback continues on another device
- **Download recordings** to the device and play them without a connection to the
  server (Wi-Fi only by default; on TV boxes optionally to an external disk)
- **Commercial breaks** from Comskip marked on the seek bar, with an offer to skip or
  automatic skipping, also in a recording that is still being made (HTSP); the skip button
  comes back with the control bar during a break and shortly before it
- Optional **archive by server folders**, and a red **REC** mark with a progress line on
  recordings in progress
- **Server connection limit** — the app closes its connection as soon as playback ends and
  holds no connection in the background, with the screen off or during the screensaver,
  so an account limited to one connection is free for another device right away
- Seeking inside recordings and the archive — drag the bar, or move a marker in 30 s
  steps with the remote (holding an arrow accelerates and scales with the recording's
  length; the jump happens once, when the button is released)
- Timeshift on live TV over HTSP (pause and skip within the server's buffer)
- Audio tracks labeled by language (not generic "Track 1 / 2 / 3")
- DVB subtitle support with a dedicated renderer; closed captions over HTSP
- **Subtitle preferences** — preferred languages in order of priority, automatic
  switch-on, and the choice remembered per channel and per programme (series)
- Compact, scrollable audio/subtitle picker (tuned for TV remotes)
- **Radio channels**, told apart from TV by DVB service type (as Kodi does),
  with tag filtering and a remembered group; stations have their own guide, a
  now-playing line with progress and *Next*, favourites, hidden stations and
  numbering from 1 in the order shown; radio can keep playing in the background with a
  media notification (previous/next station)
- **Start with the last channel (TV)** — resumes the channel or radio station you
  were last watching, with the full channel list and groups loaded
- **Teletext** (EN 300 706) decoded by the app itself, over HTSP and HTTP — colour,
  mosaic graphics, subpages, Fastext links, all European character sets and accented
  capitals sent as page enhancements; teletext subtitle pages over HTSP; remote or
  touch controls
- **Favourites row on the Android TV home screen** — a row of favourite channels with
  picons and now/next programme, published through the TV provider like Netflix or
  YouTube rows; OK starts the channel.
- **Favourites as launcher shortcuts** — favourite channels are published as app
  shortcuts with their picon (long-press the app icon on a phone; launchers such as
  Projectivity show them as tiles on Android TV); `headentclient://channel/<uuid>`
  deep links open the player on any channel.
- **Favourites in your order** — numbered 1…n inside the Favourites group,
  reorderable with the remote on TV and by dragging on the phone; the group is
  remembered after a restart and used by the player
- **Hidden channels** can be brought back from the *Hidden channels* group in the player
- Picons (channel logos)
- Channel switching by number (including numbers such as 2.1), channel list, zapping
- Optional technical stream details in the player info window (codec, resolution,
  decoder, service, mux, adapter, signal)
- **Colour and media keys on TV remotes** — red opens Channels, green Radio, yellow the
  Archive and blue Settings from anywhere in the app (inside teletext they follow Fastext);
  STOP, PLAY/PAUSE, rewind/fast-forward and next/previous work in the player, in recordings
  and in the timeshift buffer
- **Options that are off by default** — switch a channel with a single OK, let the TV home
  tiles open the channel list right away, and pick the recording profile for each recording;
  recording can also be started from the player's channel list (hold OK)
- A [remote control guide](https://headentclient.com/remote.php) on the website explains
  every key, screen by screen, for both the modern and the classic interface
- Optional parental lock with PIN (configurable grace period, scope: channels / settings)
- **Hardware decoding straight to the screen** — on TV boxes interlaced HD is
  deinterlaced by the chip, without combing and with a low load; decoding mode
  automatic / decoding only / off
- Deinterlacing (automatic or manual: Bob, Yadif, Yadif 2x, X)
- Audio output options: passthrough to TV/AVR on Android TV, OpenSL ES mode on phones
- **Display refresh rate on TV boxes** — automatic by channel (the app measures the frame
  rate when the stream does not state it), 50 Hz, 60 Hz, 24 Hz or unchanged
- Optional modern UI mode (home screen, player and navy/teal theme) — classic look remains the default
- Multiple servers, backup & restore of settings
- **Add a server to a TV from a phone** — the TV shows a QR code, the phone that already
  has the server scans it and sends the entry over the local network
- Optional clock in the corner of the picture while watching
- Optimized for Android TV / set-top boxes (D-pad remote) and phones, including
  recovery from standby on Amlogic boxes (sound comes back, no freezes)
- Runs on Android Automotive OS as a parked video app
- Localized into 31 languages (see below)
- No ads, no tracking, no telemetry

## Requirements

- A running [Tvheadend](https://tvheadend.org/) server you have access to
- Android 7.0 (API 24) or newer; Android TV or phone

Recording requires an account with DVR rights on the server. Timeshift is an
HTSP feature and is not available over the HTTP path.

## Localization

The app and the [project website](https://headentclient.com/) are localized into
**31 languages**:

Arabic, Bengali, Bulgarian, Chinese (Simplified), Croatian, Czech, Dutch, English,
French, German, Greek, Hindi, Hungarian, Indonesian, Italian, Japanese, Korean,
Persian, Polish, Portuguese, Romanian, Russian, Serbian, Slovak, Slovenian, Spanish,
Thai, Turkish, Ukrainian, Urdu, Vietnamese.

Translations are community-assisted; corrections and improvements are welcome via issues
or pull requests.

## Project structure

This is a Kotlin Multiplatform project. The **Android app is the actively developed
client**; an iOS target exists and shares the core but is less complete.

```
shared/        KMP core: API client (Ktor, Basic/Digest auth), models,
               HTSP, DVR classifier, secure storage
androidApp/    Jetpack Compose UI — one APK for phone and Android TV
iosApp/        SwiftUI (work in progress)
```

## Building (Android)

The Gradle wrapper is part of the repository, so a fresh clone builds without installing
Gradle first. CI builds run via GitHub Actions on each push.

```
# Debug APK (installable for testing)
./gradlew :androidApp:assembleDebug

# Release APK (R8/minified)
./gradlew :androidApp:assembleRelease
```

Release signing reads `keystore.properties` from the project root (not committed). If the
file is absent (e.g. CI), the release build falls back to debug signing so the APK is
still installable for testing.

## Privacy

The app stores connection settings (incl. credentials) only locally on the device and
sends them solely to the Tvheadend server you configure. No data is sent to the developer
or any third party. See the
[Privacy Policy](https://headentclient.com/privacy-policy.html) and
[Terms of Use](https://headentclient.com/terms-of-use.html). Both are also available
in-app under Settings → Information.

## License

Released under the [MIT License](LICENSE).
