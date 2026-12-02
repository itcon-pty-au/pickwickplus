# Pickwick+

A personal, ad-free YouTube front-end for Android (phone & tablet). No login, no algorithmic feed — the home screen is a board of cards you compose yourself.

Built with Kotlin, Jetpack Compose, Media3 and [NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor).

## Features

- **Ad-free playback** via the extractor — no YouTube account, no tracking surface.
- **Channel cards** — latest uploads from a channel (fast RSS first paint, extractor for depth).
- **Topic cards** — top videos for a keyword, ranked by relevance and views, with junk filtering (no Shorts, minimum duration, etc.).
- **Card management** — add, rename, remove and drag-to-reorder cards.
- **Open search** — videos, channels and playlists; turn any result into a card.
- **SponsorBlock** — auto-skips sponsor segments.
- **Watched tracking & resume** — stored locally.
- **Background / audio-only playback** with MediaSession.
- **Subtitles & playback speed.**
- **Tablet layout** — comfortable on in-car Android head units.
- **Self-update** and **config export/import** (cards + settings as JSON).

## Install

Download the latest `pickwickplus.apk` from [Releases](https://github.com/itcon-pty-au/pickwickplus/releases/latest) and sideload it (Android 8.0 / API 26+).

## Build

```sh
./gradlew assembleDebug
```

Release builds require a signing key. Set these in `local.properties` or as environment variables:

```
PICKWICK_KEYSTORE=/path/to/keystore.jks
PICKWICK_KEYSTORE_PASSWORD=...
PICKWICK_KEY_ALIAS=...
PICKWICK_KEY_PASSWORD=...
```

Then run `./gradlew assembleRelease`.

## Disclaimer

Personal-use project, not affiliated with YouTube or Google. When YouTube changes break the extractor, bump the NewPipeExtractor dependency and rebuild.
