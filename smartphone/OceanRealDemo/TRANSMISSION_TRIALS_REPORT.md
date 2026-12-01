# Direct Two-Device Image Transmission — Timing and Trial Report

Generated: 2026-11-30  
Repository: `/home/user/Research_Codes/watercomms`  
Project: `smartphone/OceanRealDemo`  
Branch: `hybrid_advancement`  
Installed package: `com.example.root.ffttest2`  
Devices: sender `RZCX21Y63KX`, receiver `RZCX21Y5SBH`

---

## 1. Objective

Implement **direct two-device raw image transmission** with no relay:

- Sender: `RZCX21Y63KX`
- Receiver: `RZCX21Y5SBH`
- Acoustic path: speaker → microphone, direct CSS/chirp packets with ACKs.
- Optical path: back camera/flashlight → back camera, UFlash-style OOK frames.
- Receiver must start `LISTEN` / `START DECODING` **before** sender presses `IGNITE`.
- Reconstruct the received image with `ImagePacketizer` → `ImagePacket` → `ImageAssembler`.
- Keep optical throughput drastically faster than the legacy app path.
- Keep UI unchanged unless necessarily required; later approved a minimal header spinner.

All implementation changes remain **uncommitted** on `hybrid_advancement`.

---

## 2. Current timing summary

### Measured acoustic, current default (`Balanced 48/q50`)

| Metric | Value |
|---|---|
| Preset | `Balanced 48`, compression quality `50` |
| Image payload (exact WebP bytes) | `880 B` (RIFF size `872`, derived from diagnostic packet 0) |
| Acoustic payload per packet | `64 B` padded |
| Packets | `14` |
| Sender `ACOUSTIC TX` log | `12:25:33.455` |
| First packet serialized | `12:25:33.576` |
| Packet 7 serialized | `12:25:52.517` (`+18.941 s`) |
| Packet 8 serialized | `12:26:06.290` (`+52.714 s`) |
| Last packet serialized | `12:26:40.040` (`+66.464 s`) |
| Receiver full image assembly | `12:26:42.217` |
| Receiver protocol completion | `12:26:46.783` |
| Sender completion | `12:26:47.317` |
| Sender wall-clock time | **~73.9 s** |
| Receiver image-ready time | **~68.8 s** |
| Final sender status | `Acoustic Transmission Complete.` |
| Final receiver status | `Acoustic transfer complete: 14/14 packets` |

The `+13.8 s` gap between packets 7 and 8 is the ACK/window boundary behavior already present in the validated protocol. A sender log line at `12:26:01.229` reports `ACK timeout for packets 1-8; retry 1`.

### Measured acoustic, pre-selector fast baseline (`32px/q10`)

| Metric | Value |
|---|---|
| Image payload | `718 B` |
| Packets | `12` |
| TX start | `12:15:57.687` |
| Receiver completion | `12:17:12.088` |
| Sender completion | `12:17:12.517` |
| Total sender time | **74.83 s** |
| First arrival | packet `0` at `12:16:00.477` |
| Window boundary | packet `7` at `12:16:18.912`, packet `8` at `12:16:25.216` |
| Last unique packet | packet `11` at `12:16:33.116` |
| ACK timeouts | packets `9-12` at `12:16:39.610` and `12:16:56.729` |
| Side effect | packets `8-11` arrived three times each because the receiver already had all unique packets |

The new `Balanced` run produced a larger image (`880 B` vs `718 B`, about `+22.6%`) and two more packets (`14` vs `12`), but total time stayed about the same because transfer time is dominated by the acoustic ACK/window schedule, not by payload size at these rates.

### Measured optical, pre-selector fast baseline (`32px/q10`)

| Metric | Value |
|---|---|
| Image payload | `638 B` |
| Optical payload per packet | `108 B` |
| Serialized packet size | `119 B` |
| Frame length | `1437 slots` |
| Slot time | `35 ms` |
| On-air time per packet | `1437 × 35 ms = 50.295 s` |
| Packets | `6` |
| First TX | `02:20:18.641` |
| Last TX done | `02:25:20.909` |
| Measured wall-clock | **302.27 s (5.04 min)** |
| On-air-only time | `6 × 50.295 = 301.77 s` |
| Serialized goodput | `2.36 B/s` |
| Image-byte goodput | `~2.14 B/s` |
| On-air bit rate | `18.93 bit/s` |
| Packet delivery ratio | `100%`, `6/6` CRC-valid packets |
| Receiver status | `IMAGE RECONSTRUCTION COMPLETE!` |
| Erasures | `6, 4, 8, 3, 22, 14 / 1437` slots per packet |

### Projected optical with current default (`Balanced 48/q50`)

This was **not re-measured end to end** after adding the selector. It is derived from the exact same image payload measured in the current acoustic run.

| Metric | Value |
|---|---|
| Image payload | `880 B` |
| Optical payload per packet | `108 B` |
| Packets | `ceil(880 / 108) = 9` |
| On-air time | `9 × 50.295 = 452.655 s` |
| Expected wall-clock | **~455–460 s (7.6–7.7 min)** |
| Serialized goodput | `9 × 119 / 452.655 ≈ 2.37 B/s` |
| Image-byte goodput | `880 / 452.655 ≈ 1.94 B/s` |
| On-air bit rate | unchanged: `18.93 bit/s` |

To restore the validated `~302 s` optical timing, select `Fast 32` in the spinner before `IGNITE`.

---

## 3. Final image-quality setup

A minimal UI spinner was added in the header because the user chose **“Add UI quality selector”** when asked how to trade transfer time for image quality.

Presets:

| Spinner label | Resize limit | Compression quality | Intended use |
|---|---:|---:|---|
| `Fast 32` | `32 px` | `10` | Original behavior, fastest optical |
| `Balanced 48` | `48 px` | `50` | Default; less blurry acoustic images |
| `High 64` | `64 px` | `60` | Sharpest, longest transfer |

Implementation details:

- `app/src/main/res/layout/activity_dashboard.xml`
  - Added `Spinner` `qualitySpinner` in the header.
  - Size `104dp × 36dp`, `8dp` end margin.
  - Verified bounds: `[652,109][945,210]`.
  - Bottom controls stayed at their original coordinates:
    - `IGNITE`: `[42,1867][382,2008]`
    - `LISTEN`: `[410,1867][751,2008]`
    - `STOP`: `[765,1867][1038,2008]`
    - `START CAMERA`: `[42,2022][526,2163]`
    - `CAPTURE`: `[554,2022][1038,2163]`
- `app/src/main/res/values/strings.xml`
  - Added `quality_preset_labels`: `Fast 32`, `Balanced 48`, `High 64`.
- `app/src/main/java/com/example/root/ffttest2/DashboardActivity.java`
  - Added arrays `QUALITY_RESOLUTIONS = {32, 48, 64}` and `QUALITY_COMPRESSION = {10, 50, 60}`.
  - Default index `1` (`Balanced 48`).
  - `startTransmission()` now passes the selected preset into `ImagePacketizer.packetize(...)`.
  - Status line now includes the selected label, e.g. `Igniting Balanced 48...`.
- `app/src/main/java/com/example/root/ffttest2/transport/ImagePacketizer.java`
  - Added overload `packetize(bitmap, imageId, payloadSize, padPayloads, resizeLimit, compressionQuality)`.
  - Old overloads delegate to the original `32px/q10` constants, preserving compatibility.
  - `WEBP_LOSSY` is used on API 30+, `WEBP` on older modern versions, `JPEG` as final fallback.
  - `ImageAssembler` needed no change: it uses padded packet length and RIFF/JPEG trimming, not a fixed `32×32` assumption.

---

## 4. What was tried, and what happened

### 4.1 Legacy app path

- The original app path was relay-oriented and too slow for the direct two-phone goal.
- Decision: replace it with direct acoustic and direct optical links while leaving legacy methods present only as references/fallbacks where needed.
- `MainActivity.stopMethod()` is still called from `stopEverything()` to halt any legacy acoustic activity.

### 4.2 Acoustic direct link

Added under `app/src/main/java/com/example/root/ffttest2/acoustic/`.

Design:

- AquaRelay-style CSS/chirp PHY.
- Simplified direct two-node protocol, no relay.
- Fast data mode for normal packets.
- Robust ACK mode for control/feedback.
- Parameters: `WINDOW = 8`, `MAX_ROUNDS = 3`, `ACK_TIMEOUT_MS = 5000`.
- `Constants.work = true` is kept in the acoustic send path.
- Validated runs used receiver-first startup.

Outcome:

- Fast preset: `12/12` packets, complete reconstruction, `74.83 s`.
- Balanced preset: `14/14` packets, complete reconstruction, `~73.9 s`.
- Protocol was not modified when adding the quality selector.

Observed inefficiency, not a failure:

- ACK timeouts can occur after the receiver already has all unique packets.
- Retries then duplicate packets already present.
- This was left unchanged deliberately because changing ACK behavior previously risked breaking the validated transfer.

### 4.3 Optical direct link

Added under `app/src/main/java/com/example/root/ffttest2/optical/`.

Design:

- UFlash-style OOK on the flashlight.
- `35 ms` per slot; this was not lowered below `35 ms`.
- FEC `RATE_SEVEN_EIGHTHS = {1,1,0,1,1,0,0}`.
- CRC16.
- 4B5B RLL.
- Soft Viterbi decoding.
- Fixed optical packet: `119 B` serialized / `952 bits` / `1437 slots` per frame.
- Payload: `108 B`.
- Absolute-time transmitter scheduling.
- Erasure rule: `|v| < 40` samples treated as erasures.
- After a failed parse, optical lock is reset and samples are pruned through `frameEnd`.

Camera settings:

- CameraX `ImageAnalysis` forced to `Surface.ROTATION_90`.
- Resolution forced to `1280×720`.
- Single `YUV_420_888` stream.
- Only `ImageAnalysis` is bound.
- A `500 ms` camera-release delay is kept before optical TX, but runs on the background TX thread so the UI remains responsive.

Outcome:

- Final APK optical validation: `6/6` packets, PDR `100%`, receiver status `IMAGE RECONSTRUCTION COMPLETE!`.
- Erasures remained low: `6,4,8,3,22,14` out of `1437` slots.
- Rolling shutter skew measured: `20573716 ns`.
- Quality for the validated fast run: PSNR `56.03 dB`, global SSIM `1.0000`, local SSIM `0.9986`.
- Wall-clock: `302.27 s`.

### 4.4 Image quality work

Initial failure:

- The receiver image was reported as “very bad, almost blurry”.
- Root cause: fixed `RESIZE_LIMIT = 32` and `JPEG_QUALITY = 10` in `ImagePacketizer`.
- These constants were chosen for the very low channel rate and made every image tiny and heavily compressed.

Options offered:

1. `64px/q60` — sharpest, slowest.
2. `48px/q50` — moderate.
3. `32px/q40` — same size, less compression blur.
4. Add UI quality selector.

User chose option 4.

Outcome:

- Runtime selector added, default `Balanced 48/q50`.
- Build succeeded: `./gradlew :app:assembleDebug --console=plain`.
- APK installed on both devices.
- UI dump confirmed spinner is present and defaulted to `Balanced 48`.
- Receiver-first acoustic retest completed `14/14`.

---

## 5. Failures, issues, and why they were not kept

| Issue | What happened | Why / resolution |
|---|---|---|
| Relay path too slow / not direct | Legacy path did not satisfy direct two-phone transfer | Replaced with direct acoustic and optical implementations |
| Acoustic image blurry | Fixed `32px/q10` made WebP payloads tiny | Added runtime quality presets; default now `48px/q50` |
| Optical flash/camera resource conflict | Camera binding interfered with flashlight access | Unbind all cameras before TX; keep `500 ms` release delay on background thread |
| Optical stream instability | Multiple/unwanted CameraX streams caused alignment/decode problems | Force `1280×720` `YUV_420_888`, rotation `90`, bind only `ImageAnalysis` |
| Weak optical samples causing false bits | Marginal readings corrupted slots | Treat `|v| < 40` as erasures |
| Failed optical parse left stale samples | Could corrupt subsequent frames | Reset optical lock and prune samples through `frameEnd` |
| Optical slot time reduction | Tempting to speed up optical | Rejected; do not go below `35 ms` to preserve validated detection |
| ACK-version cleanup | Attempted during acoustic protocol work | Reverted to validated baseline; success was more important than cleanup |
| ACK timeouts after all packets received | Sender retried packets `8-11` / `1-8` even though receiver had them | Left unchanged; changing ACK behavior risked breaking validated transfer |
| `AudioLink.send()` stop timing concern | Known concern in legacy audio helper | Left unchanged; direct acoustic path uses `FastAcousticLink` |
| Optical quick commands | Short strings were padded into invalid `ImagePacket` frames | Known limitation; they are not decoded as usable commands |
| Header UI change constraint | UI was supposed to stay unchanged | Minimal spinner added only after explicit user approval; bottom controls unmoved |
| Higher quality increases packets | `880 B` image needs `14` acoustic or `9` optical packets | Accepted tradeoff; `Fast 32` remains available |

---

## 6. Validation evidence

### Build and install

```text
BUILD SUCCESSFUL in 13s
```

`adb install -r app/build/outputs/apk/debug/app-debug.apk` succeeded on both devices.

### UI verification

UI hierarchy on both devices showed:

```text
resource-id="com.example.root.ffttest2:id/qualitySpinner"
text="Balanced 48"
content-desc="Image quality"
```

Bottom control bounds were unchanged after adding the spinner.

### Acoustic, current default

Sender log:

```text
12:25:33.455 I/FastAcousticLink: ACOUSTIC TX: 14 packets, fast CSS mode
12:26:01.229 I/FastAcousticLink: ACK timeout for packets 1-8; retry 1
12:26:47.317 I/FastAcousticLink: ACOUSTIC TX complete
```

Receiver log:

```text
12:26:42.217 I/ImageAssembler: All packets received! Assembling full image.
12:26:46.783 I/FastAcousticLink: Acoustic transfer complete: 14/14 packets
```

UI statuses:

```text
Sender:   Acoustic Transmission Complete.
Receiver: Acoustic transfer complete: 14/14 packets
```

### Optical, validated fast baseline

```text
6/6 packets
IMAGE RECONSTRUCTION COMPLETE!
PDR 100%
Erasures: 6,4,8,3,22,14 / 1437
PSNR 56.03 dB
Global SSIM 1.0000
Local SSIM 0.9986
First TX:  02:20:18.641
Last done: 02:25:20.909
Duration:  302.27 s
```

### Resource snapshot from earlier validated acoustic run

- Thermal status: `0`
- Receiver skin / AP: `35.7°C / 34.3°C`
- Sender skin / AP: `34.5°C / 33.2°C`
- Receiver PSS: about `104 MB`
- Sender PSS: about `141 MB`

No new thermal snapshot was taken during the `Balanced` acoustic retest.

---

## 7. Files changed for the quality selector

```text
app/src/main/res/layout/activity_dashboard.xml
app/src/main/res/values/strings.xml
app/src/main/java/com/example/root/ffttest2/DashboardActivity.java
app/src/main/java/com/example/root/ffttest2/transport/ImagePacketizer.java
```

Protocol files were not changed:

```text
app/src/main/java/com/example/root/ffttest2/acoustic/FastAcousticLink.java
app/src/main/java/com/example/root/ffttest2/acoustic/AudioLink.java
app/src/main/java/com/example/root/ffttest2/optical/UflashReceiver.java
app/src/main/java/com/example/root/ffttest2/optical/UflashCodec.java
app/src/main/java/com/example/root/ffttest2/optical/UflashTransmitter.java
app/src/main/java/com/example/root/ffttest2/transport/ImagePacket.java
app/src/main/java/com/example/root/ffttest2/transport/ImageAssembler.java
```

Pre-existing user changes preserved:

```text
.idea/deploymentTargetSelector.xml
build.gradle
gradle/wrapper/gradle-wrapper.properties
```

---

## 8. Practical guidance

- For best acoustic image quality: select `High 64`, then start receiver `LISTEN` first, then sender `IGNITE`.
- For default use: leave `Balanced 48`; this is the current default and completed `14/14` acoustically in `~74 s`.
- To reproduce the original fastest optical timing: select `Fast 32` before optical TX; expect `~302 s` for the selected test image.
- With `Balanced 48`, expect about `~453 s` optical on-air time for the same `880 B` image payload.
- Keep the phones back-to-back with the back cameras/flashes facing each other for optical tests.
- Always start receiver decoding/listening before sender ignition.

---

## 9. Open items

- End-to-end optical timing with `Balanced 48` has not yet been measured; the value above is a calculation from the exact WebP payload size and fixed frame timing.
- `High 64` has not yet been measured end to end.
- ACK retries still duplicate packets after the receiver has all unique packets; intentionally left unchanged to preserve the validated protocol.
- `AudioLink.send()` stop-timing concern remains unresolved but is outside the active direct acoustic path.
