# CLAUDE.md — upscale-relay-android

Android client for the upscale relay: browses a GPU server's library, receives
the upscaled HEVC downlink over a private TCP socket, and plays it in libmpv
with the original file's audio and subtitles pulled straight from the server
over HTTP. The server lives in the sibling repo `../upscale-relay` (Python) —
its `CLAUDE.md` covers the pipeline, and `docs/PROTOCOL.md` the wire format.

Read `README.md` (architecture, libraries), `DEVELOPMENT.md` (verification
workflows, buffering/failure behaviour), `docs/ANDROID_CLIENT.md` (phase plan,
acceptance gates, seek-latency history), and `docs/ANDROID_DEVICE_NOTES.md`
(physical-device record).

## Layout

- `app/` — Compose UI, `RelayViewModel` (session orchestration, seeks,
  telemetry, watchdogs), `PlaybackService`, `DownloadService`, DataStore
  prefs.
- `relay-protocol/` — framing, handshake, JSON messages, golden fixtures
  shared with the Python server.
- `relay-client/` — control WS, downlink receiver, per-epoch bounded queue and
  loopback server, session state machine, failure taxonomy, `DownloadManager`.
- `relay-demux/` — SAF `MediaExtractor` uplink for local files plus a private
  Range-capable `127.0.0.1` HTTP bridge.
- `player-mpv/` — `MPVLib` JNI (adapted from mpv-android) and
  `MpvPlayerEngine`, the only place mpv options and commands are set.
- `native/` — scripts that fetch the pinned libmpv binaries; no NDK needed for
  an ordinary build.

## Commands

On the Windows machine there is no `local.properties` and `java` is not on
`PATH`, so every Gradle invocation needs these first (on Linux, point
`JAVA_HOME` at a JDK 17 and `ANDROID_HOME` at the SDK):

```sh
export JAVA_HOME="/c/Program Files/Android/Android Studio/jbr"
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME="C:\\Users\\<user>\\AppData\\Local\\Android\\Sdk"
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest :player-mpv:test :relay-client:test \
          :relay-protocol:test :relay-demux:testDebugUnitTest
```

Releases: Android `major.minor` versions follow the paired Upscale Relay server
release (starting with `v1.2.0`; patch numbers may still differ for one-sided
fixes). Bump `versionCode`/`versionName` in `app/build.gradle.kts`, add
`release-notes/v<x.y.z>.md`, merge, then push a `v*` tag — `.github/workflows/
release.yml` builds and publishes the signed APK with those notes. The tag has
to be `v` plus `versionName` exactly, or the workflow stops before building; a
tag with a suffix (`v1.3.0-rc.1`) is published as a prerelease.

## Debugging on the device

General rules and commands are in the global `android-device-debugging` skill
([brpjerry/skills](https://github.com/brpjerry/skills)); load it before
anything that touches a device. In short: look at what is installed before any
install, keep one debug build and overwrite it, treat its data as disposable,
and never touch the signed release app or its data. What follows is only what
is specific to this app.

- **Reproduce on the `passthrough` model first.** The server's GPU is shared
  with whatever its owner is doing, so a real model can quietly fall under
  realtime — and a starved pipeline looks exactly like the client bugs you are
  usually chasing: dropped frames, rebuffers, stalls. Passthrough removes
  inference; put the model back once the behaviour is understood. You are
  measuring contention, not the bug, when `/status →
  sessions[].pipeline.fps` sits below the source frame rate, mpv `cache`
  drains toward zero, or the app raises its own "server is not keeping up"
  banner. This cost a round of confounded frame-drop measurements on
  2026-07-26. Match the *network* too: a tier the Wi-Fi cannot carry starves
  the client just as effectively (`average_mbps` in the telemetry snapshot).
- **Debug builds always carry the debug icon.** `app/src/debug/res/drawable/
  ic_launcher.xml` (amber, hazard-striped corner) shadows the OLED-black
  Scale Frame release icon in `app/src/main`, so a debug install is recognisable
  on the tablet at a glance. Never give a debug build the release icon: do not delete or
  bypass that file, do not point the manifest's `android:icon` at a different
  drawable for debug, and when the release icon changes, redraw the debug
  variant alongside it rather than letting the two converge. This holds for
  co-installed (`-PcoinstallDebug=true`) builds too.
- **The one debug build lives at `org.upscalerelay.android.debug`.** Build
  device installs with `-PcoinstallDebug=true` (the device tests refuse any
  other id). The prefix to list is `org.upscalerelay`. Check the `DEBUGGABLE`
  flag of a build at the base id too: on 2026-10-09 the tablet carried two
  amber icons because a debug build at `org.upscalerelay.android` had been
  taken for the release app and a second one was installed beside it.
- Debug and release share an `applicationId`, so a debug build cannot go
  over a signed release. `-PcoinstallDebug=true` adds the `.debug` suffix so
  the one debug build can sit beside a signed release and leave its data
  alone. That is all the flag is for; it never licenses a second debug
  build.
- **No address of a real server or device goes into this repo**, which is
  public. The app has no default server, a device test takes its relay as
  `-e auditHost`, and tests and docs use example addresses (192.0.2.x).
- Disposable debug data here means settings, watch history and the library
  cache: clear them, mark files watched or change the host without asking, and
  never back them up first.
- `files/phase4-latest.json` is written every second and is the fastest read
  on drops, A/V error, buffer, and transport rates:
  `adb shell run-as <applicationId> cat files/phase4-latest.json`.
- mpv is quiet by default (`msg-level=all=warn,vd=info,vo=info` in
  `MpvPlayerEngine`). Raising it to `all=v` in a debug build prints the lines
  that actually explain playback decisions — `refresh seek to <pts>` per
  external demuxer, `first video frame after restart shown`, `audio ready`,
  `playback restart complete @ <pts>`. `demux=trace` on top of that shows the
  cached-seek decisions. Revert before committing.
- mpv events reach logcat as `V mpv : event: <name>`; app state as
  `D RelayAndroid: controller state=<state>`.

## Hard rules

- **For local or confirmed-external relay loads, attach the original media
  after playback starts, never on `loadfile`.**
  mpv positions an external demuxer at the current playback time *when the
  track is selected*, and during load that time is zero. The relay stream
  carries only the tail of the file from the seek target, so `audio-file` /
  `sub-files-append` left the audio and subtitle demuxers at the start of the
  original file and mpv reached the epoch by decoding everything before it —
  13–20 s of black screen after a far seek, scaling with the seek target.
  `MpvPlayerEngine.attachExternalMedia` adds them with one `audio-add` on the
  first `PLAYBACK_RESTART` instead.
- **Never `audio-add` a confirmed muxed epoch.** Only
  `session_opened.aux_tracks == "muxed"` authorizes omitting `/media`; a
  request is not confirmation. Muxed reloads re-enumerate fresh Matroska
  tracks and remap explicit choices by descriptor/occurrence, including
  subtitles-off. Numeric mpv IDs are not protocol identity.
- **Cached attachment confirmation is all-or-fail.** Materialize the complete
  verified font view before `loadfile`; never silently add `/media` after the
  server omitted attachment bodies. Bearer tokens belong only in the
  Authorization header and must never enter URLs, DataStore, telemetry,
  ordinary logs, or exception text. Cancellation must close and join the
  response writer before deleting its temp/view or tearing down the session.
- **A paired server's credential goes to that host and port only**
  (`ServerCredential`, PROTOCOL.md §7.1). Every controller is made by
  `newController`, which looks it up for its address; `ControlChannel` adds it
  to every request except attachments, which have a token of their own. mpv
  gets it for the server's `/media` through `http-header-fields`, set just
  before the tracks are attached and cleared by every load: the option outlives
  a load, and a header left over would go to the next file's source. It is stored in `PairedServers`, not DataStore,
  so the settings backup cannot contain it. The same goes for the pairing
  code: not in `RelayUiState`, not in a log.
- `--start=<target>` on the load does not fix the first rule's problem (the
  external demuxers left at zero) and was tried on the device: the
  loopback stream is a live one-shot socket, so mpv rejects the seek
  (`Cached seek not possible` / `Cannot seek in this stream`). A back buffer
  and `demuxer-seekable-cache=yes` do not help either — the epoch carries one
  keyframe, so there is no cached range to seek within.
- **The epoch loads `pause=yes`** (`relayLoadOptions`). Without it the picture
  runs on alone for the second the attach takes, and mpv reconciles that drift
  against a freshly started audio track: an A/V desynchronisation warning and
  tens of dropped frames on *every* stream start. The hold is lifted, with the
  caller's real pause intent, on the first `PLAYBACK_RESTART`: by
  `attachExternalMedia` once the added tracks are in place, and by
  `completeMuxedRestart` for a muxed epoch or a source with no auxiliary
  tracks, after it has re-applied the track choices. A load path that reaches
  neither leaves playback on its first frame.
- Adding a track mid-playback needs the `select` flag; `auto` only marks the
  file as a candidate and leaves it unselected (verified — it produced no
  audio at all). Explicit user track choices are remembered in the engine and
  re-applied after each attach so a seek cannot revert them.
- **One external add, never a matching second add.** Confirmed subtitle-only
  sources use one delayed `sub-add` with no audio-ready wait. Confirmed sources
  with no auxiliary tracks use no external attach. Missing source metadata
  retains the single `audio-add` compatibility path. mpv exposes *every* track
  of an external file, so the audio add already contributes this file's
  subtitle track; a second add only opens a duplicate HTTP demuxer that
  re-parses and re-seeks the same file (5+ seconds of it on a busy link) and
  makes every audio and subtitle entry appear twice in the track list. The
  subtitle has to be selected explicitly afterwards, because mpv auto-selects
  subtitles only when a file is *loaded*, not when tracks appear on one.
- **`audio-add` returning does not mean audio is ready.** mpv still has to
  seek that demuxer and decode. Releasing the pause hold when the command
  returns let the picture run for the couple of seconds that took — the exact
  drift the hold exists to prevent — and the primed-but-starved audio output
  then underran. Wait for `audio-pts` to become valid (capped, so a silent
  file cannot strand playback).
- **Measure A/V drift with `avsync`, never `position - audio-pts`.** The
  latter includes the user's audio-delay setting, so a standing 4 s delay
  reads as a permanent 4 s fault; the drift watchdog would then reload the
  epoch every cooldown, forever. mpv applies the delay and reports the
  residual error, which stays microscopic either way (verified on device:
  4.0 s delay ⇒ `avsync` 0.0000 s).
- Relay loads set `network-timeout=0` (`relayLoadOptions`): an intentional
  pause can leave the loopback stream silent indefinitely, and the ordinary
  10 s would end the file. The option is per file, not per stream. While a
  relay file plays mpv's `network-timeout` is 0 for everything (measured on
  the device 2026-10-09: 10 idle, 0 during the relay file, 10 after close),
  so the external demuxer that `audio-add` / `sub-add` opens during that file
  is opened under 0 as well. Nothing gives it "the ordinary timeout", as this
  rule used to say: do not count on mpv to time out a stalled `/media` or
  local-bridge read. (A 90-second pause and resume did keep external audio
  alive on the device.)
- Never pass `start=` to place relay playback. `rebase-start-time=no` means
  the stream's absolute Matroska PTS already position it.
- Keep the dedicated blocking downlink and loopback threads. No media packet
  may cross the Compose/coroutine UI path.
- The pre-mpv queue is bounded by bytes (256 MiB), mpv's forward cache by
  bytes: the "Cache size" setting (768 MB default, 256 MB-5 GB, the
  desktop's choices; `MpvPlayerEngine.setCacheSize`, applied without a
  restart). Backpressure must stop producers, never grow memory.
- **The server keeps the cache filled (PROTOCOL.md §5).** Every open sends
  `buffer_target_ms` as the cache's length at the tier's nominal bitrate
  (`cacheTargetEstimateMillis`), and every `buffer_report` sends the cache
  size over the bitrate mpv holds (`cacheTargetMillis`, from one
  `demuxer-cache-state` notification's `fw-bytes` and `cache-duration`;
  separate properties update apart). The target sizes mpv's cache only; the
  pre-mpv queue stays slack. A session whose `session_opened` confirmed no
  target is on a server that keeps 10 s, and the setting's hint says so.
- **No replacement session until the server has confirmed the previous one
  released.** Teardown waits for the server's `closed` acknowledgement; a
  state notification, EOF or timeout is not confirmed native cleanup. When the
  control connection is already dead (a tablet that slept, Wi-Fi that dropped)
  that acknowledgement cannot come, and treating its absence as the hard stop
  ended playback with "Server did not confirm resource release" on every
  wake from a long sleep. `disposeController` now records the session
  (`unconfirmedRelease`) and every session open first runs
  `confirmPriorRelease` on the new connection: `GET /status` has to stop
  listing that `session_id` with `restart_required` false
  (`RelaySessionController.awaitReleased`, bounded at 60 s: the server may
  need 30 s to notice the dead connection and 15 s more to close). The server
  delists a session only after its native close has returned and sets
  `restart_required` when that close failed, which is what makes this a
  confirmation and not an assumption; on the device the wait is real, 16 s
  until the server's heartbeat noticed the dead socket. Still listed at the
  deadline, `restart_required`, a `/status` that cannot be read, and a lost
  connection whose session id was never learned all remain the hard stop
  (`cleanupFailure`). An unreachable server settles nothing and the question
  stays open for the next connection. Any new place that opens a session must
  call `confirmPriorRelease` first. A session opened for a resume is held
  for its grace period (120 s) past that 60 s, so `UnconfirmedRelease` keeps
  its resume token (in memory only, never logged) and `awaitReleased` first
  takes it over and tears it down on a connection of its own (§1.1 step 0;
  the controller's own connection is still needed for the next open). The
  token goes only to the host and port that issued it and a server with the
  issuer's `server_id`; a refused takeover leaves the verdict to `/status`.
- Stop and await the player's command queue before retiring loopback,
  external-media, font or HDR relay owners. Native initialize/destroy run off
  Main and preserve the process-global JNI ownership barrier.
- Seek inactivity is extended only by advancing subtitle-index coverage for
  the current epoch, and while the control connection is being resumed
  (nothing can arrive then; the resume bounds that wait). `seek_ready`
  acknowledges the flush, not playable media.
- **A lost control connection is resumed, not failed, when the session
  allows it (PROTOCOL.md §1.2).** Every open asks for `resume` where
  `capabilities.session_resume` says so. `RelaySessionController.
  onControlFailure` then keeps the downlink, queue, loopback and uplink
  running, so mpv plays on from the buffer, and `resume` reconnects:
  `hello`, then `resume_session` with the token, each attempt bounded at
  10 s, with 0.5-5 s backoff, until the server's hold has certainly ended
  (`resume_grace_s` plus its 30 s heartbeat window, renewed once per outage
  after an attempt that sent `resume_session`) or it refuses. This is the
  one timer-driven reconnect, and it is allowed because it is bounded by the
  hold and says nothing while it runs: the player shows a quiet
  "Reconnecting to the server…" note (`resumingConnection`), never an
  error. A network appearing makes the next attempt at once
  (`networkAvailable`). The token goes only to a reconnect whose
  capabilities still advertise `session_resume` and name the issuing
  `server_id`, and the WebSocket refuses redirects. An abandoned attempt is
  cancelled, never closed with 1000, which would end a session the server
  may already have handed it. Catch-up: a seek whose `seek_ready` never came
  is answered by `session_resumed.epoch` when the server had it and sent
  again when it did not (`seekReady`); the newest play/pause is sent when
  the server's state differs. Buffer reports pause meanwhile. A media
  connection `session_resumed` reports gone, a refusal, or the deadline
  fail the session as a lost connection always did, and the ViewModel
  reopens as before; a 4001 close (another connection took the session)
  fails it as rejected and drops the token. `ControlChannel` tells its owner
  of a loss before it fails the waiters, so a waiting seek finds the resume
  already under way.

- **Read where the user is with `RelayUiState.userPositionSeconds()`**, never
  `mpvMetrics.positionSeconds`, for anything that moves relative to it or
  resumes from it (skips, chapter steps, reconnect, settings restart, the
  hand-over to the original). A relay seek reloads the stream, and from the
  reload until the new epoch plays mpv's reported position is the stale old
  one and then zero. Reading it turned a second "back 1:25" into a jump to
  0:00. Only end-of-file checks of a relay stream want mpv's real position
  (`endPositionSeconds`).
- **Forward seeks inside mpv's demuxer cache keep the current relay epoch.**
  When a seek target lies strictly ahead of playback inside mpv's reported
  `demuxer-cache-state` `seekable-ranges` (and neither `allowCache = false`
  nor a display-transfer / HDR-presentation change nor a smaller PiP HDR relay
  requires a new epoch), `MpvPlayerEngine.seekCachedForward` issues
  `seek <target> absolute+exact` directly and confirms acceptance via
  `MPV_EVENT_SEEK` (250 ms cap) before falling back to a relay-protocol seek.
  `CachedSeekCoordinator` maintains a seek floor across back-to-back seeks
  while `time-pos` is still stale, holds `seekTargetSeconds` until the seek
  lands, resets the stall watchdog window on acceptance, and refreshes UI
  position and the buffer snapshot the reporter sends next (≤500 ms) on landing
  instead of waiting for the 1 s metrics tick.
- **A playback setting reaches the stream only through
  `applyStreamSettings`, once nothing is opening.** Model, quality, fit,
  resize algorithm and "Use 10 bit video" can
  change while an open, reconnect or file advance runs. That work may or may
  not have read the new value, and until it publishes, the session on screen
  may be the file being left. So the decision waits for `openingJob`,
  `reconnectJob` and `autoAdvanceJob`, then compares what the published
  session was opened with (`streamOpenedWith`, `StreamSettings.carrying`)
  to the settings now (`settingsRestartNeeded`, whose per-setting gates
  judge that session): any number of changes make one restart, none if they
  cancel out. A settings restart still running is replaced, and a reconnect
  or advance that starts cancels it, since each reads the latest settings.
  An open's write-back of the model and tier it resolved (`settledChoice`)
  keeps a choice made while it ran, and saves the model only when it adopts
  the server's. A new setting a relay open reads belongs in
  `StreamSettings`, and a new path that publishes a relay session sets
  `streamOpenedWith`, and its start as the seek target (`startTarget`): the
  waiting restart runs the moment it publishes, before mpv reports any
  position, and `userPositionSeconds()` would otherwise give it the
  previous file's position, or zero over a resume point. Until 2026-11-04 a change during a reconnect or an
  open from the library was lost, a change during an advance started a
  restart at the old file's position beside the advance's open, and an open
  put the model it had read back over a newer choice
  (`SettingsRestartDeviceTest` fails on that code). An advance also clears
  `session` and `sessionDescription` until the next file publishes, and
  progress saves and the end-of-file mark skip it: `activeOrigin` is the
  next file by then, while mpv still reports the old one.
- **Play and pause go through `PlaybackControl`, never to the controller
  directly.** A pause can come at any moment (Space, leaving the app, and once
  a video has played also a headset, the notification or another app's sound),
  so also while a file opens, a reconnect runs or the next file loads.
  `ui.paused` always holds what the user wants. Only a published stream
  (`streamOpenedWith` set and `SessionState.hasStream`) is told at once; one
  still being made reads it in `PlaybackControl.start`, which every path that
  publishes a relay session reaches through `startStream`. Do not suspend
  between publishing and that call, or a pause can fall in between. A seek
  while no stream is published waits in `seekTargetSeconds`
  (`PlaybackControl.seekLater`), which `restartPlayback` reads just before it
  seeks the new stream; one that comes later still runs after publishing. Only
  between two files is it dropped.
- **Nothing plays or loads out of sight.** `onStop` pauses (Picture-in-Picture
  is in sight), media controls are ignored (`inSight`), and `restartPlayback`
  takes the old stream down at once but waits in `connectInSight` for the app
  to come back before it opens the next. A load without a Surface waits
  out the player's connect window, fails and reconnects, which opened a new
  session on the server every 30 seconds. The Surface goes a moment before
  `onStop`, so what runs on its own meanwhile, like the drift watchdog, asks
  `playerEngine.hasSurface()`.
- **Upscaled downloads run in the process, not in the ViewModel.**
  `Downloads` holds the one `DownloadManager` (relay-client, plain JVM, tested
  against an HTTP server there); `DownloadService` only keeps it alive. The
  contract is PROTOCOL.md's in the server repo.
  - A growing file's bytes never change except its start, which the server
    writes again at the end. So the length of the partial file is where to go
    on, and the last step fetches the first `head_size` bytes once more. That
    start holds the fonts (tens of MB): it streams to disk like the rest.
  - One `request_id` per wish, sent again with every repeat of the POST, or a
    lost answer renders the video twice. A 404 means the job is gone and its
    bytes with it: the partial file goes too.
  - 429, 503 and no answer only wait. 400 fails the download. Storage errors
    keep the partial file and the job, except a file too large for its folder.
  - Locks are held only while a file comes (`Download.isMoving`). Waiting for
    a server must not keep the device awake.
    A queued job is looked at every five seconds at the latest, and at once
    when a download before it ends (`lookAgain`): the server starts the next one
    without telling anybody.
    `wake` also restarts the time after which a silent server is given up;
    the service's alarm therefore uses `lookAgain`.
  - A picked folder needs `rw`, a seekable descriptor, renaming and deleting
    (`DocumentDownloadStorage.check` tries them when it is picked). A provider
    answers for a card that is out as it does for a deleted file, so `exists`
    asks the folder too: "gone" starts a download over, "out of reach" must not.
  - `downloadScreen` is what a download is made for: full screen and HDR,
    never the window or the battery saver of the moment. A new setting an open
    reads goes into `UpscaleSettings`, which both use.
- **A playing download has no relay session.** `playingDownload` is set,
  `session` is null and `directLocalFallback` true. Whatever reconnects or
  restarts a stream asks `playsWithoutRelay` first; the connection behind the
  library stays as it is, and its failure must not reach the player.
- **Every start of playback asks for the audio focus first (`AudioFocus`).**
  Another app can have taken it since the last one, for good or for a moment,
  and a permanent loss ends the request: only a new one gets later
  interruptions reported. A refusal leaves the video paused. The focus coming
  back plays on only what the interruption had paused, and only where the app
  may play by itself.
- **Settings are saved through `persist` and read back once.** `SaveQueue` runs
  every save in the order it was asked for and turns a failed one into a log
  line and one toast; a save launched on its own can land out of order, and
  one that throws ends the app. After launch the UI state owns the settings:
  a DataStore snapshot is only the echo of an earlier save, so `withStored`
  takes history, recents and progress from it and leaves the rest alone. A
  new setting goes in `withSettings`, which launch and a backup import apply.
- **The picture always runs full size under a display cutout.** Never shrink
  the player, pad the picture, or reduce the size negotiated with the server
  for one: on the tablet that costs 28 rows, and the owner rejected it
  outright (2026-10-09). Only the controls mind a cutout, and the top bar
  does not avoid one in the top edge (`playerControlInsets()`): its title and
  buttons sit at the two ends, and padding the whole bar down by the cutout's
  height left it hanging below a strip of bare picture. The sides and the
  centred bottom controls still keep clear of one. Android would not keep an
  app out of the cutout anyway: `LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER` is
  ignored for an app targeting SDK 35+ on Android 15+ (verified on Android
  16).
- **Each player control owns its interaction source.** A shared
  `MutableInteractionSource` draws one press on every control it was given
  to. Use `rememberPressReporting(shared)`: the control shows its own press
  and forwards it, so the auto-hide timer still sees it.
- **A press that misses a control must never reach the picture.** The gesture
  layer under the controls is hit directly everywhere, and a direct hit beats
  an icon button's 48dp minimum touch target. So a button was hit only inside
  its 40dp circle (70 px, 6 mm on the tablet), and a press on its edge counted
  as a tap on the picture: the controls vanished and the button then took two
  more presses. Found on 2026-10-09 with `adb shell input tap` while chasing
  the lock report below, which it did not explain. The control bars take
  their own presses (`absorbMissedPresses`), which also gives the buttons
  their minimum target back; keep it on any bar, and keep controls inside a
  bar that has it. The lock, in both states, is a `LockButton` whose target
  runs out to the screen corner. Locked, a press on the picture only brings
  the unlock button up and restarts its timeout; it never takes it away.
- **The tablet cancels ordinary presses on the player's top bar as palms, and
  `PalmCancelRescue` gives them back.** In landscape the Tab S9 Ultra's touch
  controller raises its palm flag on fingertip presses in the top 9 mm of the
  screen: 22 of 44 presses on the lock (2026-10-09), all at y <= 85 px, none
  of the seven at y >= 91 px. The system then delivers `ACTION_CANCEL` with
  `FLAG_CANCELED` and, 14-17 ms later, the `ACTION_UP`; the button lights up
  and nothing happens ("the lock takes several presses"). The top bar's
  buttons sit in that strip because the bar starts at the top edge, under
  the notch, and the owner chose to keep it there and accept those presses
  rather than move the controls down. `MainActivity.dispatchTouchEvent` holds
  such a cancel and delivers the up in its place, only in the player, only in
  the top 64dp, only for one stationary pointer whose up follows within
  50 ms. Do not widen any of those: a palm that really rests there keeps
  producing cancels and is still rejected. Scripted input cannot show this
  bug (`input tap`, Compose tests and UiAutomation never pass through the
  touch controller), so "works with injected taps" proves nothing about
  presses near a screen edge. Diagnose with real fingers:
  `adb shell getevent -lt /dev/input/event<N>` shows `EV_KEY 0118` (Samsung's
  BTN_PALM) and logcat shows `InputReader: Btn_palm` when it happens.
- **Whatever opens a window over the player hides the system bars in that
  window too.** A bottom sheet, dialog or menu is a window of its own, and
  the status and navigation bars follow whichever window has focus, so a
  plain `ModalBottomSheet` brought both back over the picture for as long as
  it was open. The player's sheets go through `PlayerSheet`, which asks for
  the bars hidden on the sheet's own window (`dialogWindow()`). Anything new
  that opens over the player does the same.

- **Name `pq` only while the picture is shown as HDR.** Every open asks a
  capable server for `high_bit_depth: "hdr"` (`downlinkDepth`) on a device
  whose hardware decoder takes HEVC Main 10 at the display's size
  (`decodesHevcMain10`); elsewhere it asks for nothing and stays 8-bit, and
  names no display. With deep colour goes `display_target`
  (`displayTargetFor` in `HdrPresentation.kt`; the controller sends only what
  `capabilities` advertise): `pq` at the display's `desiredMaxLuminance`,
  with no `sdr_white_nits`, while the Activity's display shows HDR10 or HLG
  (`MainActivity.reportDisplayHdr`; `getHdrCapabilities` already leaves out
  the types the user turned off), "Show HDR videos in HDR" (`hdrOutput`,
  default on) is on, the API is 33 or later, and the battery saver is off
  (it turns the panel's HDR boost off). `sdr` anywhere else, so the server
  maps Dolby Vision and HDR10+ for SDR. An open does not know its source yet
  and names the display an HDR video would be shown on, as the desktop does;
  the server maps only HDR sources. Every seek names it again
  (`RelaySessionController.seek(displayTarget)`), so a seek after a change
  remaps a mapped session from that epoch on. An epoch plays on the PQ output
  only when the target is `pq` and its own `downlink_color` is HDR
  (`videoOutputFor`); every other epoch, an unknown colour included, plays on
  the 8-bit `gpu` surface as before, where mpv tone-maps. When a condition
  changes during an HDR video (`hdrPresentationStale`: a mapped epoch made for
  the other display, or an output that no longer fits), `reloadIfHdrStale`
  reloads at the current position through a relay seek. Never in the
  background (no Surface: the load would wait out the connect window), and
  bounded by a cooldown. Picture-in-picture is not a condition: the PQ layer
  plays on in the small window, though the panel drops its boost, and a switch
  would cost a reload as the window shrinks. Each epoch's colour and mapping
  come from its own `seek_ready` (`SessionInfo.describedBy`), which arrives
  before the endpoint is handed to mpv. "Use 10 bit video" (`tenBitVideo`)
  asks for `"all"` instead, and toggling it restarts only an SDR stream
  (`SessionInfo.hdrSource`).
- **mpv's PQ output reaches the screen only through the HDR relay, and the
  output changes only between loads.** mpv's Android GL context creates its
  EGL surface with no colour space, so SurfaceFlinger shows PQ as sRGB, and
  Java cannot retag the `SurfaceView`'s buffer layer (a `setDataSpace` on
  `SurfaceView.getSurfaceControl()` lands on the container, and BLAST
  overwrites the dataspace per buffer anyway). For a `VideoOutput.Pq` load
  `MpvSurfaceView` gives mpv the Surface of an `HdrSurfaceRelay`: an
  `ImageReader` (RGBA_1010102, default dataspace BT2020_PQ) whose images go to
  a child `SurfaceControl` with `setBuffer` + `setDataSpace` (API 33), each
  closed only once its release fence signals. mpv renders it with
  `vo=gpu-next`, `egl-output-format=rgb10_a2`, `target-trc=pq`,
  `target-prim=bt.2020`, and `target-peak`, `sub-hdr-peak` and
  `image-subs-hdr-peak` all at the display's peak (`mpvOutputOptions`): the
  tablet boosts the interface with the picture, and subtitles at `gpu`'s fixed
  203 nits looked grey beside the controls. The SDR output restores the
  values mpv started with. A load whose output the attached Surface does not
  carry waits (`MpvPlayerEngine.loadOn`) until the view attaches the one that
  does, so `vo` and the EGL format only ever change with mpv stopped. A relay
  that cannot be made leaves the load on the SDR surface rather than
  stranding it, and the check compares what the load *asked* for
  (`requestedOutput`), so that never turns into a reload loop. The engine
  then reports HDR unavailable (`canPresentHdr`) until a new Surface, and
  `displayTarget` names `sdr` meanwhile, so the server maps Dolby Vision and
  HDR10+ for what is really shown. The relay is
  an owner: mpv is detached first (`vo=null`, which returns once the VO is
  gone), then its command queue drained (`afterPendingCommands`), and only
  then is the reader closed. A relay keeps its size while an epoch plays. A
  resize (PiP) does not give mpv a new VO in the middle of an epoch.
  Instead `fitTo` crops the layer to mpv's picture (`pictureBounds`, widened
  to the view's aspect, `relayPlacement`) and scales it to fit. In "fit"
  framing the PiP window has the picture's aspect, not the relay's. mpv's
  `osd-dimensions` change only once a VO draws, so bounds count only when
  measured at the relay's own size, and the layer is fitted again at each
  `PLAYBACK_RESTART` (`pictureListener`). While the crop leaves mpv's bars
  off screen, plain-text subtitles stay inside the picture
  (`keepSubtitlesInPicture`: `sub-use-margins=no`), as on the SDR surface,
  whose PiP window has no bars. The
  next load replaces a relay smaller than the view, as one first made in PiP
  is once the window grows, and keeps a larger one. A frame goes back to mpv
  only once its release fence has signalled, however long that takes. The
  wait runs on its own thread, so neither the binder callback nor the relay
  thread blocks on it.
- **Auto virtual model is recognized by its `auto` flag, not its name.**
  `Capabilities.fromJson` parses `auto` with `wireBoolean()` (`ModelInfo.auto`)
  with a nullable `scaleFactor`, and `Capabilities.phaseOneModel` prefers an
  `auto` entry first so fresh installs and disappeared saved models default to
  Auto while existing saved choices are preserved. The UI shows plain `Auto`
  (`supportingLabel() == null`) without revealing which server range or chain
  ran, `modelDescription()` shows `passthrough (above max resolution)` only when
  `model_skipped_by_bounds` is true, and `sustainWarning` suggests a lower
  quality or another model when the active session model has `auto == true`.
- **Resolution bounds (`max_height` / `max_width`) are enforced server-side.**
  The client always sends the user's chosen model (including server-side
  `.multi.json` presets advertised with `multi: true`) without pre-probing
  `/media`. When the server skips every stage because the source exceeds
  manifest bounds and runs passthrough instead, it sets
  `session_opened.model_skipped_by_bounds: true`: the player displays
  `passthrough (above max resolution)` in the now-playing description and
  `sustainWarning` treats the session like passthrough (suggesting only a
  lower quality). Switching models always restarts the stream because
  different models and presets can have different `max_height` bounds (e.g.
  uncapped `1x` restoration models vs capped `>1x` models).
- **An uplink sends `video.color` only with a transfer it knows**
  (`platformColor`). The server decides the depth from that colour and reads
  an HEVC uplink's own parameter sets only where it is absent, so an
  "unspecified" transfer would make an HDR10 file stream as 8-bit SDR.
  MediaExtractor reports the bitstream's colour where the bitstream sets one,
  as the desktop's libav probe does.

- **A loading overlay in the browser is only for a wait the user asked for.**
  Connects the app makes on its own — after leaving the player
  (`closingJob`), after a wake with a dead socket, on a cold start behind
  the cached listing (`files/library-cache.json`, `backgroundConnectJob`) —
  pass `visible = false` to `connectInternal` and keep the listing on screen
  (`keepLibrary`). Because the controls stay enabled meanwhile, anything
  that needs the server must get its controller from `connectionForAction()`
  (or run through `libraryAction`), never from the `controller` field
  directly: that is what waits out the connect in flight.
- **Reconnects are made on demand, never on a timer, and there is no setting
  for them — nor for connecting at launch, which always happens, quietly.** No retry loops, attempt counters or backoff,
  except the bounded, silent session resume above. The rule exists because
  timer-driven reconnects once produced a stream of error messages; nothing
  automatic may report an error. A connection is
  re-made when something makes it worth trying: the user needs the server
  (`connectionForAction`, which may retry a failed request once on a fresh
  connection), a live connection was seen to die, the app came to the
  foreground, or a network appeared (`reconnectQuietly` in the browser,
  `resumePendingPlayback` in the player). The automatic ones are `quiet` and
  never report; only a connect the user asked for may show an error, and the
  next successful connect removes it (`connectionError`). A connect that
  never got through must not trigger another — that is the chase the
  `established` flag in `collectController` prevents. `awaitNetwork` holds a
  connect until the radio is back after a wake instead of failing into it.
- **A stream is made for the full player, never for the PiP window.**
  `RelayUiState.display` is the size every open, reconnect and file change
  sends, and it keeps its last value in PiP (`sizeToAskFor`). `MainActivity`
  reports the kind of window (`playerWindow`) before the layout reports its
  size. Only a full screen player waits for landscape before it opens; beside
  another app the window never turns. A stream made for a clearly smaller
  window restarts once the player has kept a larger size for 1.5 s
  (`restartIfPlayerGrew`), but only in the foreground, as the new stream
  needs a Surface. A shrinking one never does, nor one that failed or ended.
- **Picture-in-Picture never stops the Activity**, so `ProcessLifecycleOwner`'s
  `onStart`/`onStop` do not see it. Anything that has to react to the player
  going away belongs on the metrics loop or the Surface callbacks, not on a
  lifecycle callback. MediaCodec cannot decode without its output Surface, so
  while the player is away video runs ahead of the audio clock — 24.9 s after
  twenty seconds in PiP — and mpv cannot close that by seeking. The drift
  watchdog in `handleWatchdogs` reloads the epoch at the audio position
  instead; it is bounded by a cooldown because the gap reopens for as long as
  the Surface is gone.
- **A paused video keeps its position while the Surface is away.** mpv
  restarts its decoder when the Surface goes and again when it comes back, and
  each time lands on a later keyframe of the relay stream, so its `time-pos`
  moves although nothing plays. `PausedPosition` in the engine holds the
  position (counted from what was heard, if the pause came after the Surface
  went) for everything that reads `mpvMetrics.positionSeconds` (seek bar,
  skips, saved progress, reconnects) until the user plays or seeks, and
  `restorePausedPosition` reloads there, still paused, once the Surface is
  back. Only `observedTimePos` in the engine is mpv's own reading.

## Known issues

- Downloads: Android 15 and later stop a `dataSync` service after six hours a
  day; what is left goes on when the app is opened. In deep Doze a download
  that waits for its server is looked at only in Android's maintenance
  windows. The progress steps back a little when the server is done, because
  only then the size of the start that comes again is known.
- HDR output (docs/HDR_OUTPUT.md) leaves these open:
  - The relay's layer carries no static HDR metadata: Java has no call for
    it. The spike's eye check found nothing missing without it;
    `ASurfaceTransaction_setHdrMetadata_*` (NDK) would add it.
  - The original file playing directly (`loadDirect`, local fallback) stays
    on the SDR output, tone-mapped, even when it is HDR. A download plays
    through the same call as HDR: the server said what colour it has.
  - A stream whose colour the server does not report plays on the SDR output
    even if mpv finds PQ in it (the desktop reloads on mpv's reading).
  - gpu-next logs `[aimagereader] Waiting for frame timed out` about once
    per load, with no drops; retest when mpv-android is upgraded.
  - DeX and external HDR or SDR monitors, HLG and HDR10+ sources are
    unmeasured. So is anything but the tablet's panel: the subtitle peak
    assumes a platform that boosts SDR with HDR, as Samsung's does.
  - Approaches ruled out by the spike: `vo=mediacodec_embed` drops mpv's
    subtitles, and a Vulkan build cannot keep 10 bits (mpv's MediaCodec
    interop is GL-only, and copy-back delivers 8-bit `nv12`).

- Seeking while paused reached `SEEKING -> PAUSED`, which `SessionStateMachine`
  rejected, failing the session (fixed 2026-07-26 by allowing it). Any new
  terminal state a controller path can produce needs a matching edge there.
- The drift watchdog can fire repeatedly during a long PiP session (once per
  cooldown) because the Surface is still gone. Switching the model to
  `passthrough` for PiP does not help: the repro was *on* passthrough and the
  gap opened all the same. `RelayUiState.playerWindow` says when the app is in
  PiP, but nothing here reacts to it yet.
- PGS/VobSub bitmap subtitle rendering is still unverified — the test library
  has only SSA samples.
- S Pen and Samsung DeX interactive smoke tests remain hands-on.
- A local source that fails mid-read ends playback early with no error.
  MediaExtractor reports a read error the same way as end of file
  (`sampleTrackIndex` -1), so `ExtractorPacketReader` returns null and the
  uplink sends EOS. (A negative `sampleTime` is not the end: an MP4 whose
  edit list trims its start has samples before zero, and reading those as
  the end ended such files before their first frame until 2026-11-03.) A
  provider that drops out (network storage, a cloud document)
  looks like a short file. Telling the two apart would need a heuristic, such
  as an end far short of the declared duration, which risks false errors on
  files with wrong duration headers, so it is deliberately unhandled
  (decided 2026-10-09).
- MediaExtractor hides most container HDR metadata (Tab S9 Ultra, Android
  16). From Matroska it keeps MaxCLL and MaxFALL but zeroes the mastering
  display, which `MatroskaHdrStatic` reads from the Colour element instead.
  From MP4 it reports nothing of `mdcv` or `clli`, which `Mp4HdrStatic`
  reads from the sample entry of the track MediaExtractor reads (matched by
  its track-id, the `tkhd` track_ID). The VP9 binding's older `SmDm` and
  `CoLL` boxes stay unread. Whatever MediaExtractor does report wins, per
  half, and the server prefers a frame's SEI to anything the uplink sends,
  so an HEVC source whose SEI carries the metadata is unaffected.
  A Dolby Vision MP4 is two video tracks of the same samples
  (`video/dolby-vision` with the record in `csd-2`, then its base layer). A
  Matroska one is plain `video/hevc`, its record left to
  `MatroskaDolbyVision`.
- Pixel aspect for local uplinks comes from the container: MediaExtractor for
  MP4, `MatroskaVideoAspect` for Matroska display sizes. An aspect carried
  only in the video bitstream (Matroska `DisplayUnit` 4) is left to the
  server, which reads it from the uplink's codec parameter sets when
  `open_session.video.sample_aspect_ratio` is absent.
