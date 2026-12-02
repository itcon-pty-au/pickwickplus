# Pickwick+ — plan

A standalone, personal-use YouTube front-end for adults. Not a Pickwick mode:
its own app, own package id, own release channel. Kotlin + Compose + Media3 +
NewPipeExtractor, same stack as Pickwick, with proven pieces (playback chain,
RSS quick-feed, retry/permit plumbing) copied over.

Personal use only. When YouTube breaks the extractor: bump the dependency,
rebuild, reinstall. No fleet to support.

**v1 targets phone and tablet only.** Tablet layout doubles as the car
surface — the target head unit runs full Android, so the app just needs to be
comfortable at tablet sizes; no Android Auto integration. TV comes later
(most of the codebase carries over; D-pad focus work is the delta).

## Core idea

No algorithmic home feed. The home screen is a board of **cards** the user
composes:

- **Channel card** — latest uploads from one channel (RSS quick-feed first
  paint, extractor for depth).
- **Topic card** — top videos matching a keyword/topic, ordered by relevance
  and view count by default (no extra controls). Built as: discovery search
  finds channels for the topic → shelf merges those channels' feeds, ranked
  by views with a recency decay (RSS entries carry view counts) → periodic
  search pass surfaces videos from channels not yet in the set, re-ranked by
  blending YouTube's relevance order with log(views). Junk heuristics (no
  Shorts, min duration, min channel size) filter the search pass; tune over
  time.

## Feature list (agreed)

1. **Ad-free** — inherent to extractor playback; nothing to build.
2. **Sponsor skip** — SponsorBlock API lookup by video id; auto-skip segments
   with a small "skipped sponsor" toast. Categories configurable later.
3. **No YouTube login** — inherent; no account surface anywhere.
4. **No YouTube algorithms** — no home feed, no related-video rail sourced
   from YouTube recommendations. Everything on screen traces to a card the
   user created.
5. **Channel cards** — above.
6. **Topic cards** — above.
7. **Card management** — add/remove/rename/reorder cards in-app. Touch-first
   for v1: long-press to pick up and drag to reorder; "+ Add card" tile at
   the end of the board opens search. (Same gesture maps to D-pad
   long-press + slide when TV lands later — agreed direction.)
8. **Open search** — full YouTube search (videos/channels/playlists), both to
   watch directly and as the entry point for creating cards ("make this a
   card").
9. **Watched tracking + resume** — single user, local. Cards mark/
   deprioritize watched videos so "latest" shelves don't feel stale.
10. **Background / audio-only playback** — MediaSession + foreground service
    so audio continues with the screen off or the app backgrounded. Matters
    doubly in the car.
11. **Subtitles + playback speed** — playback chain already supports subtitle
    tracks; speed control is a menu item. Cheap, high daily value.
12. **Self-update** — reuse Pickwick's version.json mechanism with its own
    manifest URL + release asset, since extractor breakage means frequent
    small releases.
13. **Config export/import** — cards + settings as a JSON file, to carry the
    board between phone and head unit. (LAN sync is explicitly out for v1.)

## Deferred (explicitly, with why)

- **Profiles** — dropped from v1; single user, single board. Revisit only if
  a second person starts using it.
- **Android Auto (MediaLibraryService)** — not needed; head unit runs full
  Android and uses the tablet layout directly.
- **TV layout / D-pad** — after v1 proves the product on phone/tablet.
- No LAN server / phone-admin pairing.
- No AI screening (junk filtering is heuristics first; revisit if annoying).
- No screen-time rules, no kid safety machinery.
- No comments, likes, or anything requiring identity.

## Build order

1. **Spike (throwaway)** — date-sorted topic search + RSS merge printed to
   log; verifies result quality, the only real unknown.
2. Skeleton app: package id, signing (same keystore), playback of a
   hardcoded video on the phone.
3. Channel cards + board UI + watched/resume.
4. Topic cards + junk heuristics.
5. Open search + "make this a card".
6. Card management (drag reorder, add/remove/rename).
7. SponsorBlock.
8. Background audio (MediaSession + foreground service) + subtitles/speed.
9. Tablet layout pass (head-unit comfortable).
10. Self-update + config export/import.

Each step ends installed and usable on the phone — no long dark period.
