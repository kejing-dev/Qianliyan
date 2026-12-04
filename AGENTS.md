# 千里眼 Qianliyan (remote assist)

Renamed from 借眼 Jieyan on 2026-10-20 (user). Only the shown names changed (app label, lobby title, expert page);
the package `io.embodit.jieyan`, the factory appId `jieyan`, the log tag `Jieyan`, the debug action
`io.embodit.jieyan.DEBUG` and the class names keep the old name on purpose.

See-what-I-see remote assistance for PICO OS 6 (Swan). Kotlin, PICO Spatial SDK 6.1.9, one Mixed Stage
(passthrough), package `io.embodit.jieyan`, v0.2.0 (design v3: real VST picture via SpatialML Readback Mode +
two-way voice, `design/v3-vst-voice.md`, changes C1–C14). The worker wearing the headset shares the live camera
picture with an expert in a browser on the same LAN; the expert draws on the video and the chalk lines appear
at the same place on a head-locked transparent "visor glass" 1.0 m in front of the worker's eyes; the worker
can draw back in blue, and the expert sees it on the video.

Design package (binding): `design/design-doc.md` (v2, 2026-10-19), `design/networking.md` (link scheme A:
headset-hosted HTTP + WebSocket, MJPEG frames), `design/preview.html` (clickable prototype),
`C:/Users/Admin/Downloads/spatial-app-factory/apps/jieyan/design-package.json` (states S1–S9, E1–E3).
Archetype D, reference repo Spatial Ruler (`../spatial-ruler`: same Mixed Stage + panel-pool skeleton).

## What is built (v0.1.0, emulator-verified)

- Lobby card (S1 / S2): address `http://<ip>:8765`, 4-digit PIN (new per session), camera-permission row,
  one line of help; lazy-follow 1.2 m ahead.
- Call strip (S3–S9): live dot, status line, pen / undo / clear / share / end keys; inline end confirmation
  (S9) brings the strip 8 dp nearer; reconnecting (S6) runs a 2 dp alert progress line along the bottom.
- Visor glass: head-locked (`AnchorTarget.createCameraTarget()`), 1024 x 576 dp panel scaled to W/fx x H/fy
  metres from the camera intrinsics; both parties' strokes with a dark halo, the expert's pointer dot
  (700 ms), chalk-blue frame + chip while the worker's pen is on (the 4 % veil is the ECS quad `GlassVeil`
  behind the panel); press-and-drag on it is a blue stroke. The glass panel carries no material.
- Ktor CIO server on :8765 (`GET /` = `assets/expert.html`, `WS /ws`), one expert at a time, PIN gate with
  a 60 s lock after 5 wrong tries, reconnect with the same session within 30 s, JPEG frames `[u32 seq][u64 ts][jpeg]`.
- Expert page: PIN gate (E1), 16:9 viewfinder with frame + strokes + pointer, chips (对方画笔已开 / 画面 3 秒前),
  overlays (paused / reconnecting / error), chalk tray (3 colours, 3 widths, undo, clear, 8 s fade), snackbar
  with undo after clear (E2), end dialog (E3), ping/RTT + fps in the top bar, reconnect every 2 s.
- Camera: **synthetic source** (drawn workbench with a clock and a moving arm, 640 x 360 @ 12 fps, JPEG q70)
  on the emulator and, for now, on a device too. `VstReadbackCameraSource` holds the SpatialML Readback
  Mode contract and answers "not available" until the device station implements it.
- Debug broadcast `io.embodit.jieyan.DEBUG` (debug builds) to put the app in any design state; see below.

Not built / device only: VST readback (frame rate, latency, aspect, intrinsics -> glass alignment), head-lock
feel on a real head, CAMERA runtime permission on a headset (the lobby's 授权 key starts `PermissionActivity`;
on the emulator the synthetic source needs no permission and the row reads 已授权).

## v0.2.0 (design v3, 2026-10-22) — real picture + two-way voice

- **Picture (C1–C5)**: `platform/camera/VstReadbackCameraSource` — SpatialML Readback Mode, one graph per start:
  `rectifiedVSTAccess(right = local R8G8B8_U, timestamp = global, camK = global FLOAT32 3x3)` ->
  `convertColor(RGB_TO_RGBA, -> global R8G8B8A8_U)`; session `InitInfo(W, H, 0, 0, 0, DISABLED)`; submit every
  66 ms, read the stamp back (unchanged = not a new frame, skipped), then the RGBA frame (`copyPixelsFromBuffer`
  into an opaque ARGB_8888 bitmap) -> JPEG q70 (q55 after 3 s < 12 fps) -> the conflated frame channel. camK is read
  once -> `CameraIntrinsics` -> glass size and the page's viewfinder aspect (W/fx : H/fy, no fixed 16:9).
  The readback runs only while needed: S10 from the expert's arrival / resume / [重试] until the first frame
  (5 s per graph build, then S8 timeout), off while paused, reconnecting, after the end. The **emulator** keeps
  `SyntheticCameraSource` (page chip 「演示画面 · 模拟器没有摄像头」, S3d); a headset never shows it.
- **Size probe** (design §1.3): in the lobby, 3 s after launch, camera granted: 960x540 -> camK says
  |fx-fy|/fx = 0.25 (the native image is 4:3) -> 1024x768 -> square (fx = fy = 651.2) -> remembered in prefs `vst`
  (with the intrinsics). `vstreset` forgets it. Degraded (< 10 fps for 3 s at q55) -> the next session uses 640x480.
- **Voice (C6–C14)**: `platform/audio/VoiceEngine` — `AudioRecord(VOICE_COMMUNICATION)` 16 kHz mono + AEC + NS
  (both `isAvailable` = true on the Swan), `AudioTrack(USAGE_VOICE_COMMUNICATION)` on the same audio session,
  `MODE_IN_COMMUNICATION` + `setCommunicationDevice(built-in speaker)` (Swan reports `speaker`), 60 ms jitter
  buffer, ≤ 200 ms. Second WebSocket `/audio?session=…`, packets `[u16 seq BE][u8 flags][PCM16 LE x 320]`, flags
  bit0 = muted (then empty packets every 200 ms), bit1 = expert held (half duplex). The engine runs from the
  arrival to the end, not while reconnecting. 0.3 s connect / hang-up tones on both sides. Page: `getUserMedia`
  inside the [连接] click, AudioWorklet capture/playback (LAN http has no AudioWorklet: listen-only fallback with
  scheduled buffers), echo fallback = the expert's mic is held while the worker speaks (+300 ms).
- **https (C10)**: `platform/net/TlsGateway` — `SSLServerSocket` :8766 with a self-signed cert (Ktor
  `buildKeyStore`, RSA 2048 / SHA256withRSA, SAN = LAN IPs + 127.0.0.1, stored as BKS in files/tls.bks, re-signed
  when a new IP is not covered), piping to the server's loopback-only plain connector :8767 (Ktor CIO has no TLS
  connector). `/info` -> `{link, https, httpsPort, secure}`; the page shows E6 on LAN http when https is up.
  Link label: loopback on :8765 = `USB` (adb forward), everything else `Wi-Fi`.
- **Lobby card (C11)** 640 x 448 dp: address without `http://` + PIN on one row, camera + microphone rows
  ([授权], [去设置] after "don't ask again": S2 / S2m / S2s), the hotspot / USB help with the adb command.
  Both permissions are asked at launch (`PermissionActivity`), re-checked every 1.5 s (coming back from settings).
- **Call strip (C12)** 680 x 112 dp, 6 keys (🎙 first, with the level ring), a fixed wave slot (expert speaking),
  one status line by the v3 priority list.

### Device facts (Swan B3110 PB324XJGL2090081G, 2026-10-22)

- VST readback 1024x768 @ 15 Hz: page 14–15 fps (60 s average 14.6), readback 4 ms + JPEG 9–10 ms per frame,
  15–80 KB per frame (scene dependent), first frame 0.3–0.4 s after the expert connects; the page's latency
  (readback -> displayed, via the ping/pong clock offset) ≈ 20 ms over USB. The VST exposure -> readback part is
  not in it (stamp format undocumented), so the "约" stays; the stopwatch calibration of design §1.5 is still open.
- **The camera works only while the headset is awake.** Asleep (display off, `dumpsys power`
  `mWakefulness=Asleep`, typical when it lies on the desk) Secure MR logs `[CAMERA ERROR]: camera >>> configure =>
  -1` / `camera is opening, but not ready`, sensorproviderservice `camera status check … is not available`.
  Bench tests: `adb shell input keyevent KEYCODE_WAKEUP` every 15 s. The source retries the build once and opens a
  new session twice when no frame comes within 2.5 s; on a worn headset this does not happen.
- adb broadcasts are not delivered while the display is off. **Debug builds also take every debug command over
  HTTP**: `curl "localhost:8765/debug?cmd=state&s=S8:timeout"` (after `adb forward tcp:8765 tcp:8765`); 404 in release.
- The in-app browser pane blocks the microphone (the page shows E5). Voice was verified with Playwright + Edge
  (`--use-fake-device-for-media-stream`): page -> headset beep received; headset `tone` -> page level 0.87 and
  「现场在说话」; mute both ways; https on a non-localhost name with the self-signed cert accepted -> secure
  context, mic and wss work, label Wi-Fi. Real cross-LAN https (Wi-Fi isolation here), acoustic echo with a person
  wearing the headset and mouth-to-ear delay are not verified.
- `pico-cli capture screenshot` on the Swan fails while the display is off ("Failed to take screenshot").

### v3 debug commands (also over HTTP `/debug?cmd=&s=&a=`)

| cmd | arguments | effect |
|---|---|---|
| `state` | S10 S11[:fps] S3d S12 S13 S14[:worker/expert] S15[:insecure/denied] S6a S1u S2m[:both] S2s[:cam/mic/both] S8:perm/timeout/readback/novst | the v3 states (S2 also takes `:both`) |
| `mute` | s="worker on/off" or "expert on/off" | either side's mute |
| `speak` | s="worker/expert [ms]" | injected speaking level (S14) |
| `expertmic` / `drop` / `audio` | ok/insecure/denied · audio · on/off | S15 · close only /audio (S6a) · mark linked |
| `https` / `never` / `mic` | on/off · cam/mic/both/off · denied/granted | S1u · S2s · microphone row |
| `fps` / `tone` / `vst` / `vstreset` | N · ms · a=W,H · – | emulator picture rate (S11) · headset 440 Hz test tone · restart VST at W x H · forget the probe |

### v3 QA screenshot list (add to the list below)

| state | how to reach | what must be in the shot |
|---|---|---|
| S10 | `state S10` | strip 「正在打开摄像头…」; page dark viewfinder + ring 「正在打开头显摄像头…」「通常 1–3 秒」 |
| S11 | `state S11` (emulator picture at 5 fps) | page only: pill 「卡顿」, meta 「卡顿 5 fps · 约 … ms」, chip 「画面有点卡 · 已自动降画质」 after 3 s |
| S8 ×4 | `state S8:perm` / `:timeout` / `:readback` / `:novst` | strip 「画面不可用 · <短语>」 red; page reason + [重试] (none for novst); [重试] -> S10 1.2 s -> back to S8 with the 3 s countdown (emulator) |
| S3d | any live state on the emulator | page chip 「演示画面 · 模拟器没有摄像头」 bottom left |
| S12 / S13 | `state S12` / `state S13` (or M on the page) | 🎙 alert + 「直播 · 我已静音」 / 「直播 · 专家已静音」; page chip 「现场已静音」 / 🎙 「已静音」 orange |
| S14 | `state S14:expert` (or `:worker`) | strip: three green bars before the text (text unchanged) / mic ring; page 「现场在说话」 needs real voice (`tone` on a device) |
| S15 | `state S15` | strip 「直播 · 专家只能听，不能说」 |
| S6a | `state S6a` | strip 「语音断开 · 正在重连」 alert, 🎙 disabled; page chip 「语音重连中」, back by itself in ≤ 2 s |
| S1u / S2m / S2s | `state S1u` / `state S2m` / `state S2s` | lobby extra line / mic row alert + [授权] / both rows [去设置] |
| E4 / E5 / E7 / E6 | page hooks `jieyan.forceMic('insecure' / 'denied')`, `jieyan.suspendAudio()`; E6 = open `http://<non-localhost>:8765` | alert bar / alert bar + [重试] / chip 「🔇 点一下恢复声音」 / E6 card |

## Structure and why

```
app/src/main/java/io/embodit/jieyan/
  Main.kt                      DefaultStage { JieyanTheme { JieyanScreen() } }
  domain/                      Geometry (Vec3/Quat4/HeadPose/FacePanel), Session (Stroke, Phase, DataState,
                               CameraIntrinsics, Pin), Protocol (wire JSON + binary frame)   -- no SDK types
  platform/                    SpatialApplication, LaunchActivity, PermissionActivity (+ CameraPermission), JieyanLog
  platform/tracking            HeadTracker (HMDTrackingProvider, read once per frame)
  platform/camera              CameraSource (interface + factory + VstSize probe cache), SyntheticCameraSource (emulator), VstReadbackCameraSource
  platform/audio               VoiceEngine (AudioRecord + AEC/NS, AudioTrack, jitter buffer, levels, tones)
  platform/net                 AssistServer (Ktor CIO: page, /info, /debug, /ws, /audio), TlsGateway (:8766 -> :8767), NetworkAddress
  platform/DebugBridge         HTTP twin of the debug receiver (debug builds install it from debug/DebugInit)
  ui/theme                     JieyanTheme (PicoTheme + 4 semantic roles), JieyanColors (the only colour literals),
                               JieyanTypography (Noto Sans + Noto Sans SC subset, type roles of the design)
  ui/session                   SessionViewModel (the state machine S1–S9, server + camera owner), SessionUiState /
                               SessionEvent, JieyanScreen (wiring: frame system, probe host, start/stop)
  ui/session/components        JieyanStage (SpatialView + the three AttachmentPanels), LobbyCard, CallStrip, VisorGlass
  ui/session/scene             JieyanScene (+ JieyanFrameSystem, LazyFollow), PanelRig (panel pool, ported from Ruler), SceneKit
  ui/session/debug             Probe (control bounds registry + host seam; no-ops in release)
app/src/debug/                 DebugCommandReceiver, DebugCommands
app/src/main/assets/expert.html   the expert console (single file, no external resources)
tools/                         dev.sh (pinned to emulator-5560), cap.sh (console screenshot), subset_cjk_font.py
```

One direction of data: panel controls / page messages / debug hooks -> `SessionViewModel.onEvent` or
`onMessage` -> `SessionUiState` -> panels (Compose) and `JieyanScene.render` (which panel stands where).
Per-frame work (head pose, lazy follow, facing) lives in `JieyanScene.onFrame` only (one registered `System`)
and never goes through Compose. Strokes are low-frequency UI content drawn by a Compose `Canvas` on the glass
panel; the worker's live stroke is batched to the page every 33 ms. The headset is the authority: the page
mirrors `state`.

## Runtime facts (emulator-5560, AVD PICO_6_1_Verified, SDK 6.1.9, 2026-10-20)

- Everything in Spatial Ruler's AGENTS.md "Runtime facts" about attachment panels applies here (PanelRig is a
  port): a panel parented under a disabled holder never appears; a parked panel below a head anchor steals the
  pointer; a panel composes its content only after it is in view; `faceViewer` writes the turn into the holder;
  1 dp = 0.8 mm at scale 1.
- The emulator has no camera: `SyntheticCameraSource` is chosen whenever `Build` says emulator, or the VST
  source is unavailable (always, in v0.1.0). The picture carries `SYNTH mm:ss.mmm #frame` for latency checks.
- Head lock: the glass hangs on a camera anchor (`AnchorComponent(AnchorTarget.createCameraTarget())`,
  offset (0, 0, -1.0) m, no facing rotation). The design's "ECS 每帧写 transform" is realised by the platform's
  camera target (same result, no one-frame lag); the frame system still drives the lazy-follow panels.
- Glass size: `kx = (W/fx) / (1280 dp * 0.0008)`, `ky = (H/fy) / (720 dp * 0.0008)`; with the synthetic
  intrinsics (fx = fy = 609.5 for 640 x 360) the glass is 1.05 x 0.59 m at 1 m. A device's intrinsics come from
  `cameraMatrixResult` of the readback pipeline (see `VstReadbackCameraSource`).
- Stage dialogs: `AlertDialog` / `SnackbarHost` do not work in a Stage (Ruler finding), so the end confirmation
  is inline on the strip and status hints are the strip's status line (design decision, not a workaround).
- Emulator frame rate idles at 1–4 fps; the first head poses are the origin, so the lazy-follow panels wait for
  a real pose before they park (`FOLLOW lobby park ...` in the log).
- Attachment panels render at density 2 (`bounds` -> `PANELPX`: 640 dp = 1280 px).
- **No backdrop material in the visor glass panel** (QA round 1, q1-1). With the pen chip drawn as
  `backgroundMaterial(Material.Thick)`, the whole full-view glass panel came up with an opaque black band
  over its lower part (its backdrop sampled black), 4 / 4 captures, sometimes the call strip's glass with it;
  the band's height varied (35–65 % of the glass) and did not depend on the panel size (1280 x 720 and
  1024 x 576 dp both showed it). Taking only the 4 % veil fill out of the panel did not help; replacing the
  chip's material by a solid pill (`JieyanColors.ChipInk`) did: 0 dark pixels in 12 + 10 + 9 captures. The veil
  stays an ECS quad (`GlassVeil`: TRANSPARENT, depth write off) so the panel has nothing over its whole area.
  Small glass panels (lobby card, call strip) keep `Material.Regular`.
- Launch-time flicker (emulator): within ~20 s after a (re)launch the call strip's `Material.Regular` glass was
  black in 2 of 36 captures and back on the next capture (4 → 9 → 16 s: ok, black, ok); 0 of 10 once warm.
  Shoot every state twice, >= 8 s apart; a strip that is black once and clean on the retake is this flicker.
- **A glass panel must keep redrawing** (QA round 2, q2-1, v0.1.3). `backgroundMaterial` is a property of the
  panel's graphics layer (`SpatialGraphicsLayerScope.setBackgroundMaterial`, set in `placeWithLayer`): the
  glass is composited into the panel's own frame. In the first seconds after a panel comes into view the
  emulator can present a frame partially (top drawn, the rest opaque black). The strip heals within a frame or
  two because its live dot redraws all the time (QA video 0:14–0:16); the static lobby card after ⏻ → 是 kept
  the black for 1.5 min. `glassRefresh()` right after `backgroundMaterial(...)` (lobby card, call strip)
  re-records the material layer every 500 ms; debug builds log `GLASS redraw panel= tick= draws=` (about
  1 draw / s on the emulator). Any new glass panel needs it too. A/B: refresh off → black from +10.6 s to
  +27 s (q2-1); on → 30 / 30 ⏻ → 是 cycles settle clean, 6 single black captures in 198, each clean on the next
  capture (≤ 2.7 s). Sparser ticks in the first seconds made it worse (black held ~5 s): keep 500 ms.
  Shooting S1 after ⏻ → 是: the card first shows +10–14 s later (emulator panel lag); shoot at ≥ +16 s and
  retake once — a single black capture that is clean on the retake is this transient, not q2-1.
- The expert page's full state travels on the welcome's own socket (`HelloResult.Welcome.state`): a
  `send()` posted from `onHello` raced the socket's registration and was dropped.
- Host port 8765 is usually taken (another session's forward): `tools/dev.sh web` forwards to host :18765.

## UI rules

- All 2D UI is SpatialUI inside `PicoTheme` (`JieyanTheme`). No Material / Material3 anywhere
  (`grep -rEf ../spatial-app-factory/bin/material-grep.txt app/src` must stay empty).
- Colours come from `PicoTheme.colorScheme` roles or `JieyanColors`; every `Text` passes `color`. Content on
  chalk yellow (`interaction`) is `InkOnChalk`.
- Copy lives in `res/values` (zh, default) and `res/values-en`; re-run `python tools/subset_cjk_font.py`
  whenever the Chinese strings change (it subsets `C:\Windows\Fonts\NotoSansSC-VF.ttf`).
- Design tag -> component: toggle-icon-button -> `ToggleIconButton` (pen, share), icon-button -> `IconButton`
  (undo, clear, end), button -> `Button` (是 / 否 / 授权), dot-badge -> `DotBadge` (live dot),
  linear-progress -> `LinearProgressIndicator` (reconnecting), chip -> glass pill with `backgroundMaterial`
  (the glass chip is content, not a control). Glass root panels: `clip(shape)` + `backgroundMaterial(Material.Regular)`.

## Build, run, verify (Git Bash; device commands are pinned to emulator-5560)

```bash
tools/dev.sh build            # assembleDebug -> .scratch/build.log (JAVA_HOME inlined)
tools/dev.sh install && tools/dev.sh relaunch
tools/dev.sh log 'STATE|WS|SERVER|CAM' 60
tools/dev.sh crash
tools/cap.sh NAME             # console screenshot -> .scratch/shots/NAME.png
tools/dev.sh web              # adb forward headset :8765 -> host :18765; open http://localhost:18765, enter the PIN from the lobby card
```

The emulator's PIN: `tools/dev.sh cmd dump` -> `DUMP {... "pin":"1234" ...}` (or read it off the screenshot).

## Cloud link (2026-12-04, design/cloud.md) — experts on another network

- `cloud/` is a small Node service (pairing by 6-digit code, WebRTC signalling, serves `expert.html` in cloud mode);
  coturn does the relaying. `cloud/deploy/startup.sh` sets one Debian VM up. Deployed 2026-12-04 at
  `https://136-87-9-88.sslip.io` (details and how to update it: design/cloud.md, "当前部署"). The host key lives on
  the VM and in the developer's `~/.gradle/gradle.properties` (`qly.cloudUrl`, `qly.cloudKey`), never in git.
- Headset: `platform/net/CloudLink.kt` (libwebrtc via `io.getstream:stream-webrtc-android`, OkHttp for the socket).
  It reports to the session through the same `AssistServer.Listener`; `SessionViewModel.tell()` sends protocol
  messages on whichever link has the expert. With a cloud expert the voice is WebRTC's, `VoiceEngine` stays off.
- The cloud URL is a build property, never in git: `-Pqly.cloudUrl=https://host` (empty = LAN only). Debug:
  `cloud` s=`url http://10.0.2.2:8787` | `url default` | `relay on|off` | `off`.
- `expert.html` is one file for both modes: `window.QLY_CLOUD` (injected by `cloud/server.js`) switches the
  transport (`rtc`, `cloudAudio`); everything below `open()` / `send()` is shared. Do not fork the page.
- Tests: `cd cloud && npm test` (signalling rules), `npm run e2e` (two headless Chromes, both forced onto the relay),
  `CODE=<code> BASE=http://localhost:8787 node test/e2e.mjs` (the real app on the emulator as the host). Against the
  deployed server: `LOCAL_DEV=http://localhost:8787 node test/e2e.mjs https://<host>` with `npm run dev` started as
  `DEV_HOST_SERVER=https://<host> DEV_HOST_KEY=<key> npm run dev` (the stand-in page is only ever served locally);
  `RELAY=tls` leaves only TURN over TLS on 443.
- Learned the hard way: an ICE candidate can arrive before the answer — queue it until the remote description is
  set (both ends do). OkHttp needs `onClosing` answered or a server-side close is only noticed by the ping timeout.
  On macOS an idle headless Chrome naps (a connect takes 10 s): the e2e keeps each page awake with CDP calls and
  runs one Chrome per page.

## Activation (2026-12-04, design/license.md) — the headset asks for a code

- State: UI and state machine done and emulator-verified; **no client for the license server yet** (its interface is
  behind a login and has not been read). `LicenseBackends.forBuild()` returns null, so every build runs without the
  gate. Do not write a client from a guess: read the real interface first (design/license.md §4).
- With a backend: lobby shows `ActivationCard` (A1 needed · A2 checking · A3 refused · A4 expired) in the lobby
  panel instead of the pairing card; `onHello` rejects with `license`; `startCloud()` opens no room. After a grant
  the pairing card carries `LicenseBadge`. Expiry is only applied in the lobby (`licenseCheck`, 30 s).
- Files: `domain/License.kt` (rules, `LicenseBackend`), `platform/license/` (store, backend factory, device id),
  `ui/session/components/ActivationCard.kt`, the "activation" section of `SessionViewModel`.
- Debug: `license` s=`on [ms]` (gate on with `ScriptedLicense`; codes starting OK / OK7 / USED / OLD / NET / ERR
  script the answer) · `off` · `type <code>` · `submit` · `reset` · `expire` · `days <n>`; `ui` s=activate.
  `dump` has `license`, `licenseError`, `licenseDaysLeft`, `licenseDraft`, `licenseCode` (masked).
- Tests: `sh ./gradlew testDebugUnitTest` (`LicenseRulesTest`). Not verified: the system keyboard on the field in a
  headset (the emulator cannot click a spatial panel; text was injected with `license type`).

## Debug commands (debug build only)

`adb -s emulator-5560 shell "am broadcast -a io.embodit.jieyan.DEBUG -p io.embodit.jieyan --es cmd NAME [--es s 'text'] [--es a 'numbers']"`
or `tools/dev.sh cmd NAME [text] [numbers]`. One `Jieyan` log line answers each.

| cmd | arguments | effect |
|---|---|---|
| `state` | s=S1..S9 | jump to the named design state (S3+ connect a simulated expert when no browser is on) |
| `expert` | s=connect\|disconnect | simulated expert joins (-> live) / leaves (-> reconnecting) |
| `stroke` | s=expert\|worker, a=x0,y0,x1,y1,… | a finished stroke (normalised 0..1); no numbers = a hook-shaped sample around the lamp |
| `pointer` | a=x,y (none: hide) | the expert's pointer dot |
| `pen` / `share` / `fade` | s=on\|off | pen, sharing, 8 s fade |
| `undo` / `clear` / `end` / `confirm` | `confirm` s=yes\|no | as the strip keys |
| `data` | s=normal\|stale\|error | picture state, sticky until `data normal` |
| `reconnect` | s=on\|off\|timeout | socket dropped / back / 30 s passed |
| `perm` | s=denied\|granted | camera permission result |
| `license` | s=on [ms]\|off\|type <code>\|submit\|reset\|expire\|days <n> | activation gate with a scripted server (see Activation) |
| `ui` | s=pen\|undo\|clear\|share\|end\|confirm_yes\|confirm_no\|grant\|activate | press a control by name |
| `dump` | | `DUMP {json}` (also files/dump.json) |
| `pose` / `panels` / `bounds` / `park` | | head pose / panel pool / control bounds / re-park the lazy-follow panels |

## QA screenshot list (design-package `states[]`; `tools/qa_shot.sh <id> ["cmd word numbers" ...]` waits 8 s, then shoots)

Panels lag 3–8 s behind a state change on the emulator. Every `state S3..S9` starts from the same base (live,
picture normal, no confirmation), so the states can be shot in any order.

| state | how to reach | what must be in the shot |
|---|---|---|
| S1 配对 | launch, or `state S1` | lobby card 1.2 m ahead: title, `http://<ip>:8765`, 4-digit PIN, 「摄像头 · 已授权」; no strip, no glass frame |
| S2 权限被拒 | `state S2` (or `perm denied`) | permission row in error red with 「摄像头权限未授权 · 专家将看不到画面」+ [授权] |
| S3 直播 | `state S3` (or connect a browser with the PIN) | strip 「● 直播 专家已连接」with the breathing dot; glass invisible; `stroke expert` puts a yellow hook on the glass, `pointer 0.5,0.5` a yellow dot |
| S4 我在画 | `state S4` | glass stays see-through (room visible behind it, no black) with a 2 dp blue frame + dark chip 「在玻璃上画 · 专家同步看到」; strip ✎ selected, status 「画笔开 · 在玻璃上画」; `stroke worker` draws blue |
| S5 已暂停 | `state S5` | dot off, status 「已暂停共享」in alert orange, share key shows the closed eye; ✎ ↶ 🗑 disabled (sample 4.3) |
| S6 重连中 | `state S6` | status 「重连中…」alert + ↻, pen / undo / clear disabled, progress line along the bottom of the strip |
| S7 画面过期 | `state S7` | status 「画面 3 秒前」alert (page: grey viewfinder + chip) |
| S8 画面不可用 | `state S8` | dot off, status 「画面不可用 · 读回失败」error red + ⚠, ✎ ↶ 🗑 disabled (sample 4.5; a pen that was on goes off) (page: error overlay) |
| S9 结束确认 | `state S9` | strip shows 「结束会话并停止共享？」+ [是] (chalk yellow) + [否]; strip 8 dp nearer |
| E1–E3 | browser at `http://localhost:18765` after `tools/dev.sh web` | gate card / snackbar after clear / end dialog (`<dialog>` is top layer: assert with `document.getElementById('end-dialog').open`) |

`tools/dev.sh cmd dump` reports `designState` for the assertion; `window.jieyan.state()` on the page mirrors the console.

## Log (tag `Jieyan`)

`STATE <S?> phase= why= pin= expert= pen= data= strokes=` · `SERVER started|stopped|address=` · `WS welcome … link=|closed|dropped|pin wrong|hello rejected` · `AUDIO open|closed|dropped in= out=` · `VOICE start|on|stop aec= ns= device=` · `TLS started|certificate signed san=` ·
`CAM source=|probe|vst start|vst graph ready|vst stats fps= readMs= encMs= kb=|first frame|intrinsics|error` · `STROKE expert|worker|debug|undo|clear|unclear` · `PERM camera granted=` · `STAGE root|enter|disposed` ·
`SCENE attached|detached` · `PANEL bound id=` · `FOLLOW lobby|strip park|slide` · `FRAME n= head= fwd=` (every 5 s) · `CMD recv` · `DUMP {json}` ·
`POSE hmd …` · `PANEL id=… pos=… scale=…` · `CTRL panel= name= cx= cy= w= h=` · debug builds: `PTR panel= ev= x= y=`, `RIG slot id= shown|parked|stowed`, `GLASS redraw panel= tick= draws=`.

## Next steps / open points

- Done in v0.2.0: VST readback (15 fps), voice, https. Still open on a worn headset: the stopwatch latency
  constant, the glass against a known object at 1 m (camK 1024x768 -> 1.572 x 1.179 m at 1 m), the CAMERA /
  RECORD_AUDIO system dialogs, acoustic echo, mouth-to-ear delay, cross-LAN https (hotspot) with Chrome and Edge.
- Multi-expert, WebRTC / cloud relay (scheme B/C/D), Opus are later.
- Other AI sessions own `emulator-5554` (Codex), `emulator-5556` (Spatial Ruler) and `emulator-5558` (ThreeViews).
  Only ever use `emulator-5560` (AVD `PICO_6_1_Verified`) and, for the device checks, the Swan `PB324XJGL2090081G`.
