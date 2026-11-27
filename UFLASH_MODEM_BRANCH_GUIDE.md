# UFlash modem — `uflash-modem` branch guide

Branch: `uflash-modem`  
HEAD: `c327807 Decode 980-bit frames at 35ms/slot from 30fps rolling-shutter samples`  
Build checked: `./gradlew :app:assembleDebug --offline --console=plain` → **BUILD SUCCESSFUL**

This document explains the reliable baseline implementation and the error rates measured while trying to shorten transmission to about 10 seconds.

---

## Short answer on reliability

**Yes: 35 ms/slot OOK with FEC 7/8 is the reliable configuration for the full 980-bit embedding in this branch.** In our full-length tests it produced **0 erasures**, passed preamble lock, and decoded all **980 bits**. It is the only full-payload configuration we treated as a working baseline.

More carefully: this is an empirical result on the tested phones, not a mathematical guarantee for every environment. Keep the phones still, use the settings below, and point the TX flashlight directly at the RX rear camera.

---

## 1. What this branch does

- Transmits a **980-bit payload** using the phone flashlight.
- Reliable configuration: **OOK, 35 ms/slot, FEC 7/8 (fast)**.
- Full on-air frame is **1477 slots/bits**, taking **~51.7 s**.
- RX uses the rolling shutter as a slow ADC: **one observation per camera frame at 30 fps**.
- CRC16, 4B5B RLL, convolutional FEC, and soft-decision Viterbi are all intact.

### Branch-specific limits

- **RX decoding is OOK only.** The UI has a `4-PPM` TX option, but this branch has no `tryDecodePpm` in `UflashRx.kt`. 4-PPM RX was added in a later commit.
- Payload length is hard-coded: `EXPECTED_PAYLOAD_BITS = 980`. Text/hex payloads are padded or truncated to 980 bits.
- The UI default bit period is `6 ms`; that is **not** the reliable setting. Set it to `35`.
- The high-speed camera path exists but is disabled: `USE_HIGH_SPEED = false`.

---

## 2. File map

| File | Role |
|---|---|
| `UflashCodec.kt` | Pure-Kotlin codec: FEC, puncturing, Viterbi, 4B5B RLL, CRC16, frame build/parse, PRBS |
| `UflashTx.kt` | Flashlight driver with absolute slot timing; OOK and TX-side 4-PPM mapping |
| `UflashRx.kt` | Camera2 capture, luma profiling, preamble lock, soft slot extraction, decode thread |
| `MainActivity.kt` | UI, payload generation, configuration, TX/RX buttons, BER display |
| `CapabilityReport.kt` | Hardware capability probing |
| `RxAnalyzer.kt`, `TorchTx.kt` | Earlier probe utilities; not part of the reliable modem path |
| `GlFrameReader.kt` | GL readback helper for the disabled high-speed path |

---

## 3. Frame construction

`UflashLink.buildFrame(payload, puncturing)` produces:

```text
PREAMBLE | START | RLL(LEN | PUNCTURED_CONV | CRC16) | STOP
```

Constants:

```text
PREAMBLE_BITS = 16   alternating 1010...
START_BITS    = 8    eight 1s
LEN_BITS      = 16
CRC_BITS      = 16
STOP_BITS     = 8    eight 0s
```

RLL is 4B5B (100BASE-TX style). It limits runs to at most 4 ones and at most 3 zeros, so the 8-bit START/STOP markers cannot appear inside the body.

For the verified 980-bit / FEC 7/8 case:

```text
payload                 980 bits
conv raw                (980 + 2) * 2 = 1964 bits
punctured conv          1123 bits   (7/8 pattern 1,1,0,1,1,0,0)
body before RLL         16 + 1123 + 16 = 1155 bits
padded body             1156 bits
after 4B5B              1156 * 5 / 4 = 1445 bits
full frame              16 + 8 + 1445 + 8 = 1477 bits
```

FEC options map to puncture patterns in `ConvCodec`:

```text
1/2  = [1,1]
2/3  = [1,1,1,0]
3/4  = [1,1,0]
7/8  = [1,1,0,1,1,0,0]
```

---

## 4. TX path, step by step

1. `MainActivity.send()` reads payload mode, FEC, modulation, and bit period.
2. It generates payload bits with `payloadBits()`.
3. It builds the full frame with `UflashLink.buildFrame()`.
4. It starts a background thread and calls `UflashTx.transmit(frame, bitPeriodMs, modulation, progress)`.
5. `UflashTx.transmit()`:
   - finds the back camera with flash;
   - sets thread priority to `THREAD_PRIORITY_URGENT_AUDIO`;
   - for OOK, maps one torch slot per frame bit;
   - uses absolute target times:

     ```kotlin
     sleepUntil(startNs + i * slotMs * 1_000_000L)
     ```

     so timing error does not accumulate;
   - starts 100 ms after the button press;
   - forces the torch OFF in `finally`.

Expected TX log:

```text
TX: 980 payload bits -> 1477 on-air bits, ~51.695s @ 28.571... bps, FEC=7/8 (fast)
TX: 1477 slots @ 35ms/slot, est 51695ms (OOK)
TX done in ~51600ms
```

---

## 5. RX path, step by step

### 5.1 Camera setup

`UflashRx.start()` receives:

```kotlin
cameraId, exposureUs, iso, fps, bitPeriodMs, puncturing, onDecoded
```

Reliable settings:

```text
camera:     back camera without flash
exposure:   300 us
ISO:        100
fps:        30
bit period: 35 ms
FEC:        7/8
modulation: OOK
```

Camera2 uses a `YUV_420_888` `ImageReader`, manual sensor control, manual focus, fixed frame duration, noise reduction OFF, edge enhancement OFF, and flash OFF.

### 5.2 Row profiling

For each frame, `rowProfile()`:

1. sums luma over every 4th row across all columns;
2. finds the brightest column window, at least 16 columns wide or `w/8`;
3. averages that narrow window per sensor row;
4. returns one luma value per sensor row.

This avoids smearing the LED spot across the whole image.

### 5.3 One observation per camera frame

The key insight in this branch:

- the LED spot covers roughly **58 rows**;
- those rows are read out in roughly **1.7 ms** of the rolling shutter skew;
- they are many measurements of essentially the same instant, not many bit periods.

So `analyzeProfile()`:

1. computes `lo` and `hi` from the current profile;
2. updates the threshold only when `hi >= 60`:

   ```text
   threshold = lo + 0.55 * swing + ambientOffset
   swing = hi - lo
   ```

3. finds the bright-strip center row;
4. creates one `RowSample(t, luma)`:

   ```text
   t = frameStart + centerRow * rowNs
   rowNs = SENSOR_ROLLING_SHUTTER_SKEW / height, or fpsNs / height as fallback
   ```

5. keeps up to 20,000 samples.

### 5.4 Decode scheduling

Every 1000 ms, if enough samples and swing exist, decoding runs on a separate `HandlerThread` so the camera callback is never blocked.

### 5.5 Preamble lock

`tryDecode()`:

1. uses the known first `PREAMBLE_BITS + START_BITS = 24` bits;
2. expects alternating bits for the first 16, then high for START;
3. correlates each candidate phase against actual sample timestamps;
4. uses a coarse step of `max(0.5 ms, bp/4)` and a fine step of `max(10 us, bp/512)`;
5. requires `bestScore >= 600`;
6. locks only once, because the PRBS payload can create false correlations in the tail.

Example:

```text
preamble lock t=... score=862
```

### 5.6 Soft slot extraction

For slot `k`:

```text
slot time = [t0 + k*bp, t0 + (k+1)*bp)
```

`softForSlot()` finds the first sample in that interval and converts luma to a soft value in `[-127, 127]`.

- No sample in the slot → `0` erasure.
- Samples near slot boundaries are attenuated to reduce hard errors from timestamp jitter.

### 5.7 Framing and parsing

The locked preamble fixes the layout, so START/STOP are not searched from soft runs.

For 980-bit payload:

```text
knownStart = 16
knownStop  = 16 + 8 + lineLen
```

`UflashLink.parseFrameSoft()`:

1. extracts body soft bits;
2. runs `Rll4b5b.decodeSoft()`;
3. reads LEN;
4. computes expected punctured-convolutional length;
5. Viterbi-decodes soft convolutional bits;
6. re-encodes the recovered payload;
7. accepts only if the recomputed CRC16 matches the stored CRC.

### 5.8 Phase refinement

If the first parse fails and enough bits exist:

- search phase offsets up to half a bit around the locked phase;
- step size `max(50 us, bp/64)`;
- let CRC pick the correct phase.

Example:

```text
phase refined by 546us erasures=0
```

### 5.9 Success

```text
RX decoded frame #1 (980 bits, lock=862)
```

The UI shows the decoded bits. If TX and RX were on the same app instance, it also compares against `lastSent` and reports BER.

---

## 6. Reproduction recipe

1. Build:

   ```bash
   ./gradlew :app:assembleDebug --offline --console=plain
   ```

2. Install on both phones:

   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   adb shell pm grant com.uflash.probe android.permission.CAMERA
   ```

3. Physical setup:
   - TX phone: KX `RZCX21Y63KX`
   - RX phone: BH `RZCX21Y5SBH`
   - point the TX flashlight at the RX rear camera;
   - keep both phones still.

4. On both phones set:

   ```text
   Payload:    Random 980-bit (PRBS)
   FEC:        7/8 (fast)
   Modulation: OOK
   Bit period: 35
   Exposure:   300
   ISO:        100
   fps:        30
   ```

5. Start **RX first**, then **TX**.

6. Expected:
   - TX: 1477 slots, ~51.7 s;
   - RX: `preamble lock`, `tryDecode ... erasures=0`, `RX decoded frame #1 (980 bits)`;
   - decoded 980 bits match the PRBS source.

For detailed RX diagnostics:

```bash
adb -s RZCX21Y5SBH logcat -s UF_RX
```

`log()` writes to the app UI buffer; `Log.d("UF_RX", ...)` goes to logcat.

---

# Error rates from the attempts to reach ~10 seconds

## A. OOK slot-rate reduction

To fit 1477 slots into 10 s, the slot time would need to be about **6.8 ms**. The receiver samples at only 30 fps (~33.3 ms/frame), so shorter slots become erasures.

Measured erasure rates:

| Slot time | TX time | Erasures | Outcome |
|---:|---:|---:|---|
| 35 ms | ~51.7 s | **0** | Decoded reliably |
| 30 ms | ~44 s | ~181/1802 ≈ **10%** | Frame alignment failure; `len=63395`; CRC mismatch |
| 25 ms | ~37 s | ~470/1881 ≈ **25%** | CRC mismatch |
| 17 ms, FEC 7/8 | ~25 s | ~1100/2238 ≈ **49%** | CRC/STOP failure |
| 17 ms, FEC 1/2 | ~43 s | ~1227/2500 ≈ **49%** | `truncated STOP`; still fails |

Short-payload versions also failed:

| Payload | Config | Erasures | Outcome |
|---|---|---:|---|
| `SOS`, 24 bits | OOK 25 ms, 7/8 | 110 | `truncated STOP` |
| `SOS`, 24 bits | OOK 17 ms, 1/2 | 418 | `truncated STOP` |
| `1`, 8 bits | OOK 25 ms, 7/8 | erasures break markers | fail |

Lowering FEC to 1/2 does not help: the erasures are periodic and structural.

---

## B. 4-PPM

Only TX-side PPM exists on this branch. Later branches added RX PPM.

| Config | Erasures | Time | Outcome |
|---|---:|---:|---|
| 4-PPM 17 ms sub-slots | ~24% | ~50 s | CRC failure even with FEC 1/2 |
| 4-PPM 35 ms sub-slots | 0 | ~103.4 s | Decoded 980 bits reliably |
| `SOS` at 4-PPM 35 ms | 0–2 | ~7.8 s | Decoded short payload |

4-PPM is reliable only when each sub-slot is a full 35 ms bit period, which makes it **2× slower than OOK** for full payloads.

---

## C. Spatial multiplexing — later branch, for context

Not in `uflash-modem`; this was on `spatial-multiplex-test`. It sent 4 or 8 bits per 30 fps screen frame.

Bit error rate below is computed from captured TX words vs RX words, excluding erasures. Erasure rate is listed separately.

| Experiment | Data time | Bit match | BER | Erasure rate | Result |
|---|---:|---:|---:|---:|---|
| 4-bar, FEC 7/8 | ~12.3 s + cal | 87.1% | **12.9%** | 2.8% | parse fail |
| 4-bar, FEC 7/8, alt run | ~12.3 s + cal | 88.1% | **11.9%** | 3.6% | parse fail |
| 8-bar, FEC 1/2, irregular centers | ~10.5 s + cal | 56.9% | **43.1%** | 3.3% | parse fail |
| 8-bar, FEC 1/2, equal-spaced fallback | ~10.5 s + cal | 81.8% | **18.2%** | 7.1% | parse fail |
| 4-bar phase-gated 30 fps | ~12.3 s | 56.7% | **43.3%** | ~6.5% | parse fail |
| High-speed 90 fps GL path | — | 0 usable frames | effectively **100% erasure** | 100% | blank frames |

The 8-bar/1/2 case was closest to the time target: 316 words at 30 fps ≈ 10.5 s data plus ~1.07 s calibration. But an 18% BER is far above what the RLL + Viterbi + CRC chain can repair.

---

## Bottom line

- **Reliable link on this branch:** OOK, 35 ms/slot, 7/8 FEC, 980-bit PRBS, ~51.7 s, 0 erasures.
- **Fast OOK fails:** 17–30 ms slots give 10–49% erasures and break START/LEN/CRC.
- **Fast 4-PPM fails:** 17 ms sub-slots give ~24% erasures; making it reliable requires 35 ms sub-slots and ~103 s.
- **Fast spatial multiplexing was closest to 10 s** but still failed with 12–18% BER in the best cases.
- To reach 5–10 s for 980 bits you need either a much faster RX path than 30 fps or a spatial/parallel channel with a much lower BER than was achieved here.
