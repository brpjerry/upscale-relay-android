# Android client — development notes

Working notes for developing and verifying the client. The README covers
architecture, building, and libraries; the phase plan and acceptance gates
live in [`docs/ANDROID_CLIENT.md`](docs/ANDROID_CLIENT.md) and the
physical-device validation record in
[`docs/ANDROID_DEVICE_NOTES.md`](docs/ANDROID_DEVICE_NOTES.md).

## Feature status (2026-08-19)

All phases through 5.5 are implemented and device-verified on the Galaxy Tab
S9 Ultra, with the compact layouts additionally verified on a Galaxy S24
Ultra:

- Server-library and local (SAF/MediaExtractor uplink) relay playback with
  hardware HEVC decode, original audio/subtitles, epoch seeks, and direct
  local fallback at the current position.
- Negotiated server-library muxed audio/subtitles and verified cached subtitle
  fonts. Confirmed muxed sessions make no `/media` attach; old/unsupported
  confirmations retain that compatibility path unchanged.
- mDNS discovery of servers, automatic reconnect/resume with a failure
  taxonomy, mid-play model/quality/framing changes, and sustain warnings.
- MediaSession with lock-screen/notification controls, audio focus, a pause
  whenever the app is left or the screen goes off, Picture-in-Picture, typed
  mpv preferences (display-resample, interpolation, scaler), keyboard
  shortcuts, and watch-position resume for both sources.
- Remaining: S Pen/DeX hands-on smoke, a PGS/VobSub bitmap-subtitle sample,
  and Phase 6 (SMB, endurance, release hardening).

Pairing with a server that lets in paired devices only was added in December
2026. It was checked in an Android 16 tablet emulator, not yet on a tablet.

Upscaled downloads were added in December 2026. The engine was checked against
a real server on a PC; the app's side (service, picked folders, playback) has
not been on a device yet.

## Verification workflow (server source)

1. Connect to the server control host and browse its advertised library.
2. Choose a bandwidth-labeled HEVC option or True Lossless HEVC, fit or
   cover, optionally a server-side downscale filter and GPU deband, and
   select a file. The player enters sensor landscape before the session is
   opened; connection and library screens follow the device.
3. Confirm the diagnostics overlay reports `hwdec=mediacodec` (or the
   device's MediaCodec path), `codec=hevc`, the negotiated coded size, a
   stable buffer, and zero unexplained drops.
4. Exercise pause, relative and seek-bar seeks, audio/subtitle cycling, and
   delay controls. Seek reloads intentionally use a fresh localhost Matroska
   input without an mpv `start=` option.
5. Confirm `relay auxiliary confirmed=muxed/embedded` or `muxed/cached` in the
   redacted log. For cached mode, repeated seeks must report no new misses;
   a later open should report cache hits.

## Verification workflow (local source)

1. Connect to the relay server, open **Local**, and choose a video or a
   folder through Android's document picker. The app browses selected trees
   in-place; read access persists for file and folder recents.
2. Confirm relay playback uses the selected HEVC quality and reports the
   local source in telemetry.
3. Exercise rapid seeks and verify audio/subtitles remain aligned. Each
   epoch gets a fresh MediaExtractor descriptor while retaining one uplink
   socket.
4. Interrupt the relay session and choose **Play original**. Direct local
   playback resumes near the current position without another picker.

## Verification workflow (downloads)

1. Long-press a video of the server and choose **Download upscaled**. The
   Downloads tab and the notification show the same progress, and bytes come
   while the server still renders.
2. Turn Wi-Fi off and on, swipe the app away and reopen it, and restart the
   server: the file goes on where it stopped (a server that forgot the job
   starts it over).
3. Leave it with the screen off for longer than ten minutes.
4. Play the finished file in airplane mode: tracks, chapters, seeks, resume
   position, and HDR for an HDR source.
5. Repeat with a folder picked in Settings, on the device and on an SD card.

The engine alone runs against a real server from a JVM test: start
`relay-server --library DIR --downloads-dir DIR --port N --ep cpu` on
loopback, choose the `passthrough` model, and drive a `DownloadManager` with a
`FileDownloadStorage` as `DownloadManagerTest` does.

## Device regression tests

The instrumentation tests drive the co-installed debug app (build with
`-PcoinstallDebug=true`); its data is disposable and the release app is never
touched. Install both APKs and run them with `am instrument` rather than
`connectedDebugAndroidTest`, which uninstalls the app afterwards:

```text
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell "am instrument -w -e class org.upscalerelay.android.AuditPlaybackDeviceTest -e auditHost '<address>' -e auditLocalFile audit-clip-150s.mp4 -e auditMediaPath '<library file>' org.upscalerelay.android.debug.test/androidx.test.runner.AndroidJUnitRunner"
```

A test that needs a real relay takes it as `-e auditHost <address>`, and
`-e auditPort` when it is not 8590. There is no default: without an address
the test is skipped. `-e auditTier <level>` requests a quality level
(when absent `hevc-qp18`, or `hevc-qp4` for HDR; the model test in
`SettingsRestartDeviceTest` keeps the app's own). An older server may lack
that level and the app can silently select another. When verifying a new
level, check `tier=` in the session-open log. The server also lists levels
it cannot make. A test that changes the quality needs a second one,
`-e otherTier <level>`, and is skipped without both.

A server without a GPU is enough for most of them, on `passthrough`. From a
checkout of the server repo:

```text
relay-server --models-dir <an empty folder> --library <a folder with videos> \
  --ep cpu --no-display-mapping --lossless-hevc-profile x265-ultrafast
```

`lossless-hevc` is the one level it can make: pass `-e auditTier lossless-hevc`
and no `otherTier`. This server does not map HDR, so leave out
`-e mappedHdrPath` and the `dv81` files. The dropout test waits for 90 seconds
of video in the 768 MiB cache, so the lossless stream has to stay below
70 Mbps: take a small display and a clip without much grain.

An emulator on the same computer needs three settings first. The server scales
each video to the display, so a small one keeps it fast and the stream small.
Android's one-time message about full screen takes the keys that the tests
press, until it is confirmed. And with mobile data on, nothing is lost when a
test turns off Wi-Fi:

```text
adb shell "wm size 1280x800; wm density 160"
adb shell svc data disable
adb shell settings put secure immersive_mode_confirmations confirmed
adb reboot
```

- `AuditFixesDeviceTest` and `AuditUiDeviceTest` (Compose) hold the
  regressions for the October 2026 audit fixes. Most run against
  `FakeRelay`, an in-process endpoint on 127.0.0.1: it answers hello,
  rejects open_session, acknowledges teardown, and serves a sortable,
  pageable, optionally delayed `/library`. They need no relay server.
- `AuditUiDeviceTest` also holds the player-control regressions: a scrub
  that outlasts the controls' timeout, the lock taking one press wherever on
  it the press lands, a missed press leaving the controls up, a press the
  tablet cancels as a palm still landing, and a sheet leaving the system
  bars hidden. They play the 150 s clip (below) through the original-file
  fallback and need no relay.
- `openWhileTheLaunchConnectWaitsForTheNetworkKeepsThePlayer` uses the real
  relay. It switches the tablet's Wi-Fi off for a few seconds so the launch
  connect waits for the network, and always switches it back on.
- `ConnectionLossDeviceTest` also uses the real relay and `-e auditMediaPath`.
  It switches Wi-Fi off, so run it detached (`nohup am instrument ... >
  /data/local/tmp/out.txt &`) when adb is wireless, and expect the tablet
  to come back under a new address if its Wi-Fi uses a randomized MAC.
  The test restores Wi-Fi once the app notices the loss and expects playback
  near the previous position, on the resumed session or on a new one opened
  once the server has confirmed the old one released.
- `SessionResumeDeviceTest` checks the cache-sized buffer target end to end
  and plays through a 45 s control-connection dropout on the same session.
  The control port goes through the server repo's stall proxy (`stall_proxy.py
  --bind 0.0.0.0 18590:8590`; media stays direct on 8591), and the host stops
  it once the test logs `READY_FOR_DROPOUT` (tag `SessionResumeTest`):
  `systemctl --user kill -s USR1 relay-stall-proxy`, then `-s USR2` 45 s
  later. Pass `-e auditHost <server> -e stallProxyPort 18590`; without the
  proxy's port the test is skipped. On a locked tablet every test that leaves
  the player ends with `ActivityScenario.close()` failing ("Current state was
  null"): the portrait Activity it returns to is not shown over the keyguard.
  Unlock the tablet first.
- The local-file tests need a 150 s clip in the debug app's files directory;
  without it they are skipped:

  ```text
  python tools/make_test_clip.py audit-clip-150s.mp4 150
  adb push audit-clip-150s.mp4 /data/local/tmp/
  adb shell run-as org.upscalerelay.android.debug cp /data/local/tmp/audit-clip-150s.mp4 files/
  ```

- The pixel-aspect test needs three 720x576, 16:15 clips: MP4, Matroska with
  display sizes, and Matroska that leaves the aspect to the bitstream.
  `tools/make_anamorphic_clips.py <dir>` writes all three; push them the
  same way.
- `ServerE2EDeviceTest` needs a real relay with the October 2026 server
  fixes: `-e e2eHost <host> -e e2ePort <port>`. It checks server_id-scoped
  history and that the anamorphic clips come back 4:3. Add
  `-e e2eBitstreamAspect true` for the bitstream-only Matroska clip. Add
  `-e e2eColour true`, with `tools/make_colour_clip.py`'s untagged 720x576
  clip pushed, to compare relayed against direct colours.
- `PlayerSeekDeviceTest` needs the real relay and `-e auditMediaPath` with a
  file of 20 minutes or more. It presses the skip buttons back to back and
  checks where playback lands.
- `CachedForwardSeekDeviceTest` needs the real relay and `-e auditMediaPath`
  with a file of 10 minutes or more. It waits for 35 s of forward cache, which
  the app's cache size has to hold (256 MiB does up to 60 Mbps), then
  verifies a playing forward seek inside cache (same epoch, remaining cache
  kept, audio in sync), a paused forward seek inside cache (same epoch, stays
  paused), a backward seek (new epoch, stays paused), and a far forward seek
  past the cached tail (new epoch).
- `AutoModelDeviceTest` needs the real relay (`v1.2.0+` with a valid
  `auto.json` whose height-limited ranges cover the SD and 1080p files and
  whose final `above` range covers the 2160p file), `-e sdMediaPath`,
  `-e hdMediaPath`, and `-e uhdMediaPath` pointing to SD, 1080p, and 2160p
  library files. It checks that `Auto` is
  advertised first (`auto == true`, `scaleFactor == null`, plain label), that a
  cleared preference defaults to and saves `Auto` while an existing saved model
  survives reconnect, that SD/HD/4K files play as plain `Auto · …` with
  `modelSkippedByBounds == false` and `/status` `pipeline.auto` present, and
  that seeking and switching mid-play between `Auto` and `passthrough` behave
  cleanly.
- `MultiModelAndBoundsDeviceTest` needs the real relay (`v1.0.0+`),
  `-e sdMediaPath` with an SD/HD library file and `-e uhdMediaPath` with a
  2160p library file, plus optional `-e preset` (defaults to the first
  advertised `multi == true` preset) and `-e model` (defaults to
  `2x_AnimeJaNai_HD_V3_Compact`). It checks that the `.multi.json` preset
  plays the SD/HD file (`modelSkippedByBounds == false`), that the 2160p file
  reports `model_skipped_by_bounds == true` with `"passthrough (above max
  resolution)"` preserved across a seek and a quality restart while keeping
  the chosen model saved, and that mid-play switches to `passthrough` and a
  single `>1x` model restart cleanly.
- `SettingsRestartDeviceTest` needs the real relay and `-e auditMediaPath`
  with a library file of 7 minutes or more that has a next file in its
  folder, plus `-e model` when the server lacks
  `2x_AnimeJaNai_HD_V3_Compact`; the model test is skipped where the server
  does not list the model. It changes the quality, then the model,
  while a file opens from a saved resume point, and the quality while a
  reconnect opens (it switches Wi-Fi off and on, so adb must be on USB) and
  during an advance to the next file, by auto-play and by the next button.
  Each change comes once the controller reports OPENING, after the open has
  sent the old value. It checks for one restart with the new setting at the
  position the open published, that no write-back puts the old model or
  tier back, and that the file being left's session is never shown as the
  next file's. It marks the file it plays to the end as watched. This test,
  `PlayerSeekDeviceTest`, `CachedForwardSeekDeviceTest`,
  `MultiModelAndBoundsDeviceTest`, and `AutoModelDeviceTest` wake the tablet
  and show over its keyguard (`launchOverKeyguard`).
- `HdrUplinkDeviceTest` needs HDR fixtures in the debug app's files
  directory, `-e hdrFixtures a.mkv,b.mp4,...`. It checks what each local
  source sends in `open_session.video` (colour, depth, HDR10 metadata, Dolby
  Vision) and, against the real relay, what comes back. For the HDR10
  container fixtures it also reads the server's `GET /status`
  `sessions[].pipeline.hdr_metadata.static`, the static metadata written
  into the downlink: the server prefers the frames' SEI, per half, to what
  the uplink sends.
  `tenBitVideoWidensAnSdrSourceAndTurningItOffRestarts` plays the first
  fixture, which should be a 10-bit SDR one, under "Use 10 bit video".
  `anMp4StartingBeforeZeroPlaysInSync` needs `-e editListFixture` with an MP4
  whose samples start before zero (`dv81.mp4`). The fixtures it knows are cut
  from the server's files with ffmpeg
  (`-c copy` for `dv81.mkv`/`.mp4`, `sdr10-hevc.mkv`, `sdr10-h264.mkv` and
  `hdr10-card.mkv`). `hlg.mkv` and `hdr10-container.mkv` are re-encoded with
  `libx265` and `setparams` (the frames' tags win over `-color_trc`), and
  `hdr10-container.mp4` is that file remuxed. Their HEVC SEI (1000 nits,
  MaxCLL 1000) differs from their container (10000 nits, MaxCLL 10000).
  `hdr10-boxes-only.mp4` is that MP4 with every SEI removed, from the
  samples and from `hvcC`, so only its `mdcv` and `clli` boxes carry the
  metadata (`tools/make_boxes_only_hdr10.py`).
  docs/ANDROID_DEVICE_NOTES.md records what the tablet's MediaExtractor
  reports for each.
- `HdrOutputDeviceTest` needs a device with an HDR display (API 33+, the
  battery saver off) and the real relay: `-e hdrPath` (an HDR10 server
  file; the HDR test card does) and `-e sdrPath`, plus `-e mappedHdrPath`
  (a Dolby Vision 8.1 file) for the remapping test. It plays on
  `passthrough`, checks mpv's output options, the relay's layer in
  `dumpsys SurfaceFlinger` and `mIsHdrLayerPresent` in `dumpsys display`,
  and counts drops, so leave out `-e sdrPath` on an emulator, which draws in
  software. The fallback tests switch the battery saver on with
  `cmd battery unplug` and `cmd power set-mode 1`, and always switch it back
  off and reset the battery. What SurfaceFlinger and DisplayManager showed
  goes to `files/hdr-output-*.txt`. Whether subtitles match the interface's
  white is checked by eye only (docs/HDR_OUTPUT.md).
- `Phase4PtsDeviceTest` is a manual diagnostic. It needs `-e phase4Uri` and is
  skipped without it.

## Telemetry and logging

- A machine-readable snapshot is written every second to the app-private
  `files/phase4-latest.json` (playback/session state, decoder, drops, A/V
  error, buffers, transport rates, selected settings, resume counters). The
  `downlink_*` fields say what the server sent: bit depth, colour, the Dolby
  Vision flag and any display mapping (PROTOCOL.md §3.5, §3.6); `video_*`
  say what mpv decodes it as (pixel format, gamma, primaries, `sig-peak`).
  Retrieve it from a debug build with:

  ```text
  adb exec-out run-as org.upscalerelay.android cat files/phase4-latest.json
  ```

  Note: the writer pauses while the automatic-reconnect loop owns playback,
  so check `generated_at` before trusting a sample.
- The opt-in user-facing log (Settings → Player → "Save diagnostic log to
  Documents") writes `Documents/UpscaleRelay/upscale-relay-<start>.log`:
  connection/session/seek/reconnect events, mpv warnings and errors
  (URL-redacted), a telemetry line every ten seconds, and uncaught-crash
  stack traces. One file per session; the newest ten are kept.

## Buffering and failure behavior

- Media framing is read on a dedicated blocking thread with a 4 MiB socket
  receive buffer; no packet crosses the Compose/coroutine UI path.
- The pre-mpv queue is capped at 256 MiB by bytes, not packet count. mpv's
  forward demuxer cache is the "Cache size" setting (768 MB default, 256 MB
  to 5 GB), and the server keeps it filled: `buffer_report.buffer_target_ms`
  is how long the whole cache lasts at the bitrate mpv holds (PROTOCOL §5),
  so a 4 Mbps passthrough stream asks for minutes. `files/phase4-latest.json`
  has `cache_mib`, `buffer_target_ms` (asked) and `server_buffer_target_ms`
  (confirmed at the open; null from a server that keeps 10 s).
- The localhost socket send buffer is kept small so its hidden kernel queue
  cannot grow far beyond the measured application queues.
- `buffer_report` is sent every 500 ms even when no packets arrive. It
  includes mpv cache duration plus the bounded queue converted using the
  observed video bitrate.
- Bad handshakes, future epochs, oversized payloads, truncated framing,
  initial-media timeout, loopback accept timeout, and lost control/media
  sockets are classified (network-lost, connect-timeout, server-closed,
  media-stalled, server-rejected, unsupported); transient kinds are
  reconnected on demand (see `CLAUDE.md`), terminal ones surface the
  failure card.
- Android may prefer IPv6 for its generic loopback address, so the per-load
  listener binds explicitly to `127.0.0.1`, matching the URL supplied to
  mpv.
- The complete `GET /library` response lifetime and existing-controller
  socket teardown run on `Dispatchers.IO`; neither may consume or close a
  network stream on Android's main thread.
- One server downlink connection survives all seeks. Before each seek the
  receiver atomically switches to a new epoch/byte queue, closes the old
  queue, and drops stale packets. mpv gets a new IPv4 loopback listener per
  epoch.
- mpv stops before the old listener is closed, waits 150 ms, then loads the
  new stream with `rebase-start-time=no`, leaving audio as the synchronization
  clock. Every relay epoch loads with `pause=yes`. A confirmed muxed epoch
  re-enumerates/remaps explicit track choices on the first
  `PLAYBACK_RESTART` and releases the hold immediately; it never issues
  `audio-add`. A confirmed external source without auxiliary tracks also needs
  no attachment. Confirmed subtitle-only sources use one delayed `sub-add`
  without an audio wait. Other local or compatibility-external epochs issue
  one post-restart `audio-add`, wait for valid `audio-pts`, then restore the
  caller's pause intent. See CLAUDE.md.
- Stop awaits the player's ordered native command queue before retiring media
  owners. Server teardown waits for `closed`. When the control connection is
  already dead the acknowledgement cannot come; the session is remembered and
  the next connection polls `GET /status` (up to 60 s) until the server no
  longer lists it, and only then opens a replacement, which is how playback
  resumes after the tablet slept. A session still listed at the deadline, a
  server reporting `restart_required`, or one whose `/status` cannot be read
  blocks the replacement and surfaces an explicit cleanup failure.
- A session opened on a server that advertises `session_resume` survives a
  lost control connection (PROTOCOL §1.2): media and playback go on from the
  buffer while the app reconnects with `resume_session`, quietly, until the
  server's hold has certainly ended (about 150 s). Logcat shows
  `control connection lost; resuming session <id>` and `control connection
  resume ended (failure=null)`; `control_resuming` is in the telemetry. Only
  a path that goes quiet keeps the media connections: switching Wi-Fi off
  makes Android abort the sockets on it, and playback then reopens as
  before, with the held session taken over and released first.
- Initial playback and seeks use a 60-second inactivity deadline. Strictly
  advancing subtitle-index coverage for the current epoch extends it; stale
  or repeated progress ticks do not. `seek_ready` is only a flush acknowledgement.
- Confirmed cached attachments are downloaded before the first `loadfile` to
  `cache/relay-attachments/objects/<sha256>`, verified by exact size and
  SHA-256, and exposed through a temporary session font-name view. Objects
  are bounded to 512 MiB and reused across sessions; teardown removes only
  the session view. Inspect a debug build with:

  ```text
  adb shell run-as org.upscalerelay.android ls -la cache/relay-attachments/objects
  adb shell run-as org.upscalerelay.android ls -la cache/relay-attachments/sessions
  ```
- Relay loads disable mpv's network read timeout for the private loopback
  stream because an intentional user pause can leave it silent indefinitely.
  Control/downlink liveness and the playback watchdog still detect real relay
  failures; direct-local HTTP playback retains the ordinary timeout.
- Cover is center-cropped on the server before the final resize and encode,
  so the client never decodes off-screen columns. Android keeps mpv's normal
  frame-dropping policy so missed presentation deadlines stay observable.
- The landscape control overlay applies navigation-bar insets (on the Tab S9
  Ultra its lowest control ends above Samsung's taskbar region), and both
  player sheets are scrollable and inset-aware for multi-track files.
- The Activity-scoped ViewModel retains the player and network session, so
  ordinary configuration recreation replaces only the `SurfaceView`; a stale
  callback from an older view cannot detach the newer Surface. Back from
  playback tears down sockets and the server session before reconnecting.
- Nothing plays out of sight: leaving the app or turning the screen off
  pauses. The foreground service keeps a partial WakeLock and WifiLock for ten
  more minutes, so that coming back is quick — without them, standby Wi-Fi
  power-save kills the relay sockets within seconds of screen-off. After that
  the tablet may sleep. Coming back reconnects if the connection was lost.
