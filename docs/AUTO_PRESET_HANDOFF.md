# Auto model handoff for the Android client

Recorded 2026-12-12. This is a documentation handoff, not an implementation or
Android-device validation record. **Android needs no change**: the server's new
"Auto" entry already shows up as plain "Auto" and becomes the default for users
who have not picked a model. The rest of this note explains why, and lists what
a later Android change could use.

Android v1.2.0 has since implemented the `auto` flag and the sustain-warning
wording; device validation results are in
[ANDROID_DEVICE_NOTES.md](ANDROID_DEVICE_NOTES.md). Statements below describe
the `7d3cf0a` baseline.

- Relay server: `8f582cb` on `main`,
  [relay PR #91](https://github.com/brpjerry/upscale-relay/pull/91) ("Advertise
  and run the Auto virtual model in the relay server").
- Android code checked: `7d3cf0a` on `main` (v0.26.0).
- Authoritative sources: the [capabilities entry][caps] and the
  [`/status` fields][status] in the protocol contract, and the
  [Auto preset design][design], amended by the [preset manager design][manager].
  Server code: `discover_auto` in [`relay_server/server.py`][server]; tests in
  [`tests/test_server_auto.py`][tests].

## Version sync with the server

The server shipping Auto is released as **Upscale Relay v1.2.0**. The owner
decided on 2026-12-12 that Android versions follow the server's from now on.
The next Android release is therefore **v1.2.0** (`versionName = "1.2.0"` in
`app/build.gradle.kts`, with `versionCode` bumped as usual, and
`release-notes/v1.2.0.md`), not v0.27.0, and later releases keep the same
`major.minor` as the server release they pair with. A patch number may still
differ when only one side ships a fix. That release's notes should say it pairs
with Upscale Relay Server v1.2.0+. It needs no code change for Auto (see below).

## What Auto is

Auto is a virtual model that the server owner configures on the server; clients
only select it. The owner keeps a table of source-height **ranges** in
`<models-dir>/auto.json`, written by the server tray's "Presets & Auto" window
or `upscale-cli auto`. Each range names one existing model, one `.multi.json`
preset, or `passthrough`. The last range ("above") covers everything taller.

For a session opened with `model:"Auto"` the server:

1. Picks the range from the source's height. Wide or anamorphic sources count
   by their displayed 16:9 height, so 1920x800 counts as 1080.
2. Removes the 2x-and-larger stages of that model or preset that the session's
   `display` and `fit_mode` do not need. 1x stages always run, and the preset's and
   each stage's `max_height`/`max_width` limits still apply.
3. Runs passthrough without an inference worker if no stage is left.

The model is chosen once, at `open_session`. Seeks do not choose again, and
`display` stays the same for the whole session. Android already sends
`display` (the player surface size from `RelayViewModel.updateDisplaySize`) and
`fit_mode` in every `open_session`, so Auto trims to the tablet's real screen
with no client change.

Example from the design (ranges: `SD_ABC` = A+B+C, each 2x, up to 479 lines;
`HD_DE` = D+E, each 2x, up to 720; `FH` = F 2x + H 1x, up to 1440; passthrough
above):

| Client screen | Source | Auto runs |
| --- | --- | --- |
| 1280x720 | 640x360 | A |
| 1920x1080 | 640x360 | A+B |
| 3840x2160 | 640x360 | A+B+C |
| 1280x720 | 1280x720 | passthrough |
| 1280x720 | 1920x1080 | H |
| 2560x1440 | 1920x1080 | F+H |
| 2560x1440 | 2560x1440 | H |

Auto exists only while the server holds a valid table. Without `auto.json`,
with an invalid one, or when a range names a model that was moved or deleted,
the server lists no Auto entry and logs why. A `model:"Auto"` open then fails
with `unknown_model`. While Auto is listed, `Auto` is a reserved name like
`passthrough`, so the server skips any `Auto.onnx` or `Auto.multi.json`.

## The capabilities entry

When the table is valid, `capabilities.models` **begins** with:

```json
{"name": "Auto", "auto": true}
```

This is the only entry with no `scale_factor`, and it has no `multi`. Every
other entry keeps its existing shape: single models carry `scale_factor`, presets
carry `scale_factor` and `multi: true`, and `passthrough` stays last with
`scale_factor: 1`. The `auto` flag is informational and additive. Protocol
stays **v1**.

## Why Android needs no change

Checked against `7d3cf0a`; all of these still hold:

- **Parsing:** `Capabilities.fromJson` in
  `relay-protocol/.../protocol/Messages.kt` reads `scale_factor` as nullable
  (`ModelInfo.scaleFactor: Int?`, from `intOrNull`) and `multi` with
  `wireBoolean()`, which defaults to false. A missing `scale_factor` therefore
  gives `null`, not an error. The `auto` key is not read, so it is ignored.
- **Label:** `ModelInfo.supportingLabel()` in
  `app/.../android/ModelDisplay.kt` adds "Preset" only for `multi` and "×N"
  only for a non-null `scaleFactor`. For Auto it returns `null`. The Settings
  model page (`ModelSettingsPage`) and the player's Model sheet (`ModelSheet`) both show the
  server's list in order, with `model.name` as the label, so Auto appears
  **first** as plain "Auto" with no supporting text.
- **Default:** `Capabilities.phaseOneModel` picks the first entry that is
  neither `passthrough` nor `multi`. Auto is first and has neither, so it wins.
  `RelayViewModel` uses `phaseOneModel` (directly and through
  `ModelChoice.chosenModel`) only when the saved model is empty or no longer
  listed. In practice:
  - New installs, and users whose saved model has disappeared, default to Auto,
    and that choice is saved (`preferences.setModel`).
  - Users whose saved model is still listed **keep it**. Nothing moves an
    existing user to Auto; they pick it once in Settings.
  - If the owner breaks or removes `auto.json`, a user on Auto falls back to
    `phaseOneModel`, and that fallback is saved. When Auto comes back, the user
    stays on the fallback until they pick Auto again. This is the same rule as
    for any model that disappears.
- **Session result:** `session_opened` is unchanged.
  `model_skipped_by_bounds` is false for an Auto session whose range is
  `passthrough` or whose display trim removed every stage. It is true only when
  the chosen preset's own `max_height`/`max_width` removed every stage. So
  `PlaybackEndpoint.modelDescription()` shows "Auto" except in that last case,
  where it shows "passthrough (above max resolution)", as it does today.
- **`/status`:** `ServerStatus.fromJson` reads only `sessions[].id`,
  `restart_required` and `native_teardown_error.session_id`. The new block
  below is ignored.

## Notes for possible future Android work

None of this is required. The owner chose "just say Auto": clients do not
configure Auto and do not show which chain it picked.

- **The `auto` flag.** To treat Auto specially (an icon, a short description,
  keeping it out of a "smaller model" suggestion), add `auto: Boolean = false`
  to `ModelInfo` and parse it with `wireBoolean()`, like `multi`. Use the flag,
  not the name `"Auto"`, to recognize the entry.
- **`scale_factor` may be absent.** Anything that later relies on a model's
  scale (sorting, picking a model by scale, showing "×N") must handle `null`.
  Today `supportingLabel()` is the only user and already does. A
  `Capabilities.fromJson` test with an Auto entry (no `scale_factor`, first in
  the list) that checks `scaleFactor == null`, `phaseOneModel == "Auto"`, and
  `supportingLabel() == null` would protect this. Like `MessagesTest`'s
  existing model tests, it would need no device.
- **Sustain warning.** `sustainWarning()` suggests "a smaller model or lower
  quality". On Auto the user cannot pick a smaller chain inside Auto, but they
  can pick another model, so the message is still accurate. A future change
  could reword it when the session model is the Auto entry.
- **Which chain ran.** For Auto sessions, `GET /status` `sessions[].pipeline`
  gains `auto: {range_max_height: int | null, model: str}`: the range the
  source fell in (`null` for the final "above" range) and the model, preset or
  `passthrough` it names. `active_stages` lists the stages actually running
  after the display trim. The block is absent for other sessions. The
  [protocol][status] calls it **diagnostic** (not part of the §1.1 stable
  contract), so it suits telemetry or debug overlays only. The top-level
  `/status` `models` list also starts with `Auto` while it is listed.

[caps]: https://github.com/brpjerry/upscale-relay/blob/main/docs/PROTOCOL.md#server--client
[status]: https://github.com/brpjerry/upscale-relay/blob/main/docs/PROTOCOL.md#11-get-status-fields-clients-may-rely-on
[design]: https://github.com/brpjerry/upscale-relay/blob/main/docs/superpowers/specs/2026-12-12-auto-preset-design.md
[manager]: https://github.com/brpjerry/upscale-relay/blob/main/docs/superpowers/specs/2026-12-12-preset-manager-design.md
[server]: https://github.com/brpjerry/upscale-relay/blob/main/relay_server/server.py
[tests]: https://github.com/brpjerry/upscale-relay/blob/main/tests/test_server_auto.py
