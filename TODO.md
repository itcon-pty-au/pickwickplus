# Pickwick+ — pending work (as of 2026-08-17)

Status: build-order steps 1–8 implemented. Steps 1–6 reviewed + fixed (88 tests
green at step 6 close; 104 after steps 7+8).

## A. Steps 7+8 review fixes — ✅ ALL APPLIED (verified in code 2026-08-20)

1. **HIGH** — `PlayerActivity`: move `exitBackgroundAudio()` from `onStart` to
   `onResume` (Pickwick's proven choice). `onStart` fires on visible-but-locked
   paths (screen wake behind keyguard), killing the foreground service and then
   failing to restart it from the background
   (`ForegroundServiceStartNotAllowedException` swallowed → unmanaged audio,
   no notification).
2. **HIGH** — `PlayerActivity.onStop` gates background audio on `isPlaying`,
   which is false while resolving/buffering. Backgrounding then → playback
   starts later with **no foreground service**. Gate on intent
   (`isPlaying || playWhenReady || resolve job active`, and not finishing);
   also have `attachSources` start the service if lifecycle < STARTED when it
   flips `playWhenReady = true`.
3. **MED** — `STATE_ENDED` while backgrounded leaves the foreground service
   pinned forever with a stale "Playing" notification. Call
   `exitBackgroundAudio()` from the ENDED branch when lifecycle < STARTED.
4. **MED** — `onDestroy`: `stopService` is async, so the service's
   `setPlayer(null)`/`session.release()` run *after* `player.release()`,
   contradicting the "detach before release" comment. Add a synchronous
   `ListenService.detachNow()` called before release; clear the static player
   ref only with an identity check (`===`), as Pickwick does.
5. **LOW** — POST_NOTIFICATIONS re-requests every launch while ungranted
   (KDoc says "once"). Add an "asked" pref or fix the KDoc.
6. **LOW** — `SkipNotice()` renders outside the `error == null && played`
   guard; can overlay the error text/spinner.
7. **LOW** — `PlayerSettings.preferredLanguages`: blank stored `chosen` should
   mean "off" (`isNullOrBlank()` check).
8. **LOW** — `PrefsStore` should hold `context.applicationContext` like the
   other stores.
9. **LOW** — `sanitizeSpeed` should snap to the nearest `SPEEDS` entry; add
   NaN/negative tests.
10. **Testability** — extract the inline skip predicate into
    `SponsorBlock.segmentToSkip(posMs, segments)` and a pure
    `lookupUrl(videoId, categories)`; add tests (segment at 0, 300 ms tail
    guard boundary, end-covering segment; hash-prefix + category JSON pinning).

## B. User feedback / feature TODOs (2026-08-17) — items 0–7 DONE 2026-08-20

Done 2026-08-20 (all unit-tested, NOT yet device-verified):
- B.0 relevance+views ranking (TopicRanking), B.1 footer tile removed,
- B.2 ShelfCacheStore (24 h TTL, cache-first open, background revalidate,
  Refresh in every card menu; Rediscover stays separate on topic cards),
- B.3 search-primary topic loads (relevance + InnerTube date pass primary,
  RSS enrichment, evolving channel set via TopicRelevance.evolveChannels),
- B.4 BlockStore/Blocklist (long-press on shelf cells, overflow on search
  rows; suppression applied to shelves, cache paints, discovery, search),
- B.5 badges (views top-left, date bottom-left, duration bottom-right,
  "new channel" moved top-right), B.6 durations backfill via search-primary
  + extractor merge (residual: RSS-only first paint still has no duration),
- B.7 pills dropped; built-in controller + persistence listeners
  (onPlaybackParametersChanged / onTrackSelectionParametersChanged).
- Also: search "Added…" notice auto-dismisses (2.5 s), no OK button.
- Watched marker reworked to YouTube's idiom 2026-08-20: the resume bar was
  theme-teal, 3 dp, and hidden once a video was finished — so a fully watched
  video carried no marker at all, only the dimming. Now `WatchedBar` (shared by
  board cells and search rows) is YouTube red, 4 dp, continuous (no Material
  stop-indicator dot or track gap), and a finished video keeps a full bar *plus*
  the existing dimming.
- Playback verified on device 2026-08-20: built-in controller shows CC + gear,
  subtitles render, SponsorBlock found segments, HD video+audio merged.
- B.8 **CLOSED 2026-08-20**: Shorts were still reaching shelves. Two causes,
  both fixed and device-verified: (1) the extractor list was filtered *before*
  the RSS merge, so a Short's extractor record (the only one carrying a
  duration) was dropped while its duration-less RSS twin survived the union —
  merge now happens first, filter after; (2) nothing could judge an RSS entry
  that the uploads tab never listed, so `ShortsProbe` asks YouTube directly
  (HEAD `/shorts/<id>` with a browser UA: a real Short serves that page, all
  else redirects to `/watch`). Measured on device: 9-of-13 and 5-of-6
  duration-less entries on the two channel cards were genuinely Shorts.
  Probes are capped at 40/load, 8-wide, cached per process, and fail open so
  a network blip cannot delete a real upload.
  Residual: the RSS-only *first paint* can still flash a Short for a second
  before the settled shelf replaces it — invisible in practice because the
  24 h cache paints an already-filtered shelf on almost every open.

0. ✅ **Topic cards order by relevance + view count by default** (user decision
   2026-08-20, DONE): `TopicRanking` ranks the merged shelf + fresh pass by
   log(views) with a 45-day half-life recency decay, replacing the pure date
   sort. No user-facing controls. Channel cards stay date-sorted. When doing
   #3 (fresh-search-primary), keep this ranking as the final ordering step.

1. **Remove the "+ Add card" board-footer tile** — redundant with the top-bar
   search icon (both open the same search destination). Keep the empty-board
   affordance.
2. **24 h shelf cache + per-card refresh** — today every app open refetches
   all cards (RSS is cheap but extractor calls are not; only a 10-min
   in-memory TTL exists). Persist each card's shelf (JSON, same pattern as
   BoardStore), serve from cache when < 24 h old, background-revalidate
   otherwise. Add **"Refresh" to every card's ⋮ menu** (channel cards
   currently have no refresh action at all; topic cards only have
   "Rediscover").
3. **Topic cards: fresh search per load, not a fixed channel set** — current
   design pins the discovered channels (shown as "N channels" under the
   title) and only the ≤5-item fresh pass brings in new channels; "Rediscover"
   is manual. Change to: run the InnerTube date-sorted keyword search as the
   *primary* source on every load (with junk heuristics), using the RSS merge
   of known channels as enrichment rather than the backbone. The "N channels"
   set becomes an evolving cache, not a cap. (This inverts the original plan's
   design — user decision 2026-08-17.)
4. **Blacklist / hide, via long-press on any video** (shelves *and* search
   results): menu with "Block channel" (suppresses the channel everywhere —
   shelves, topic discovery, fresh pass, search results) and "Hide this
   video" (suppresses just that video id everywhere). Persisted store
   (blocklist.json-style prefs like BoardStore). Must be designed
   gesture-agnostic so the later TV pass maps it to D-pad long-press.
5. **Thumbnail metadata**: upload date bottom-left in `dd MMM` format; view
   count top-left in `1K`/`100K` short form. Duration badge stays bottom-right.
   *(Parsing done 2026-08-20: `Video.viewCount` is populated on all three
   paths — RSS `<media:statistics>`, extractor items, InnerTube
   `viewCountText` — for topic ranking. Only the badge UI remains.)*
6. **Missing duration badges** — cause: RSS entries carry no duration
   (`durationSeconds = 0`), so RSS-painted cells omit the badge until the
   extractor swap lands; search/fresh-pass items sometimes lack parsed
   `lengthText`. Fix as part of #2/#3: ensure the extractor swap backfills
   durations, and treat duration-0 non-live items as needing backfill.
7. **Drop the CC/speed overlay pills on phone** — the built-in PlayerView
   controller already offers speed (settings gear) and captions. Instead,
   re-enable the built-in affordances and hook player listeners so choices
   made through them persist to `PlayerSettings` (the pills were added partly
   because the built-in subtitle button bypassed persistence — solve that via
   listener, not a parallel UI). Revisit for tablet/head-unit in step 9.
8. **No Shorts anywhere — audit** ✅ largely done (JunkFilter drops Shorts in
   shelves, search, fresh pass) but: RSS-painted cells can't detect Shorts
   (no duration in RSS) until the extractor swap replaces them. Close the gap
   when doing #2 (cache means extractor data is usually present) and verify
   no path renders RSS-only Shorts.

## C. Remaining build-order steps

- **Step 9** — tablet layout pass (head-unit comfortable).
- **Step 10** — self-update (port Pickwick's Updater.kt, own version.json +
  manifest URL) + config export/import (cards + settings as JSON; BoardStore
  format was designed for this).
- Post-v1: TV/D-pad (blacklist long-press already designed for it), playlist
  cards/queue, SponsorBlock category settings.

## D. Offline downloads (2026-08-26) — implemented, NOT yet device-verified

Long-press any video (board shelf or search) → Download; catalog reachable
from the board header's download icon; long-press a catalog row → delete
(or cancel, mid-download). Catalog and playback of downloads are fully
offline (flight mode).

- `data/DownloadStore.kt` — JSON-in-prefs catalog (house pattern), files under
  `filesDir/downloads/<videoId>/` (video.mp4 + audio.m4a + thumb.jpg);
  `localPlayback()` existence-checks files before offering them.
- `ui/DownloadService.kt` — dataSync foreground service, sequential queue,
  re-resolves streams at download time, 2 MB `range=` chunked fetch via
  `StreamChunker` (same throttle defeat as playback), progress notification +
  StateFlows for UI. HD stays split video+audio (not muxed) — PlayerActivity
  re-merges with MergingMediaSource, same as network.
- `ui/DownloadsScreen.kt` — newest-first catalog, local thumbs, progress rows,
  long-press delete with confirm.
- `PlayerActivity.play()` prefers a finished download over the network
  unconditionally. Manifest: FOREGROUND_SERVICE_DATA_SYNC + service entry.
- Tests: `DownloadStoreTest` (round-trip + garbage decode). 107 tests green.

Device-verify: download over Wi-Fi, then flight mode → catalog renders,
playback works, delete works; backgrounding mid-download keeps it running.

### D.1 Download robustness (2026-08-26 evening)

Triggered by downloads failing on a lossy link (device showed 30-60% ICMP
packet loss to its own router; failures were `SocketTimeoutException` inside
`StreamInfo.getInfo` -> `getVisitorDataFromInnertube`, i.e. resolve, not the
media transfer -- NOT rate limiting, which surfaces as 429/ReCaptchaException).

- Wake + Wi-Fi locks held while downloading. Doze cuts the radio for
  foreground services too; playback survives via ExoPlayer's WAKE_MODE_NETWORK,
  a download had no equivalent.
- `.part` files + append-resume in `downloadUrl`: a retry re-resolves (URLs
  expire) but refetches only the missing bytes. Restarts from 0 only if the
  partial exceeds the new clen (re-encode).
- 4 attempts per download with 5/10/20s backoff.
- `DownloadStore.Entry.error` records the failure reason; shown on the row.
- `DownloadService.pending` StateFlow = ids actually queued/in-flight. A store
  entry reading DOWNLOADING but absent from it is *stranded* (process killed
  mid-download); the catalog renders "Interrupted -- long-press to resume" and
  the menu offers Resume. Previously such a row was indistinguishable from a
  live one and offered no way out.

Not done: no automatic retry-when-network-returns (would need WorkManager +
a connectivity constraint); a download interrupted by app death waits for a
manual Resume.

### D.2 Concurrent downloads (2026-08-26)

Three downloads at once (`MAX_CONCURRENT = 3`), matched to the extractor's own
`interactiveFetches` semaphore -- a fourth worker would queue on the resolve
anyway. Workers share one queue (peers, not per-slot slices) so a long video
never blocks short ones behind it.

Concurrency hazards closed while doing it:
- `working` is an AtomicBoolean + a queue re-check after the workers drain: a
  video enqueued in the window between "workers idle" and "flag cleared" used
  to be strandable (enqueue saw working==true, started no drain).
- `stopSelf(lastStartId)` instead of `stopSelf()`, so a start arriving during
  shutdown is not killed.
- `progress` / `catalogVersion` mutated via `update {}` -- `value +=` and
  `value++` are read-modify-write and three workers lose updates.
- `refreshPending()` recompute+assign is synchronized; unguarded, a stale set
  could land last and leave a finished download looking pending.
- One aggregate notification ("Downloading 3 videos" + averaged percent)
  instead of per-video titles flickering over each other.

### D.3 Concurrency fix (2026-08-26) -- D.2 did not actually run in parallel

D.2's pool was spawned once per drain, so it only ran wide if several videos
were already queued at that instant. Real usage is one Download tap at a time:
3 workers start, one takes the video, the other two find the queue empty and
exit -- leaving a pool of one. The next enqueue then found `working == true`,
started no drain, and waited. Net effect: strictly sequential, which is what
device testing showed.

Replaced with a self-topping-up pool: `ensureWorkers()` runs on every
`onStartCommand` (i.e. every enqueue) and spawns up to `MAX_CONCURRENT`
whenever the queue is non-empty. `poolLock` guards `liveWorkers` plus both the
spawn and the stop decision, so a worker can't be stranded in a service that is
shutting down; `onWorkerDone` re-checks the queue before stopping. The
`working` AtomicBoolean is gone -- the live-worker count replaces it.

Lesson for the next one of these: a worker pool that exits on an empty queue
needs a refill trigger on the producer side. Verify concurrency by enqueuing
items one at a time, not in a batch -- a batch hides exactly this bug.

## E. Deep review pass (2026-08-27) — applied, 141 tests green

Correctness:
- PlayerActivity: both error paths (onPlayerError, resolve failure) now release
  the foreground service when backgrounded — previously a mid-listen stream
  error pinned ListenService with a stale "Playing" notification forever.
- DownloadService.worker: CancellationException is rethrown, not swallowed —
  service teardown used to mark every in-flight download FAILED and keep the
  loop polling inside a cancelled scope.
- DownloadService.onDestroy drains the static queue/active sets so dead
  downloads demote to "Interrupted — long-press to resume" instead of
  rendering as live forever.
- ListenService re-entry (started from onStop mid-resolve *and* attachSources)
  no longer leaves the bare bootstrap notification over PNM's media-style one:
  startForeground stays unconditional, PNM.invalidate() reposts.
- unescapeXml: `&amp;` is unescaped last (a literal entity in a title was
  double-unescaped).
- Search notice auto-dismiss: CardNotice (identity equality) replaces the raw
  string so an identical consecutive notice restarts the 2.5 s timer.

Snappiness:
- Main-thread I/O removed: DownloadService.enqueue/cancel store writes (and the
  multi-GB deleteRecursively on cancel) moved to an IO lane; DownloadsScreen
  reads the catalog + thumb stats off-main once per catalogVersion instead of
  stat-ing per row per progress tick.
- Board recomposition: @Immutable on Video/Card/WatchProgress/ShelfState/
  BoardState; progressFor hoisted behind remember(state.progress) so a shelf
  write no longer recomposes every card's row. SimpleDateFormat cached.
- Http.await(): quickFeed / InnerTube search / ShortsProbe now cancel their
  sockets on coroutine cancellation (execute() used to hold the IO thread and
  fetch-lane permit until timeout); RetryInterceptor no longer sleeps+retries
  cancelled calls.
- Repository memoized() evicts stale entries (heavy extractor graphs
  accumulated forever); sponsor-skip poll no-ops when no segments;
  TopicRelevance short-term regexes compiled once; thumbnail not refetched on
  download retries.
- ChunkedStreamDataSource chunk specs buildUpon the original DataSpec.

Dead code removed: ShelfState.fresh, DownloadService.isPending,
PlayerSettings.speedLabel (+ its test), Playback.audioTracks/AudioTrack/
description/tags (~35-line grouping block reduced to a best-audio pick),
BoardStore.encode re-sort, duplicated ensureWorkers KDoc; topic-load println →
Log.d; SearchScreen's inline copy of the Download/Block/Hide menu now uses
VideoSuppressMenu (new extraItems slot).

Device-verify alongside D: background-audio error path, downloads screen,
lock-screen controls after backgrounding mid-resolve.
[Sections D + E device-verified 2026-08-27, all good.]

## F. Audio-only downgrade in background mode (2026-08-27) — implemented

Backgrounding a split-stream (HD) network playback swaps the player's source
down to the bare audio stream (PlayerActivity.setAudioOnly via
buildMediaSource); returning to the foreground swaps the merged video+audio
source back at the same position, play state preserved. The video around the
playhead refetches on return — cheap with the chunked source. Skipped where it
buys nothing: muxed fallbacks (no separate audio stream) and local downloads
(file://, no network). A resolve that completes while already backgrounded
attaches audio-only directly. Ended-while-backgrounded skips the downgrade but
still upgrades on return, so a replay tap has video. Errored players are left
alone.

Device-verify: background mid-HD-playback → audio continues, data use drops;
return → video resumes at position; replay after ending backgrounded shows
video; downloaded video backgrounded keeps playing untouched.

## G. Download resume fixes (2026-08-27, from device testing)

User-reported: resume after interrupt restarted at 0%, and "starting…" that
never seemed to start. Logcat showed the second is the lossy-link resolve
(SocketTimeoutException in StreamInfo.getInfo, retried 4× with backoff —
minutes of "starting…" before FAILED; D.1 behavior, not a regression). The
restart-at-0 root cause: resume re-resolves, and under those timeouts the
extractor's client fallback can return a *different encode*; the .part only
appends when it fits the new clen — smaller → restart, larger → silent
foreign-byte append (corruption hazard, never observed but real).

- Encode pinning: DownloadStore.Entry gains videoClen/audioClen, recorded at
  first resolve; resolvePlayback(preferredVideoClen/preferredAudioClen) picks
  the same streams by clen on resume; a genuine encode change deletes that
  .part and re-records rather than appending garbage.
- enqueue preserves the existing entry on resume/retry (was overwriting it,
  which would have wiped the pins).
- onDestroy race (introduced in E): an enqueue landing in the static queue
  during service shutdown was cleared, swallowing the tap; now the service
  restarts to drain a non-empty queue, clearing only if that start is denied.
- "resuming video.part: X/Y bytes kept" logged so resume behavior is visible
  in logcat.

Device-verify: interrupt a download (kill app mid-transfer), resume → percent
continues from where it stopped (logcat shows "resuming"); flaky-link resolve
still shows "starting…" for up to ~2 min before Failed — that's resolve
retries, by design.
[Resume-from-partial device-verified 2026-08-27.]

## H. Three small features (2026-08-27) — implemented, NOT device-verified

1. **YouTube link handling** — PlayerActivity exported with VIEW filters
   (youtube.com/watch, /shorts/, /live/; youtu.be) + SEND text/plain, so a
   link tapped or shared anywhere plays in Pickwick+.
   `YouTubeRepository.watchUrlIn` extracts the id from any link shape
   (share-message text included) with an end-boundary guard.
2. **Storage summary** — Downloads header shows "X used · Y free"
   (`DownloadStore.diskUsage()`, computed off-main with the catalog read).
3. **Auto-retry downloads** (closes D.1's "not done") — WorkManager
   (work-runtime-ktx 2.9.1). `DownloadRetryWorker`: unique one-shot with
   CONNECTED constraint + 30 s settle delay, scheduled on every transient
   failure (isTransientDownloadError: default-yes, excludes
   recaptcha/unavailable/private/age); runs
   `DownloadService.resumeInterrupted` which re-queues stranded DOWNLOADING
   entries and transient FAILED ones with `Entry.autoRetries < 3` (manual tap
   resets the budget; auto spends it). App open also sweeps
   (MainActivity.onCreate) — the reliable moment after process death, since a
   dataSync FGS may not start from deep background (enqueue now rolls the
   queue back if the start is denied, so rows stay resumable). enqueue's
   already-queued check re-runs on the now single-width storeScope lane so
   sweep + manual tap can't double-queue one video.

Device-verify: share from YouTube app → plays; tap a youtu.be link → plays;
storage line on catalog; fail a download (flight mode), restore network →
resumes within ~a minute while app alive; kill app mid-download, reopen →
resumes on open.


## I. Screen-off crash + lost exit position (2026-08-28) — fixed, NOT device-verified

1. **Crash on power-off during playback** — Android 12+ can deliver onStop
   (screen-off path) after the app has left the foreground-start-allowed
   state; `ListenService.onStartCommand`'s `startForeground` then throws
   `ForegroundServiceStartNotAllowedException` *inside the service*, which
   PlayerActivity's runCatching around startForegroundService never sees →
   uncaught crash. Swipe-home delivers onStop inside the grace window, hence
   never crashed. Fix: startForeground wrapped (catch IllegalStateException —
   the FGS exception's supertype, so it compiles below API 31); refusal logs,
   stopSelf()s, and playback degrades to notification-less instead of dying.
2. **Exit position lost** — two holes: (a) onStop read `exo.duration` *after*
   `setAudioOnly(true)` re-prepared the player (duration → TIME_UNSET), so
   the authoritative exit save silently skipped on every backgrounding; now
   position/duration are captured before the swap. (b) The 5 s progress loop
   was gated on `repeatOnLifecycle(STARTED)`, so background listening saved
   nothing — process death (or swiping the app away) rewound to the
   screen-off moment; the loop now runs for the activity's whole life.

Device-verify: play video → power button → no crash, audio continues,
lock-screen controls up; background-listen a few minutes → swipe app from
recents → reopen → resumes near where it was; back out mid-video → shelf
resume point matches.

## J. Background-playback rework after device test of I (2026-08-28) — NOT device-verified

Device logs showed section I's guard was aimed at the wrong throw: the real
crash was `ForegroundServiceDidNotStartInTimeException` (the watchdog, killed
the app ~10 s after screen-off because the onStop-time background FGS start
raced the grace window / service delivery). Two more found from logs:
tapping the launcher icon sent LAUNCH_SINGLE_TASK at MainActivity
(launchMode=singleTask), which *cleared PlayerActivity above it* — that was
"open the app while background-playing → video stops". Notification tap was
a deliberate null content intent.

Fixes:
1. ListenService now starts in `attachSources` (activity in front → FGS start
   unconditionally allowed, startForeground lands immediately) and runs for
   the whole playback session; onResume no longer stops it (repair-start only
   if it died — swiped away while paused). onStop only repair-starts when the
   service is gone and no resolve is in flight. onDestroy detaches/stops only
   when the service still holds *this* activity's player. Media notification
   is now visible during foreground playback too (standard media-app UX).
2. MainActivity launchMode singleTask → singleTop (launcher tap brings the
   task forward with the player intact instead of destroying it).
3. Notification content intent = package launch intent (brings task to front,
   player on top); set on both the bootstrap and PNM notifications.

Device-verify: play → power → audio continues, lock-screen controls; unlock →
video resumes; play → home → tap app icon → player still playing on top;
notification tap → player screen fronts; back out → notification gone;
swipe notification while paused-in-background → service ends, position kept.

## K. Continue Watching + Watch Later shelves (2026-08-28) — implemented, NOT device-verified

Two derived shelves at the top of the board, above the cards:

1. **Continue watching** — mid-watch videos (>1% and not finished), most
   recently watched first, capped at 15. Watch history has positions but no
   metadata, so plays snapshot the full Video: `ContinueWatchingStore`
   (JSON prefs, cap 50, apply()) written by MainActivity's play path
   (vm.recordPlayed) and by PlayerActivity for external link/share launches
   (recordIfAbsent, minimal snapshot, thumbnail derived from id). Shelf =
   snapshots ⋈ history, rebuilt in refreshProgress() (board onResume).
   Long-press: usual menu + "Remove from Continue watching".
2. **Watch later** — user-curated list, newest saved first, `WatchLaterStore`
   (JSON prefs, commit()). "Watch later"/"Remove from Watch later" toggle in
   the shared long-press menu on every video surface (board card cells, both
   new shelves, search video rows).

Supporting: `VideoJson` extracted from ShelfCacheStore (one persisted-Video
shape for all stores); ReorderState gained `leadingItems` so the two
non-draggable header rows don't shift card drag indices (they are also never
drop targets — a card can't be dragged above them); blocklist scrubs both
shelves; both filtered through visible(). 154 tests green (WatchShelvesTest).

Device-verify: watch part of a video, back out → Continue watching appears
with resume bar; finish it → drops off; long-press remove works; save from a
card shelf + from search → Watch later shelf, order newest-first, toggle
label flips; drag a card with both shelves visible → correct card moves,
can't drop above the shelves; play from Continue watching resumes position.

## L. Quality/data-saver + chapters (2026-08-28) — implemented, NOT device-verified

1. **Quality / data-saver** — per-network sticky caps in PlayerSettings
   (qualityWifi default 1080, qualityMetered default 480, QUALITIES
   360–2160, sanitize-snaps like speed). resolvePlayback now gets
   `currentCap()` = per-video override ?: cap for
   ConnectivityManager.isActiveNetworkMetered. Player chrome: a quality chip
   (top-end, shows selected height, visible with the controller via
   setControllerVisibilityListener) opens a dialog — "this video" radio list
   (Auto + Playback.availableHeights, new field: all video-only heights on
   offer) over "Defaults" rows (Wi-Fi / Mobile data pickers). Picking a
   height = per-video override (deliberately not persisted); applyQuality
   re-resolves under the new cap and swaps the source at position
   (setAudioOnly pattern; failed re-resolve keeps current streams). Editing
   the currently-applicable default re-applies immediately. Hidden for local
   downloads/muxed-only (no availableHeights).
2. **Chapters** — YouTube's chapter markers via NewPipe
   StreamInfo.streamSegments → Playback.chapters (+ Chapter.indexAt pure
   helper). Seek-bar dots through PlayerView.setExtraAdGroupMarkers
   (recolored white via DefaultTimeBar setAdMarkerColor — not ad yellow;
   0:00 marker dropped as noise). Chapter chip (top-start, current chapter
   title, updated on the existing 500 ms poll) opens a list dialog —
   timestamped rows, current highlighted, tap seeks. Local downloads carry
   no chapters (no StreamInfo at play time).

158 tests green. Device-verify: chaptered video → dots on the seek bar,
chip tracks position, list seeks; quality chip shows e.g. 1080p, pick 480p →
stream swaps at position; set Mobile data default 360p, switch to cellular,
open a video → 360p; override survives pause/background but not next video.

## M. Android Auto (2026-08-28) — implemented, NOT device-verified

Audio-only browse-and-play in the car (user decision: never any video bytes
in the car). New `CarService` (ui/CarService.kt), a media3
`MediaLibraryService` with its OWN ExoPlayer — deliberately separate from
the activity-owned phone stack: a head-unit tap with the phone locked has
no activity to hand a player over, so the car stack is service-owned end to
end. The two stacks never share a player; audio focus arbitrates if both
play.

1. **Browse tree** — root tabs: Catalogs (one folder per board card, board
   order), Continue Watching (snapshots ⋈ history, same join as the shelf),
   Watch Later, Downloads (finished only — fully offline). Card folders are
   cache-first (fresh ShelfCacheStore hit serves instantly); stale/cold runs
   a bounded (20 s) simplified fetch — channel: quickFeed → channelUploads
   fallback; topic: topicFeeds over the card's channel set, keepTopicFeedVideo
   + TopicRanking — which also refreshes the cache; fetch failure falls back
   to the stale cache. Blocklist filters every list.
2. **Playback** — items carry `pickwick://watch/<id>` URIs; a
   ResolvingDataSource resolver swaps in the real audio stream URL at open
   time on the loading thread (downloads first — audio file, else muxed;
   network: resolvePlayback maxHeight 360 for the split-stream path, bare
   audioUrl preferred), with a 30-min TTL cache so seeks don't re-resolve.
   Video track type disabled on the player. Tapping one item queues the
   REST of its folder after it (whole folder as queue, start index at the
   tap); start position resumes from watch history when unfinished. Progress
   flows back into WatchHistoryStore every 5 s + on pause, and plays record
   ContinueWatchingStore snapshots — a drive advances Continue Watching on
   the phone.
3. **Search** — onSearch/onGetSearchResult (head-unit magnifier) and voice
   ("play X on Pickwick+") via requestMetadata.searchQuery in
   onAddMediaItems/onSetMediaItems, both through repo.searchVideos +
   keepSearchVideo + blocklist.
4. **Manifest** — CarService exported with MediaLibraryService + legacy
   MediaBrowserService actions, mediaPlayback FGS type;
   com.google.android.gms.car.application meta-data →
   res/xml/automotive_app_desc.xml (`<uses name="media"/>`).

Not in scope (phase 2 candidates): SponsorBlock skipping in car, chapters
in the queue UI, playback-resumption root (isRecent returns not-supported).

Deploy note: NOT installed anywhere yet — at build time only the Chromecast
(wireless adb, old incompatibly-signed debug build) was attached, so
installRelease failed on it; install on the Pixel pending.

Device-verify (needs Android Auto app: Developer mode → "Unknown sources",
since sideloaded; desk testing possible via Desktop Head Unit over adb):
Pickwick+ appears in Auto's app grid; four tabs render; Catalogs lists the
cards, opening one lists videos (instant when the phone showed the board
recently); tap plays AUDIO ONLY and the next shelf item follows when it
ends; Continue Watching resumes mid-video and the position keeps advancing
(check the phone shelf after the drive); Watch Later + Downloads play
(Downloads in airplane mode); voice "play <something> on Pickwick plus"
works; phone player unaffected when Auto not connected.

## N. Car music mode: shuffle/repeat, playlist cards, Favorites (2026-08-28) — implemented, NOT device-verified

1. **Shuffle + repeat in the car** — two custom session commands on
   CarService's Now Playing (Auto shows shuffle/repeat only as app-supplied
   custom-layout buttons; player state alone has no car UI). Shuffle toggles
   ExoPlayer's shuffleModeEnabled over the queued folder; repeat cycles
   off → all → one. Active state = a dot under the glyph (Auto renders the
   icons monochrome, so tint can't signal). New drawables ic_shuffle[_on],
   ic_repeat[_all|_one].
2. **Playlist cards** — Card.TYPE_PLAYLIST (+ playlistUrl field, JSON
   backward-compatible), Card.playlist factory; repo.playlistVideos pages a
   playlist to 300 videos in playlist order (first page shares
   playlistFirstVideo's memo); BoardViewModel.loadPlaylist — deliberately NO
   JunkFilter/ranking (user-picked list; short music tracks must not be
   dropped as Shorts), blocklist still applies; addPlaylistCard deduped by
   URL. Search: playlist rows gained "Add playlist card" (uploader-channel
   entry kept). Car: catalog folder serves playlist order, so tap-to-play
   queues the playlist — with shuffle, the randomize-within-playlist ask.
3. **Favorites** — FavoritesStore (prefs "favorites", toggle semantics
   shared with WatchLaterStore); board shelf between Continue Watching and
   Watch later; Favorite/Remove-from-Favorites in every video long-press
   menu (board cells, all three fixed shelves, search rows); blocklist
   scrubs it; reorder leadingItems accounts for the third shelf. Car root
   tabs are now Favorites / Catalogs / Continue Watching / Watch Later
   (Auto caps roots at 4 tabs) — Downloads moved INSIDE Catalogs as its
   first folder.

163 tests green (BoardStore playlist codec round-trip + compat added),
installed on Pixel. Device-verify: long-press → Favorite on a few songs →
Favorites shelf appears on board and as first car tab; search a playlist →
Add playlist card → card fills in playlist order, shows in car Catalogs;
car: tap song → queue continues down the list; shuffle button randomizes
(dot appears), repeat cycles all/one/off; Downloads folder present inside
Catalogs tab and plays offline.

### N.1 Crash fix: duplicate media session ID (2026-08-28, from device crash log)

Opening any video crashed the app after the Auto change: ListenService's
MediaSession and CarService's MediaLibrarySession both used media3's default
session ID (""), and IDs must be process-unique. Playing a video starts
ListenService's session; the media notification then makes the system
(Assistant / Android Auto's media-app indexer) bind CarService, whose
onCreate built the second ""-ID session -> IllegalStateException "Session ID
must be unique" -> whole app killed mid-playback. Fix: setId("listen") /
setId("car"). Installed on Pixel; verify = play from a catalog, playback
continues past the notification appearing.

## O. Hand-curated list cards (2026-08-28) — implemented, NOT device-verified

A named local list you build video-by-video (static curated folder / manual
music playlist), distinct from playlist cards (which mirror a YouTube
playlist).

1. **Data** — Card.TYPE_LIST (Card.list factory; card carries name+position);
   CustomListStore (prefs "custom_lists", key list:<cardId>, VideoJson,
   commit()); append order = list order, re-add is a no-op (no bump);
   removeCard deletes the list's videos with it.
2. **Create** — board "+ Add card" dialog gained a third chip: Channel /
   Topic / List; List mode = name field only (no channel search), "Create
   list". Also created inline from the picker below ("Create + add").
3. **Fill** — "Add to list…" in every video long-press menu (board cells,
   all three fixed shelves, search rows) opens AddToListDialog (hosted in
   MainActivity, works over board and search): tap an existing list, or
   name a new one that's created with the video already in it. List card
   cells get "Remove from list".
4. **Load** — loadList = pure store read, no network/cache; blocklist still
   applies; empty list shows plain "No videos" (normal state, not error).
5. **Car** — list cards appear under Catalogs like any card (CarService
   shelfFor short-circuits to the store); folder-queue + shuffle/repeat
   apply, so a list is a car playlist.

167 tests green (CustomListStoreTest + BoardStore list round-trip),
installed on Pixel. Device-verify: create list via + → List; long-press a
video → Add to list → appears on card; re-add is no-op; Remove from list
works; remove card deletes videos; car shows the list under Catalogs, plays
in order, shuffle works.

## P. Car polish + favorite catalogs + heart filter (2026-08-28, DHU session)

- DHU verified live: stable over USB (wireless adb drops the projection
  stream — "Failed to read from transport"; USB is the reliable transport).
  DHU installed at Sdk\extras\google\auto; launch via scratchpad dhu.bat
  (adb forward tcp:5277 + head unit server on phone). All four tabs render.
- Car tab renamed: Continue Watching -> "Resume" (head-unit truncation).
- Favorite catalogs: Card.favorite flag (JSON back-compat), card ⋮ menu
  Favorite/Remove favorite; car Favorites tab lists favorited cards as
  folders ABOVE favorite videos.
- Phone heart filter: heart icon in board top bar (before download) toggles
  favorites-only view of the cards; drag-reorder is inert while filtered
  (visible indices ≠ board indices); hint row when no favorites.
- DHU search finding: the head unit's search box routes through Assistant
  (googlequicksearchbox), which never delivers a browse-search in the dev
  DHU — onSearch was never called; NOT an app bug. Log lines added at
  onSearch/play-from-search so any delivered query is visible in logcat
  (tag PickwickPlus). Verify search in a real car via voice.

### P.1 "Add to Car list" Now Playing button (2026-08-28)

Third custom command on the car Now Playing screen (after shuffle/repeat):
appends the playing track to the designated list card "Car"
(CarService.CAR_LIST_NAME), creating the card on first use; re-add is
CustomListStore's no-op. Known race (accepted): a phone-side board save can
drop a just-created Car card; next tap recreates it. The Car card appears on
the phone board after BoardViewModel's next cold load.

DECIDED-LATER: custom browse actions ("add this SEARCH RESULT to a list
without playing it") need the legacy androidx.media browse-actions extras,
which media3 1.4.1 does not bridge — do it as part of a deliberate media3
upgrade, not before. Now Playing buttons cover the "keep what I'm hearing"
case meanwhile.

P.1 update (same day): the Car-list button is now a TOGGLE — when the
playing track is already in the Car list it shows "Remove from Car list"
(playlist-remove icon) and removes it. In-memory carListIds mirror (volatile,
refreshed at startup, on every track transition — which also picks up
phone-side edits — and after each toggle, from the same IO coroutine as the
write so the re-read can't race it); controlLayout renders per-track state.

## Q. DHU verification session (2026-08-28) — VERIFIED

Verified live on the Desktop Head Unit (USB adb, dhu.bat):
- App appears in Auto launcher (Unknown sources dev setting); browse tree
  renders: Favorites / Catalogs / Resume / Watch Later tabs, Downloads
  folder inside Catalogs.
- Favorited catalogs (card ⋮ → Favorite) appear as folders atop the
  Favorites tab.
- Playback works from catalogs; Now Playing renders the custom buttons.
- Car-list toggle verified: add ↔ remove icon/label flips per track, Car
  card created on first use, contents visible under Catalogs → Car.
- New launcher icon (white play on dark teal-blue #0F5E6E) + teal-blue
  accent verified on phone; new browse content appears in Auto after
  backing out/reopening (Auto caches per-app browse trees; force-stop the
  Android Auto app if stubbornly stale).
- Session-ID crash fix (N.1) verified: phone playback fine alongside the
  car service.

NOT yet verified (needs a real car): search/voice — the DHU's search box
routes through Assistant which never delivers queries in the dev
environment (log lines at onSearch/play-from-search will show delivery);
queue auto-advance at end of track; resume position from the Resume tab.
Phone-side K/L/M/O features still on their own verify checklists.

## R. Car features 1-4 (2026-08-28) — implemented, NOT device-verified

1. **Playback resumption** — isRecent library root now serves a "Recent"
   node whose single child is the front of the Resume shelf, and
   onPlaybackResumption rebuilds the whole Resume shelf as the queue
   (front item at saved position) — the system resume tile / Auto's
   "continue where you left off" affordance works after process death.
2. **Progress badges** — every browse row carries the legacy completion
   extras (android.media.extra.PLAYBACK_STATUS 0/1/2 +
   androidx.media…COMPLETION_PERCENTAGE, literals — androidx.media isn't a
   dependency): Auto shows a progress bar on mid-watched rows and a played
   check on finished ones. playableItems() batches one history read per
   list.
3. **SponsorBlock in car** — segments fetched per track on transition
   (stale-fetch guarded), 500ms poll seeks over segments while playing —
   same SponsorBlock helpers as the phone.
4. **Speed button** — 4th Now Playing button cycling 1× → 1.25× → 1.5× →
   2×, label shows current speed; session-local (deliberately not the
   phone's sticky speed).

Device-verify (DHU): resume tile after force-stopping the app mid-listen;
progress bars/checks on Resume + card rows; sponsored video skips audibly
(logcat "car sponsorblock"); speed button audibly changes tempo and label
updates. Note: 4 custom buttons is the typical head-unit slot budget —
if one is missing, the overflow holds it; consider dropping repeat if so.

## S. Review fixes (2026-08-28) — all 10 findings fixed, 172 tests green, NOT yet installed

From the high-effort code review (10 findings: 8 correctness, 2 efficiency):
1. Board write race: BoardStore.update{} (process-global lock) + persist-time
   reconcile (BoardViewModel.reconciled + knownCardIds — never resurrects
   user-removed cards; adopts car-created list cards into live state).
   BoardReconcileTest covers it. Car find-or-create now atomic.
2. Car search fixed: searchResults map is actually written (bounded to the
   latest query).
3. Queue provenance: playable ids carry the parent folder
   ("video:<id>|<parent>") — tap queues the folder you tapped in.
4. Cache poisoning: car no longer writes channel/topic fetches into the 24h
   shelf cache (playlist cards still cache — identical fetch).
5. refreshProgress vs toggle race: shelfEdits generation guard + reads moved
   to persistDispatcher.
6. Create+add with an existing list name now adds the video to that list.
7. All car session callbacks route through callbackFuture() — futures always
   complete (setException / cancel on scope death).
8. Car stream resolve: 25s timeout + InterruptedException surfaced as
   InterruptedIOException, not a source error.
9. Blocklist cached off-main (@Volatile, refreshed with car-list state);
   history decoded once per browse.
10. Poll loops only while playing; ticker saves use apply() (new sync flag on
    WatchHistoryStore.save), commit() at pause/onDestroy.

Install pending: Pixel dropped off adb at the end of the session (only the
Chromecast on wireless). Run installRelease against the Pixel when it's back
(ANDROID_SERIAL), then re-run the DHU pass: browse tabs, tap-to-play queues
the CORRECT folder, car search rows (real car), Car-list toggle survives
phone-side board edits, resume tile.

Component upgrades (assessed, deferred): media3 1.4.1 -> 1.11.0 as its own
milestone (brings custom browse actions); NewPipeExtractor current at
v0.26.4; toolchain (Kotlin/AGP/BOM/okhttp/coil/work) behind but stable —
refresh alongside the media3 bump.

### S.1 Below-cap review items (2026-08-28) — fixed, installed on Pixel

- A14 notification swipe during playback: ListenService now pauses before
  stopSelf (was: unmanaged audio until process death).
- Drag while heart filter: ReorderState gained enabled() checked at pick-up
  (no lift/float/discard); drag-churn guard compares id SETS, not sizes.
- Car toggle decides add/remove from FRESH store reads inside the write
  coroutine (stale carListIds snapshot could double-add right after connect).
- Car list card now has FIXED id "car-list" (rename-safe; title match kept
  as legacy fallback) via CarService.findCarCard.
- Store-level process-global locks: ContinueWatchingStore record/remove and
  CustomListStore add/remove/delete (RMW races between phone lanes and car IO).
- playlistVideos: zero-progress continuation page breaks the loop.
- addToList guards against picks from a stale dialog (card removed while
  picker open — no more orphaned list resurrection).
- MediaConstants literals replaced with androidx.media.utils.MediaConstants
  (artifact IS a dependency; old comment claimed otherwise).
- Reuse: VideoJson.decodeList(String) replaces 4 copied decoders;
  Video.minimal() replaces 3 hand-rolled thin snapshots;
  YouTubeRepository.thumbnailFor replaces 5 literal thumbnail URLs.

DEFERRED (deliberate, own milestones): media3 1.4.1 -> 1.11.0 (custom browse
actions, then revisit search-result actions); unify the two playback stacks
(phone onto a service-owned player); FavoritesStore/WatchLaterStore merge;
shared menu-trio composable; ~~car-scoped persisted shuffle/repeat/speed~~
(done, T).

172 tests green. Note: a stale Kotlin incremental-compile state produced
phantom Unresolved-reference errors mid-session; gradlew clean fixed it.

## T. Car music fades + persisted car state (2026-08-29) — implemented, NOT installed

1. **Smooth transitions in the Car music list** — automatic advances inside
   the designated "Car" list card fade the ending track's last 2.5 s down and
   the next track's first 1.2 s up (fade-out only when another track will
   follow; taps/seeks/other content snap to full volume). Implemented as a
   volume governor coroutine (80 ms tick, runs only while playing, alongside
   the existing 500 ms poll): volume is recomputed from position/transition
   time each tick, so seeks and pauses self-correct — no blind ramp jobs.
   Scoped to the Car list on purpose: a tapering tail would swallow spoken
   endings on catalog videos/downloads. A true overlapping crossfade needs a
   second player — media3-upgrade territory; this is taper-out/taper-in over
   the (already lazy-resolved) track boundary.
2. **Car state persists across sessions** (closes S.1's deferred
   "car-scoped setting persistence") — new `data/CarStateStore.kt`
   (prefs "car_state", apply()): shuffle / repeatMode / speed restored onto
   the player at service start (speed snapped to the cycle's SPEEDS values —
   `CarService.sanitizedSpeed`) and persisted via the player listener
   callbacks (onShuffleModeEnabledChanged etc., NOT the custom-command
   handlers — voice/Bluetooth routes persist too). Restore happens before the
   listener attaches so it doesn't echo into prefs.
3. **Last played persists** — every folder queue handed to the player is
   saved whole (parentId + VideoJson list) via `persistQueue`; the current
   track id updates on every transition (same IO hop as the Continue
   Watching snapshot). `onPlaybackResumption` now restores the saved queue
   at the saved track (position still from watch history), falling back to
   the Resume shelf only when nothing was ever saved; the Recent tile's
   child is now the last-played track with its queue registered behind it.

176 tests green (CarStateStoreTest: queue codec round-trip/corrupt-null,
speed snapping). NOT installed — no device on adb at session end.

Device-verify (DHU + Pixel): play the Car list, let a track end → audible
fade-out/fade-in; tap a track → starts at full volume; set shuffle+repeat+
speed, force-stop app, reopen Auto → all three restored (button states show
it); drive, park, next day → resumption tile shows the same track, tapping
resumes the same queue at the saved position; non-music catalog video ends →
no fade.
[T installed on Pixel 2026-08-29 (same session, later).]

## U. Per-card SponsorBlock toggle (2026-08-29) — implemented, installed, NOT verified

Card ⋮ menu gains "Disable SponsorBlock" / "Enable SponsorBlock" (every card
type — playlist and list cards are where music lives, but any card can hold
music). Default stays enabled everywhere; the flag is per-card
(`Card.sponsorBlockDisabled`, JSON back-compat: old boards decode enabled).

- **Phone**: plays from a card shelf now route through
  `MainActivity.playFromCard`, which passes
  `PlayerActivity.EXTRA_NO_SPONSORBLOCK` — the segment fetch is skipped
  outright, so the poll no-ops. Plays from search/shelves/downloads/links
  keep SponsorBlock on (no card context — correct, they aren't lists).
  New BoardScreen param `onPlayFromCard` (card shelves only);
  `BoardViewModel.toggleCardSponsorBlock` persists like the favorite toggle.
- **Car**: `loadSponsorSegments` now takes the MediaItem and reads the parent
  card fresh from BoardStore per transition (same IO hop as the fetch) — a
  track queued from a flagged card fetches no segments, and a phone-side
  toggle applies mid-drive on the next track. Queue provenance ids
  ("video:<id>|card:<cardId>") are what make this possible.

177 tests green (BoardStore flag round-trip + old-board default). Installed
on Pixel same session.

Device-verify: card ⋮ → Disable SponsorBlock on a music list → play a
sponsored video from it → no skip, logcat "sponsorblock: disabled"; play the
same video from search → skips as before; car: play from the flagged list →
logcat "car sponsorblock: disabled for card"; re-enable → skips return.


## V. Google TV support + parental app lock (2026-08-30) — implemented, NOT installed

TV launchability plus a per-device parental lock: parents lock the app on the
TV; unlock is a blind D-pad direction sequence (Up/Down/Left/Right, 4–8
steps) entered in front of the kids — the screen shows only neutral dots, so
nothing on screen maps to the input. No servers: everything is a salted
SHA-256 in a device-local "applock" prefs file.

- **TV packaging**: LEANBACK_LAUNCHER category on MainActivity; leanback +
  touchscreen `uses-feature required=false`; 320x180 `tv_banner.png`
  (drawable-xhdpi).
- **D-pad focus pass**: `TvSupport.kt` — `isTelevision()` +
  `Modifier.dpadFocusHighlight()` (primary border + 12% tint when focused);
  applied to board top-bar icons, `VideoCell`, card overflow, empty-board
  buttons, and search result rows.
- **Lock data** (`AppLockSettings`, JVM-tested ×16): alphabet UDLR (center
  reserved as setup's confirm key), length 4–8, salted hash, 5 misses → 5-min
  lockout (locked-out attempts not counted; expiry resets the budget),
  sequence length stored plainly (blind entry needs to know when to
  evaluate).
- **Lock UI** (`LockScreen.kt`): blind gate (dots, remaining-attempts line,
  M:SS lockout countdown), two-phase setup with arrow glyphs + OK/center
  confirm, manage screen (verify current pattern, then change/remove) behind
  a TV-only lock icon in the board top bar.
- **Lifecycle** (`AppLock` + lifecycle-process): fresh process starts locked
  (TV + configured); relock on process onStop (Home / launcher / TV sleep).
  PlayerActivity guards onCreate AND onStart — a launcher task-resume can
  land on the player with MainActivity's gate never composing.
- Lock is TV-only (`isTelevision`); phone/tablet UI unchanged. First TV
  launch offers setup once (skippable; persisted decline). Kid escape hatch:
  OS-level "clear data" wipes the lock — Google TV kids profile is the
  complement for that.

Full suite green; release APK builds. Device-verify (Google TV): app appears
in launcher with banner; first-run setup offer; set a pattern → relaunch →
blind gate; wrong ×5 → lockout countdown; Home mid-session → relock; unlock →
play video → launcher → reopen → gate (player must not flash); lock icon →
change/remove pattern; phone install → no lock surface anywhere.

V.1 (same day): Center/OK added as a fifth sequence value (alphabet UDLRC).
Setup's confirm moved to a *held* OK — detected via key auto-repeat, decided
on KeyUp so a tap ('C' step) and a hold (confirm) never both fire; glyph '•'.
Unlock gate needs no confirm (evaluates at stored length). Installed on the
Chromecast. Device-verify: pattern containing OK presses sets + unlocks; a
held OK during setup confirms without adding a step.

## W. "Send to TV" board sync (2026-08-30) — implemented + E2E-VERIFIED

Phone→TV one-shot config transfer, no servers. TV: board share icon →
"Import from phone" listens 2 min on an ephemeral TCP port (ConfigReceiver)
behind a random 4-digit code (displayed large; the code typed on the phone is
the consent), announced via NSD `_pickwickplus._tcp.`. Phone: share icon →
"Send to TV" discovers (serial NSD resolves — FAILURE_ALREADY_ACTIVE trap),
auto-selects a single TV, code field, ConfigSender pushes the BoardConfig
envelope; TV applies (full REPLACE — phone is source of truth) and restarts
MainActivity for a fresh-store board. Envelope: board cards, custom-list
contents, blocklist, watch later, favorites, player settings. Excluded by
design: app lock (per-device), watch history/continue watching, downloads.
Protocol: length-prefixed JSON, 5MB cap pre-allocation, 15s socket timeouts,
5 wrong codes end the session, one success ends the session. 20 new JVM
tests (loopback sockets). Import code logged to logcat (adb-gated) for
scripted tests.

E2E verified 2026-08-30 on real hardware: Pixel phone → Chromecast
(Google TV), discovery + code 4532 + transfer; TV board showed the
phone's cards and Watch later shelf after the in-place activity restart, no
crashes. User drove the phone side by hand — the real flow.

## X. Profiles + PIN (2026-08-30) — implemented, installed Pixel+Chromecast, NOT verified

Local Netflix-style profiles: at launch, pick who's watching (when more than
one profile exists), then enter that profile's numeric PIN if it has one.
No accounts/servers — a profile is namespaced prefs files.

- **Data** — `data/ProfileStore.kt`: registry + active pointer in a GLOBAL
  "profiles" prefs file (JSON list of {id,name,colorIndex}; commit()).
  Namespacing via `ProfileStore.prefsFor(context, base)`: the default
  profile (id "default", name "Main") keeps the historical bare prefs names,
  so an existing install's data adopts as the first profile with zero
  migration; extra profiles get "<base>.<id>" files. Per-profile bases
  (`PER_PROFILE_PREFS` — a new user-shaped store MUST be added there):
  board, blocklist, continue_watching, custom_lists, favorites, player,
  shelf_cache, watch_history, watch_later. Deliberately shared: downloads
  (one disk), applock (device parental lock), car_state, profiles itself.
  Deleting a profile clears (not deletes — live instances stay valid) its
  prefs files + PIN; last profile undeletable.
- **PIN** — reuses the AppLockSettings engine (salted SHA-256, 5 attempts,
  5-min lockout) with a new `alphabet` ctor param ("0123456789" for PINs,
  4–8 digits; param sits BEFORE `now` so trailing-lambda call sites keep
  compiling). PIN prefs file "profile_pin_<id>" is global-scoped — a PIN
  guards entry, so it can't live behind the door it locks. `PrefsStore`
  gained `scoped` (default true = per-profile; applock/pins pass false).
  NOTE: PlayerSettings is now per-profile — captions/speed/quality follow
  the person (askedNotificationPermission re-arms once per new profile;
  harmless, system dedupes).
- **Gate** — `ui/ProfileGate.kt` (AppLock's shape): armed at process start
  iff >1 profile or the active profile has a PIN, so a pre-profiles install
  never sees any new screen. NOT re-armed on background (streaming-app
  idiom; the TV lock is the relock-on-background control). MainActivity
  branch order: TV lock setup offer → TV lock gate → profile gate → content;
  the gate replaces the tree so no ViewModel fetches for an unentered
  profile. PlayerActivity's relockedRedirect also punts to MainActivity when
  the gate is pending (task-resume hole), except ACTION_VIEW/SEND launches —
  a tapped link plays without demanding a profile pick.
- **UI** — `ui/ProfileScreens.kt`: ProfileGateScreen ("Who's watching?"
  avatar grid — colored circle + initial, lock glyph on pinned profiles;
  single-profile skips straight to PIN), PinGateScreen (keypad, dots,
  auto-evaluate at stored length, lockout countdown), PinSetupScreen
  (two-phase confirm, explicit Next/Set since length varies),
  ProfileManageScreen (board top-bar Person icon, all form factors): switch
  (target's PIN required), add, rename, set/change/remove PIN (change/remove
  verify first), delete (verify + confirm; deleting the active profile
  switches to the first remaining). Any switch = activity restart (the W
  import idiom) so every store reopens on the new profile's prefs.
- **Known edges (accepted)**: CarService keeps the profile it started with
  until its stores are next re-constructed; profile switch mid-drive applies
  on the next track/browse. A task created from an external link resumes
  without the gate. TV "Send to TV" import lands in the TV's ACTIVE profile.

9 new tests in ProfileStoreTest (codec round-trip/corrupt/clamp, nameFor
mapping, digit-alphabet accept/reject, TV alphabet unchanged); 222 green.
Release installed on Pixel + Chromecast; cold start clean (single default
profile boots straight to the board — pre-profiles behavior preserved).

### X.1 D-pad pattern as a PIN kind (2026-08-30) — implemented, installed both devices

PIN setup gained a kind chooser (FilterChips "Numbers" / "D-pad pattern",
shown only during phase 1 — kind and sequence are one decision): pattern
mode swaps the keypad for an arrow cross (↑/←/OK/→/↓ + ⌫; center OK is the
alphabet's 'C' step, never a submit) and echoes entered steps as glyphs
(TV-setup idiom — arrows are hard to hold in your head unseen), while
digits keep anonymous dots. `PinKind` (DIGITS/DPAD) stored as "kind" in the
PIN's own prefs file (absent = DIGITS, so existing PINs are untouched);
`ProfileStore.setPin/clearPin/pinKind/alphabetFor` write kind+sequence
together, and `pinSettings` builds the engine on the stored kind's alphabet.
The gate renders the matching pad ("Enter pattern", "Wrong pattern");
manage-menu wording follows ("Change/Remove pattern"). Both pads share a
72dp `PadKey` cell so they line up. 224 tests green (alphabetFor mapping +
dpad round-trip). On TV the on-screen pads are focus-navigable; raw
D-pad-key capture at the gate (blind LockGateScreen-style) is a possible
later polish.

### X.3 Car profile selector (2026-08-30) — implemented, installed both devices, NOT verified

Android Auto can be pinned to one profile, independent of who is signed in
on the phone. `ProfileStore.carProfileId` (key "car" in the global profiles
prefs; null = follow active — today's behavior; getter validates against
the registry so a pointer at a deleted profile reads null, never someone
else's data). CarService resolves it ONCE in onCreate and passes it to all
eight profile-scoped stores (WatchHistoryStore/ContinueWatchingStore/
ShelfCacheStore gained the optional profileId param the other six already
had) — so a fixed choice also removes the mid-drive-switch wobble; a
setting change lands when Auto next rebinds. UI: "Android Auto" row at the
bottom of the Profiles screen with a dropdown (Follow active profile /
each profile), captioned "The car never asks for a PIN" (media services
have no gate surface — deliberate). Device-local by design (like
car_state): NOT in the Send-to-TV envelope. Deleting the chosen profile
resets the row to Follow active.

Device-verify: create a "Car" profile with a music playlist card; Profiles
→ Android Auto → Car; connect DHU → Catalogs shows the Car profile's cards
while the phone board stays on Main; drive progress lands in the Car
profile's Resume, not Main's; delete the Car profile → row shows Follow
active and the car serves the active profile again.

### X.2 Profiles in Send-to-TV + hide-watched on channel cards (2026-08-30)
— implemented, installed both devices, NOT verified

1. **Send-to-TV carries the whole profile world** — BoardConfig FORMAT 2:
   `{format, active, profiles:[{profile, pin?, sections}]}`. Each entry's
   `profile` goes through ProfileStore's registry codec (one Profile
   serialization), `pin` travels as stored salt+hash+length+kind (never
   plaintext; AppLockSettings.exportSequence/importSequence — import resets
   the attempt budget), `sections` is the old flat snapshot per profile
   (encodeSections/decodeSections split out). collect() walks every profile
   via new optional `profileId` params on prefsFor and the six syncable
   stores (BoardStore/BlockStore/CustomListStore/WatchLaterStore/
   FavoritesStore/PrefsStore). apply() = ProfileStore.replaceAll (wipes
   TV-only profiles' data, lands registry + phone's active) then per-profile
   pins + sections. Format-1 and profile-less envelopes are REFUSED loudly.
   MainActivity re-arms ProfileGate.init after a successful import, so the
   restarted TV asks who's watching under the new registry.
2. **"Don't hide watched" (channel cards)** — finished videos are now hidden
   from channel-card shelves BY DEFAULT; card ⋮ menu gains
   "Don't hide watched"/"Hide watched" (channel cards only —
   `Card.showWatched`, JSON back-compat default false=hidden;
   `BoardViewModel.toggleCardShowWatched`). Filtered at RENDER time in
   CardSection (progressFor), so finishing a video drops it on the next
   progress refresh without refetch; a shelf emptied by the filter says
   "All watched — ⋮ menu shows them again". Topic/playlist/list cards and
   the car browse are deliberately untouched (curated/music lists replay;
   car rows already carry played checkmarks).

232 tests green (envelope round-trip incl. pins, format-1/no-profile
rejection, sections skew, pin export→import verify, showWatched codec).

Device-verify: watch a channel video to the end → it vanishes from that
card (Continue watching/search unaffected); ⋮ → Don't hide watched → it
returns dimmed with red bar; card with everything watched shows the "All
watched" line; Send to TV with 2 profiles + a PIN → TV restarts into
"Who's watching?", both profiles' boards/lists present, PIN unlocks with
the SAME digits/pattern as the phone, TV-only profiles gone.

Device-verify: Profiles icon → add "Kids" → board restarts empty for Kids;
set a D-pad pattern (chips switch pads, glyphs echo, OK adds a •) → gate
shows the arrow cross and unlocks; wrong pattern counts down attempts;
relaunch app → Who's watching grid; set PIN on a profile → entering it asks
PIN, wrong ×5 → lockout countdown; switch back → original board intact;
downloads catalog identical in both profiles; delete Kids → its cards gone
for good, own profile untouched; TV: gate renders and keypad is D-pad
navigable; car: browse reflects the active profile.

### X.4 TV enters its pattern on the remote (2026-08-30) — implemented, installed Chromecast, NOT verified

Closes the "later polish" X.1 left open. On TV a D-pad pattern is now typed
on the remote itself instead of by focus-travelling an on-screen arrow cross
— the cross was the phone's affordance leaking onto the couch, where it
means D-pad-pressing the very keys it mirrors. `DirectionCapture` (the
parental lock's full-screen key trap) dropped `private` and is now shared;
new `PinEntryFrame(blind, onDirection, onConfirm)` picks between it and the
old centering Box, so one screen serves both form factors.

- Gate (`PinGateScreen`): `blind = isTelevision && kind == DPAD` hides the
  pad, keeps the neutral dots, and reads UDLR + short-OK straight off the
  remote; subtitle becomes "Enter your pattern on the remote" and the Back
  button (unreachable when every direction is input) becomes a "Press Back
  to pick someone else" line. The verify/attempt/lockout handler was hoisted
  to one local `step()` shared by pad taps and remote presses, so the two
  routes can't drift; it now guards the lockout itself (the pad used to do
  that by being disabled).
- Setup (`PinSetupScreen`): on TV the kind chooser is gone and the kind is
  DPAD — a remote can't type digits, so offering "Numbers" there enrolls a
  PIN nobody in front of that screen could enter again. Steps come off the
  remote with the glyph echo kept, a *held* OK is the Next/Set button
  (LockSetupScreen's idiom, via `PinEntryFrame`'s onConfirm), Back cancels.
  `commit()` guards the 4-step minimum itself, since blind entry has no
  disabled button to lean on.
- DIGITS keeps its on-screen keypad everywhere, TV included: no remote has
  number keys, so there the pad *is* the input device. A numeric PIN set on
  the phone and synced over still unlocks on TV.
- Phone paths are unchanged (`blind` is false off TV).

Device-verify: TV → parental lock → "Who's watching?" → a pattern profile
shows dots and no cross, and unlocks with remote arrows/OK; wrong pattern
counts down; Back returns to the grid; a digits profile still shows the
keypad and is D-pad navigable; TV Profiles → set PIN shows no chooser, echoes
arrows, and hold-OK advances then sets.

## Y. TV player remote + board focus smoothness (2026-09-02) — implemented, installed Pixel, NOT TV-verified

Deep check of the Google TV complaints (jerky D-pad on the board and in the
player; quality chip unreachable; chapter title truncated).

Root cause in the player: the quality/chapter chips were Compose overlays
beside the `AndroidView(PlayerView)`. media3 only routes keys through
`PlayerView.dispatchKeyEvent` while a View *inside* it holds focus, and its
controller takes View focus for play/pause on every show — so the chips lived
in a second focus world the remote could not cross into, the auto-hide dropped
them out of composition mid-navigation, and once the controller hid, nothing
in the player held focus and D-pad presses reached nobody.

- Chips are now `TextView`s added into the `exo_controller` view
  (`installChips`/`syncChips`; `drawable/player_chip_bg` carries the focus
  ring). Same focus world and hide timer as the stock buttons; Up from
  play/pause reaches them. Not the overlay frame: the controller's dim sits
  above it and swallowed taps.
- `PlayerActivity.dispatchKeyEvent` (TV only): nav/OK key with the controller
  hidden shows it (focus lands on play/pause) and is consumed; media keys are
  forwarded; BACK with the controller up hides it instead of leaving.
- Chip dialogs close via `closeDialog`, which re-shows the controller on TV so
  focus has somewhere to land.
- Chapter title: chip wraps to any number of lines (max 50% of frame width);
  the Chapters dialog rows lost their 2-line cap.
- Quality rows: `RadioButton(onClick = null)` — a clickable radio was a second
  focus stop per row (two D-pad presses per line).
- Board: `dpadFocusHighlight` reads the animated fraction in draw/graphicsLayer
  only. It used to recompose per animation frame and swap border/background/
  layer modifiers in and out of the chain at fraction 0, relaying out two cells
  with a fresh render layer on every focus move.
- Checked and NOT the cause: Compose foundation 1.7.3 already uses the pivot
  `BringIntoViewSpec` on leanback devices, so shelf scrolling is centred.

Phone-verified on Pixel (chip renders, tap opens Quality). Chromecast was
offline; TV verify: board D-pad hold feels smooth; player: D-pad with chrome
hidden shows it; Up from play/pause → chapter/quality chips; OK opens dialog;
BACK hides chrome; long chapter title shows whole.

### Y.1 Down went sideways on the board (2026-09-02) — installed TV + Pixel

Compose Down search accepts a focusable whose top and bottom both lie below
the focused rect; the focused cell is scaled 5% (top rises), so a taller
sibling (2-line title next to a 1-line one) qualified and won whenever the next
shelf was off-screen/uncomposed. Fix: `minLines = 2` on the cell title so all
cells in a shelf are the same height (phones show an empty second line under
short titles).

## Z. Persistent car shuffle cycles (2026-09-06)

- Save explicit song-ID shuffle order, current song/position, and any prepared
  next cycle together. Cold playback resumption and the Recent tile preserve
  the queue's source playlist and saved progress. Legacy saves migrate at resume.
- Shuffle on anchors the current song and randomizes the others. Off uses normal
  playlist order; off/on creates a fresh saved cycle without seeking the song.
- Repeat All prepares a fresh permutation at the boundary and plays every song
  once per cycle, avoiding an immediate boundary repeat when multiple songs exist.
  Repeat Off stops at the end; Repeat One retains its single-song behavior.
- Custom-list edits reconcile on resume and during playback checkpoints: remove
  deleted entries, insert additions after the current song, preserve existing order.
- Settings changes, transitions, pause and teardown commit coherent snapshots;
  five-second playback checkpoints bound position loss after abrupt termination.
- Validation: 240 JVM tests passed; signed release build and release vital lint
  passed. Signed update installed on both devices with app data preserved.
  Real car restart/playback verification remains to be done.

### Z.1 TV video context menus (2026-09-06) — installed both devices, TV verified

- D-pad select now owns its entire down/repeat/up sequence and opens the video
  menu only on release after a hold. This prevents the opening gesture leaking
  into the popup and activating an option. Touch long-press remains unchanged.
- Recognize both timed holds and key-repeat holds, including controllers that
  reuse the original timestamp on release. Canceled/focus-lost gestures do nothing.
- Shared by board, search and downloads. Hide catalog header overflow on TV;
  retain it on phones and omit the now-inapplicable TV empty-shelf menu hint.
- 245 JVM tests passed; signed release build/vital lint passed. Installed on
  Pixel and Chromecast. Verified on Chromecast: held OK opens a persistent menu,
  D-pad moves between entries, Add to list opens its dialog, Back cancels, and
  catalog overflow buttons are absent. No playlist edits made during verification.

### Z.2 TV focus and held-menu refinement (2026-09-06)

- Search hides the back-arrow button on TV; the existing remote Back handler
  exits search. Phones retain the button.
- Video tiles keep fixed focus/bring-into-view bounds; the visual focus scale
  happens inside that box. Shelf focus gutters are 12 dp. TV board focus scroll
  uses a 180 ms eased transition with a stable 30% pivot instead of spring settling.
- Down from the toolbar scrolls to the first playable shelf, resets its horizontal
  position and explicitly focuses its first video rather than spatially choosing
  a neighboring card.
- Held OK opens at the system long-press threshold, before release. A popup key
  guard consumes the opening gesture's trailing repeats/release; fresh presses
  still activate options. Applied to board/search/download video menus.
- 248 JVM tests and signed release/vital lint pass. Final build installed on Pixel
  and Chromecast. On-TV checks confirmed opening during a sustained key hold,
  menu survival after release, and identical vertical bounds before/after Right
  and after Down into the next catalog. Final toolbar/search check pending unlock.

### Z.3 Catalog animation and cache paint (2026-09-06)

- Disabled catalog Surface.animateItem on TV. Unlike Continue Watching, catalogs
  had an extra fade/placement animation competing with focus-driven scrolling.
- Publish cached shelves together with the initial loaded board, avoiding the
  intermediate empty-card paint. Channel RSS/topic feed previews now fill only
  uncached shelves; they cannot temporarily shrink/reorder an existing cache.
- TV and mobile still share the 24-hour freshness policy: fresh cache means no
  network on open; stale cache paints first and revalidates. A completed refresh
  replaces/reranks the shelf; it is not an append-only archive of old videos.
- 250 tests, signed release build and vital lint passed. Installed both devices.
  Latest TV build launches to the profile gate; smoothness remains user-assessed.

### Z.4 Port the working Pickwick TV navigation (2026-09-06)

- Compared E:/Projects/pickwick's FocusHighlight.kt and PickwickScreen.kt. Its
  documented fixes specifically remove scaling/elevation and replace restartable
  tweens with a velocity-preserving, non-bouncing spring.
- Pickwick+ now uses the same spring (DampingRatioNoBouncy, StiffnessMediumLow),
  25% focus pivot, fixed 5 dp white TV ring without focus tween/scale, and disabled
  overscroll. Supersedes Z.2's 180 ms tween and 30% pivot.
- Added Pickwick's 400 ms held-key pacing to board navigation in both axes;
  independent presses bypass pacing. Unit coverage checks repeats and rapid taps.
- 251 tests and release/vital lint pass. Installed signed update on both devices.
  Chromecast launch passed; final subjective smoothness remains user-assessed.

### Z.5 Explicit centered TV catalog navigation (2026-09-06)

- Replaced vertical focus-driven scrolling with one board controller. Up/Down
  selects the adjacent playable catalog, restores its visible remembered video,
  and centers the entire catalog (including its header) in one 240 ms animation.
  Automatic vertical bring-into-view returns zero, preventing a later correction.
- Horizontal shelves keep the Pickwick spring/pivot independently. The explicit
  vertical tween has one fixed destination and is not restarted by focus bounds.
- Half-viewport end padding permits the first/last catalog to center. Empty
  catalogs are skipped; Up from the first catalog returns to normal toolbar focus.
  Toolbar Down explicitly returns to the first video in the first playable shelf.
- Added centering checks for different row heights and lazy-list padding origins.
  253 JVM tests and signed release/vital lint pass. Installed on Pixel and TV.
- TV launch succeeds, but the profile pattern gate prevents visual verification
  of this version until the user unlocks it. Do not infer smoothness from tests.
- Stremio's linked stremio-core repository is the shared state engine; its README
  does not establish the Android TV renderer's navigation implementation.
- Follow-up recording after unlock showed an intermediate focus landing before
  the scroll became visible (about 460 ms between recorded frames). Revised the
  controller to scroll first, then transfer focus at the centered destination.
  Rebuilt (253 tests pass) and reinstalled both devices; comparison recording is
  pending the profile unlock after this second installation.

### Z.6 TV catalog deck, continuation pages, and stable focus (2026-09-06)

- TV uses a dedicated three-page deck (current + adjacent catalogs), with one
  centered selectable catalog. Motion translates retained graphics layers rather
  than remeasuring a vertical lazy list each frame. Fixed header/card dimensions,
  readable TV typography, adjacent catalog cues and position/remote hints.
- Row scroll states and selected video IDs survive leaving the retained pages.
  Back returns to Search in the toolbar; Down enters the first catalog/video.
  Rapid input keeps at most one pending adjacent step. Thumbnail crossfades are
  disabled on TV. Preview alpha uses ModulateAlpha to avoid large offscreen buffers.
- Keep source/destination focus targets enabled during the handoff, transferring
  focus directly before disabling/removing the source. Fixes the transient profile
  icon highlight reported after the initial deck installation.
- Channel upload tabs (including uploads-playlist fallback), remote playlists,
  and topic search expose continuation pages. Near-end navigation prefetches;
  new videos append with ID deduplication, increasing the count without changing
  existing positions. Right at a true end stays on the final video. Errors retain
  the catalog and permit Right to retry. Local saved lists remain finite.
- Expanded videos are saved in ShelfCacheStore. Refreshing a first page keeps the
  previously loaded tail, while a complete remote snapshot can remove stale items.
  Continuations are reconstructed from cached contents after process restart;
  no opaque extractor tokens are persisted. Duplicate/filter-only bursts are bounded.
- 258 JVM tests, signed release build and vital lint passed. Installed both devices.
  Before the final focus patch, live TV checks verified 30 -> 60 videos, finite
  Watch later boundary, Back/toolbar entry, and restoration of the identical fourth
  video after navigating three catalogs away and back.
- The initial deck's isolated 10-transition sample recorded 14.78% janky frames
  (203 total), so do not describe this as zero-lag. Initial mixed-session baseline
  was 49.01%, but those samples are not a controlled benchmark comparison.
  Final focus-flash recording and restart-cache check pending profile unlock.
- Final follow-up before the ring refinement: TV restart restored Al-Shazzam at
  60 videos. A recording of three transitions showed no profile focus flash.
  The final 10-transition sample was 17.14% janky (175 frames); residual stalls
  remain, so no zero-lag claim. Measurements are saved under app/build/tv-deck-*-framestats.txt.
- Ring refinement: toolbar gets 8 dp bottom clearance. TV video combinedClickable
  uses no ripple/focus indication, removing the white focus haze. The destination
  video now receives focus when the precomposed deck starts moving, so its ring
  travels with the page and is visible at landing. Supersedes Z.5's delayed-focus
  workaround, which was needed for the old vertical scrolling list.
- 258 tests and release/vital lint still pass; ring refinement installed on both.
  Final visual inspection pending unlock after that installation.
- Final TV visual check: toolbar Search ring is fully visible including its bottom;
  focused video titles/artwork have no default white focus haze. The recorded
  frames show the video outline present at landing. Expanded Al-Shazzam remains
  at 60 videos. No further code changes after the validated device installation.
- Loading status follow-up: replaced the loading ellipsis, status separator,
  and retry dash with plain ASCII ("Loading more...") after reported question-mark
  glyphs. Signed release/vital lint passed; installed on both devices.

### Z.7 TV channel picker (2026-09-06)

- Added a Channels toolbar button and Left-from-first-video shortcut. A five-column
  modal grid lists saved catalogs by name/initials without network artwork requests.
  It opens at the current catalog, with name search, Your order/A-Z, and Favorites.
- Selection jumps directly, retaining the destination row's LazyListState and
  remembered video. Back/Close restores the original catalog or toolbar button.
  Choosing outside the board's Favorites filter switches the board back to All.
- Grid D-pad edges are explicit, including incomplete final rows; Up from the first
  row returns to search. Focus requests cancel superseded requests. TV keyboard
  Search hides the keyboard and focuses the first matching result.
- Tiles reserve two title lines. Picker results include playable channels, topics,
  playlists, and derived saved shelves, matching the TV board's catalog set.
- 262 JVM tests, release build and vital lint pass; final build installed on both.
  Live TV verified 43-to-1 search filtering, direct opening of Vsauce, Left reopening
  with Vsauce highlighted, and direct access to catalog 40 (Kevin Wood).
  Final Back/remembered-video check pending an idle remote after installation.
- Z.7 refinement: toolbar/catalog-picker, sort and filter controls use vector icons.
  The filter dropdown includes All, Channels, Topics, Playlists, Saved lists and
  Favorites. Small type labels remain visible on every tile.
- Grid tiles are 72 dp high with one-line names. Only the focused name marquees
  (80 dp/s, 450 ms initial delay). Channel logos load for composed tiles on the
  bounded background lane, then persist with the card; Coil caches image bytes.
  Topics/playlists use available cover thumbnails; missing artwork keeps initials.
- 265 tests plus release/vital lint pass; installed on Pixel and Chromecast.
  Compact-grid device inspection pending profile unlock.
- Compact TV grid visually checked: cached channel logos, three full rows plus a
  partial fourth, and focused one-line marquee visible on Chromecast.
- Phone now opens the same searchable catalog picker from a hamburger menu.
  Responsive two-column tiles (three on tablets), persistent sort/filter labels,
  and direct scroll to the chosen catalog. All saved phone catalogs are included.
  Toolbar keeps Search visible; other actions are in the labeled menu.
- Release build, 265 JVM tests and vital lint passed; installed on both devices.
  Phone visual verification awaits device unlock (Android lock screen).

## AA. Music Discover via OpenRouter (2026-10-09) — implemented, NOT installed

One-off Discover screen (no new card type yet): a list's titles go to an LLM
through OpenRouter, which describes the listener's taste and recommends
recordings grouped by style; each recommendation is found on YouTube by search.
- Entry points (phone/tablet only; hidden on TV): card ⋮ → "Discover similar
  music" on saved-list and playlist cards; "Discover" button on the Favorites
  shelf header.
- Settings screen (hamburger → Settings; also Discover's gear): app-wide,
  section-per-feature (SettingsSection), autosaving, no Save button. First
  section "AI · Music Discover": masked API key + model picker. ModelCatalog
  loads OpenRouter's public /models (no key), keeps text-out +
  structured_outputs models from Anthropic/OpenAI/Google/xAI/DeepSeek/Meta/
  Mistral/Qwen, newest 4 each, drops :free/:batch variants and ~aliases; shows
  ≈cost per run (5k in / 2.5k out tokens). Cached in `ai_models` prefs, 24 h
  TTL, refreshes behind the cached list; custom model ID field for the rest.
- AiSettings: OpenRouter key + model in unscoped prefs `ai.xml`, excluded from
  cloud backup, not in the Send-to-TV envelope. Default model
  `google/gemini-3.8-flash` (live catalog checked 2026-10-09, supports
  structured output). Never built in: the APK is a public release asset.
- OpenRouterClient: one POST, `response_format: json_schema` (strict) +
  `provider.require_parameters` so routing never drops the schema; 120 s read.
- MusicTaste (pure, tested): title/channel noise cleanup, even sampling to 150
  songs, prompt + schema, lenient parse (dedupe, max 2 per artist). The model
  names artist+track only, never ids. bestMatch scores the top 6 search hits:
  track+artist words must match, rejects karaoke/reaction/8D/Shorts/1 h mixes/
  live streams, penalises unrequested cover/live/remix, prefers the artist's
  own / "- Topic" / VEVO upload. Songs already in the list are filtered out
  (by title before search, by id after).
- DiscoverCacheStore: last answer per source + resolved videos + misses, so
  reopening is instant and free; Regenerate sends earlier picks as "avoid".
- Rows: Preview (inline audio-only ExoPlayer in DiscoverViewModel, chunked
  fetch, scrubber under the playing row; pauses on app background, stops on
  leaving) and Add. Tap thumbnail/title = full player. Added rows leave the
  screen and the cache for good.
- Add target chip: Favorites source → Favorites; saved list → that list;
  YouTube playlist → "<playlist> · Discover" saved list, created on first add
  (YouTube playlists can't be written without login). Switchable per session.
- 28 new JVM tests (MusicTasteTest, ModelCatalogTest); 293 total green; debug build OK.
Device-verify: Settings → paste key, open model picker (list loads); ⋮ on a music playlist → Discover;
preview a row, scrub, add; reopen = cached, no spinner; Regenerate = new picks.
