# Upscale Relay — Android client

A native Kotlin / Jetpack Compose client for the upscale relay server. It
plays videos from the server's library or from local storage: encoded video
is sent to the GPU server, upscaled through an ONNX model, returned as a
lossless or bandwidth-capped HEVC stream, and rendered with hardware decode
in perfect sync with the file's original audio and subtitles. A video of the
server can also be downloaded upscaled, to be played later without the server.
See [`docs/ANDROID_CLIENT.md`](docs/ANDROID_CLIENT.md) for the full plan
and current status.

## Architecture

```text
server video ─► upscale/encode ─────────┐
original server audio/subtitles ─copy───┼─► per-epoch Matroska downlink ─┐
verified cached subtitle fonts ─────────┘                                │
                                                                          ├─► libmpv ─► MediaCodec/Surface
local video ─► MediaExtractor ─► framed uplink ─► video downlink ─────────┤
local audio/subtitles ─► private Range HTTP bridge ─► external attach ────┘
```

Capable server-library sessions stream-copy original audio/subtitles into the
relay epoch and fetch immutable subtitle fonts once through a verified,
content-addressed cache. `/media` is retained only when an older/unsupported
server confirms the compatibility `external` mode and auxiliary tracks are not
confirmed absent. Confirmed subtitle-only sources use one delayed subtitle
attach. Local/SAF sessions retain their on-device Range bridge. All branches use absolute PTS, and seeks
open a fresh *epoch* on the same media sockets.

Modules:

- `app` — Compose UI (adaptive tablet/phone shells, player, settings),
  playback ViewModel, MediaSession + foreground playback service, download
  service and storage, Picture-in-Picture, mDNS discovery, diagnostics.
- `relay-protocol` — pure-Kotlin protocol v1 framing and JSON models.
- `relay-client` — control WebSocket, session state machine, downlink
  receiver, uplink sender, bounded media queue, localhost media server,
  verified attachment cache, failure taxonomy and the download engine.
- `player-mpv` — lifecycle-checked libmpv wrapper and `SurfaceView` host,
  with the HDR relay that shows mpv's PQ output as HDR (docs/HDR_OUTPUT.md).
- `relay-demux` — SAF browsing, MediaExtractor access-unit source, and the
  local HTTP bridge for repeated document access.

Android plays the hardware-decoded HEVC tiers only (true lossless plus the
lossy bandwidth ladder). FFV1 is intentionally desktop-only: it has no
hardware decoder and would burn battery in software.

## Downloads

Long-press a video of the server and choose **Download upscaled**. The server
renders it with the settings playing it would use now (model, HEVC tier,
framing, resize algorithm, bit depth), made for this device's full screen, in
HDR if that shows it. The file is an MKV with the original's audio, subtitles,
fonts and chapters; if a track had to be left out, the finished download says
so. It comes while the server still makes it, and
goes on where it stopped after lost Wi-Fi, a restart of the app or a server
that was away.

The **Downloads** tab shows what is under way and plays what is there, with or
without a server. A download shares its watch history with the server's video.
Files go to the app's own folder, which Android deletes with the app, or to a
folder picked under Settings → Downloads. They are large: a 24-minute episode
in 4K takes about 3 GB at `hevc-qp10` and 36 GB at true lossless. A memory card
or drive formatted as FAT32 takes no file over 4 GB.

It needs a server that advertises downloads; with an older one the menu has no
such entry. How the two work together is in the server repository's
[protocol](https://github.com/brpjerry/upscale-relay/blob/main/docs/PROTOCOL.md)
and
[design](https://github.com/brpjerry/upscale-relay/blob/main/docs/superpowers/specs/2026-12-25-upscaled-downloads-design.md).

## Building

Prerequisites: JDK 17, Android SDK 37.1, and a physical arm64 device. For
command-line builds, expose the JDK through `JAVA_HOME` (or put `java` on
`PATH`) and expose the Android SDK through `ANDROID_HOME`,
`ANDROID_SDK_ROOT`, or an `sdk.dir` entry in `local.properties`.
The Gradle wrapper JAR and mpv native binaries are not committed; both
bootstrap paths are version- and SHA-256-pinned. Run these commands from the
Android repository root:

```powershell
.\bootstrap-wrapper.ps1
.\native\fetch_mpv_native.ps1
.\gradlew.bat :relay-protocol:test :relay-client:test :app:lintDebug :app:assembleDebug
.\gradlew.bat :app:connectedDebugAndroidTest  # physical device attached
```

```bash
./bootstrap-wrapper.sh
./native/fetch_mpv_native.sh
./gradlew :relay-protocol:test :relay-client:test :app:assembleDebug
```

For an auditable native build instead of extracting the pinned upstream APK,
run `native/build_mpv_from_source.sh` on Linux/macOS (upstream does not
support building on Windows or WSL). Install and launch with:

```text
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n org.upscalerelay.android/.MainActivity
```

## Server requirements

- A running [upscale-relay](https://github.com/brpjerry/upscale-relay) server with at least one model
  (`relay-server --models-dir models --ep tensorrt`); `--library` is only
  needed for the server-library source. The server advertises itself over
  mDNS (`_upscalerelay._tcp`) for the app's discovery list.
- A trusted LAN. Protocol v1 is cleartext; do not expose ports 8590/8591 to
  untrusted networks. A server started with `--require-pairing` lets in paired
  devices only: the app then asks for the code that `relay-server --pair`
  shows, once per server.

## Libraries

Kotlin coroutines, Jetpack Compose (Material 3 + extended icons), AndroidX
lifecycle/DataStore, kotlinx.serialization, and OkHttp. The JNI callback
surface is adapted from mpv-android commit `3018d47`; the prebuilt path
extracts the arm64 libraries (libmpv + FFmpeg) from its 2026-04-25 release
APK, SHA-256
`4400bcba6be9cec1128e24d1eba153d8727384926b0639fa7fe44d4e36b04f81`. See
[`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) before distributing an
APK.

## Diagnostics

Settings → Player → "Save diagnostic log to Documents" writes a timestamped
session log to `Documents/UpscaleRelay/` (session events, mpv output,
periodic playback telemetry, crash stacks; the newest ten files are kept).
A machine-readable telemetry snapshot is also written each second to the
app-private `files/phase4-latest.json`.

## More documentation

- [`docs/ANDROID_AUDIT_2026-09-22.md`](docs/ANDROID_AUDIT_2026-09-22.md) — audit
  findings, server-contract alignment, validation and remaining device gates.
- [`docs/RELAY_AUDIT_HANDOFF.md`](docs/RELAY_AUDIT_HANDOFF.md) — September 2026
  relay protocol changes, existing Android protections, and follow-ups for the
  next Android audit.
- [`DEVELOPMENT.md`](DEVELOPMENT.md) — feature status, verification
  workflows, buffering/failure internals, and telemetry details.
- [`docs/ANDROID_CLIENT.md`](docs/ANDROID_CLIENT.md) — phase plan,
  implementation status, acceptance gates.
- [`docs/ANDROID_DEVICE_NOTES.md`](docs/ANDROID_DEVICE_NOTES.md) —
  physical-device validation record.
