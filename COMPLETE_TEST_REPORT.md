# Complete U-Flash optical-link test report

Date: 2026-11-29  
Branch used for final state: `60FPS_tests`  
Final commit: `4e0720b Document rolling-shutter preview-size experiment` (no push)  
Devices:

- TX: Galaxy A34 `RZCX21Y63KX` (KX)
- RX: Galaxy A34 `RZCX21Y5SBH` (BH)

Objective: implement and hardware-test a rolling-shutter optical physical layer close to the U-Flash
paper while keeping the existing **768-bit payload**, **CRC16**, **4B5B RLL**, and convolutional FEC
frame format. The target was a 180 bps-class link using the phone flashlight and a 30 fps camera.

---

## 0. Executive summary

| Question | Honest answer |
|---|---|
| Best **verified** payload rate | **~19 payload bits/s** using OOK, 35 ms/slot, FEC 7/8 |
| Fastest **configured/transmitted** rate | **500 slots/s**, ~192 payload bps at 2 ms RS-OOK + 1/2 FEC — **never decoded** |
| Was 180 bps-class achieved on hardware? | **No** |
| Reliable slot period on these phones | **35 ms**, just above the 33.3 ms camera frame period |
| Can the app sustain 60 fps on these A34s? | **No** |
| Did Camera2 high-speed work? | **No — it crashed the Samsung HAL** |
| Did Camera1 “60 fps” work? | **No — HAL selected 30 fps; measured callbacks were ~25–32 fps** |
| Did shorter payloads rescue the fast RS mode? | **No — 24-bit `SOS` also failed CRC at 2 ms and 6 ms** |
| Did smaller preview resolutions reduce rolling skew? | **No — they made it worse** |
| Final rolling-shutter status | Implemented and acquired the frame, but **no CRC-valid decode** |

The core limitation is the receiver: one usable rolling-shutter strip per ~33.3 ms frame, with a
sensor readout skew of ~20.6 ms of that period. That leaves 29–37% of fast RS slots erased or
ambiguous, and rate-1/2 FEC cannot repair the resulting periodic erasures.

---

## 1. Constraints kept throughout

These were not changed in order to make the target easier:

- Payload remains **768 bits** by default.
- **CRC16**, **4B5B RLL**, and convolutional FEC remain in the frame.
- No CRC8 replacement.
- Rolling-shutter mode reuses `UflashLink.buildFrame()` / `parseFrameSoft()`.
- Legacy OOK and 4-PPM frame behaviour was kept unchanged where possible.
- Tests were performed on real phones, not only loopback simulation.

---

## 2. Branch/code history

Relevant commit graph:

```text
4e0720b (HEAD -> 60FPS_tests) Document rolling-shutter preview-size experiment
d421a83 Document short-text rolling-shutter test failure
05131ba Implement rolling-shutter RS-OOK physical layer; document failed hardware decode
a9fde84 Validate high-fps RX path for OOK and 4-PPM; fix 768-bit frame decode
4b48a31 Merge branch 'variable-payload-test' into 60FPS_tests
2dc672e (origin/main, main) Add uflash-modem technical guide
5de5b9e (spatial-multiplex-test) Add experimental screen spatial multiplexing (4/8-bar)
ef0173d (variable-payload-test) Test variable-length payloads and short-frame 4-PPM decode
af230f4 (ppm-constraint-test) Document half-time OOK feasibility test results
0aa9327 Document 4-PPM constraint test and loopback result
dd3d34f Use full bit-period sub-slots for 4-PPM experiment
94cbd69 Force rate 1/2 FEC for 4-PPM experiment
6a545c3 Add 4-PPM receive decoding
c327807 (uflash-modem) Decode 980-bit frames at 35ms/slot from 30fps rolling-shutter samples
506b395 Fix rolling-shutter RX phase recovery and full-frame parsing
56c8498 Implement U-Flash modem: RLL+4B5B, convolutional/Viterbi FEC, OOK/4-PPM, rolling-shutter RX
adcb5d0 (probe-testing) UFlash probe app: rolling-shutter feasibility tests (baseline)
```

Build check for the final tree:

```bash
./gradlew :app:assembleDebug --offline --console=plain -q
```

Result: **BUILD SUCCESSFUL**. APK installed on both phones.

---

## 3. What worked

### 3.1 Verified OOK baseline — 980-bit payload

Branch: `uflash-modem @ c327807`  
Config: OOK, 35 ms/slot, FEC 7/8 (fast), PRBS 980-bit payload, Camera2 YUV 1280x720, RX 30 fps.

Frame:

```text
980 payload bits -> 1477 on-air bits, ~51.7 s
```

RX evidence:

```text
tryDecode span=... lockAt=... maxBits=1477 erasures=0
phase refined by 546us erasures=0
RX decoded frame #1 (980 bits, lock=...)
01001111001001110000000101110010...
```

CRC16, RLL, and FEC all passed. This established **35 ms/slot** as the reliable full-length floor.

### 3.2 Verified OOK baseline — 768-bit payload

Branch: `60FPS_tests` after fixes in `a9fde84`  
Config: OOK, 35 ms/slot, FEC 7/8, 768-bit PRBS.

Frame:

```text
768 -> 880 conv -> 912 body -> 1140 RLL -> 1172 on-air bits
TX done in 40988ms
```

RX evidence:

```text
tryDecode span=44120ms lockAt=2783ms maxBits=1182 erasures=0
phase refined by 1093us
decoded 768 bits: 0100111100100111000000010111001000011101000100101101000001011000...
```

This is the best verified full-frame result in the final branch: **768 bits in ~41.0 s ≈ 18.7 payload bps**.

Two defects were fixed to make this work:

1. Phase refinement was gated on `maxBits >= 1477`, a hard-coded 980-bit frame length. A 768-bit
   frame is only 1172 slots, so refinement never ran during transmission. Gate changed to
   `maxBits >= 100` plus a `truncated STOP` guard.
2. STOP detection searched for an 8-confident-LOW run. One noise-high at the frame edge shifted the
   run and corrupted LEN. STOP is now derived from the LEN field, with the old search retained as a
   fallback.

### 3.3 Verified short payloads

Branch: `variable-payload-test @ ef0173d`  
30 fps, 300 us exposure, ISO 100, TX KX -> RX BH.

| Payload | Mod / slot | FEC | On-air | Airtime | Result |
|---|---|---|---:|---:|---|
| `SOS`, 24 bits | OOK 35 ms | 7/8 | 112 slots | 3.92 s | **Decoded**, 0 erasures |
| `SOS`, 24 bits | 4-PPM 35 ms sub-slot | 7/8 | 224 slots | 7.84 s | **Decoded**, lock=925, 0–2 erasures |

Evidence for the successful 4-PPM short run:

```text
TX: 24 payload bits -> 112 on-air bits, ~7.84s @ 14.285714285714286 bps, FEC=7/8 (fast)
TX: 224 slots @ 35ms/slot, est 7840ms (4-PPM)
TX done in 7808ms

PPM preamble lock t=6645307291 score=925
PPM tryDecode span=8754ms bit=35ms lockAt=6616ms symbols=16 erasures=1
RX decoded frame #1 (24 bits, PPM, lock=925)
```

Short payloads reduce airtime but do **not** make faster slots decodable.

### 3.4 Verified 4-PPM full payload on its own branch

Branch: `ppm-constraint-test`  
Config: 4-PPM, 35 ms sub-slot, FEC 7/8, 980-bit PRBS.

```text
TX: 980 payload bits -> 1477 on-air bits, ~103.39s @ 14.2857 bps, FEC=7/8
TX: 2956 slots @ 35ms/slot, est 103460ms (4-PPM)
TX done in 103429ms

PPM preamble lock score=862
PPM tryDecode ... symbols=739 erasures=0
PPM phase refined by 546us erasures=0
RX decoded frame #1 (980 bits, PPM, lock=862)
```

4-PPM was reliable only when each sub-slot was a full 35 ms bit period. It is therefore about **2×
slower than OOK** for the same payload and is not a route to 5–10 s full-embedding transfer.

---

## 4. What was tried and failed

### 4.1 Sub-35 ms OOK on the 30 fps receiver

All tests: KX TX -> BH RX, OOK, PRBS 980-bit payload, Camera2 YUV at 30 fps.

| Slot period | FEC | TX time | Erasures | Failure mode |
|---:|---|---:|---:|---|
| 35 ms | 7/8 | ~51.7 s | 0 | **Success** |
| 30 ms | 7/8 | ~44 s | ~181/1802 ≈ 10% | Frame alignment failure, `len=63395`, CRC mismatch |
| 25 ms | 7/8 | ~37 s | ~470/1881 ≈ 25% | CRC mismatch |
| 17 ms | 7/8 | ~25 s | ~1100/2238 ≈ 49% | CRC / STOP failure |
| 17 ms | 1/2 | ~43 s | ~1227/2500 ≈ 49% | `truncated STOP`; still failed |

Details:

```text
17 ms / 7/8:
TX: 980 payload bits -> 1477 on-air bits, ~25.109s @ 58.8235 bps
tryDecode span=42220ms lockAt=4190ms maxBits=2238 erasures=1100
parse fail: body/LEN/CRC rejected (start=16 stopRun=1469)

17 ms / 1/2:
TX: 980 payload bits -> 2527 on-air bits, ~42.959s @ 58.8235 bps
tryDecode span=70585ms lockAt=13226ms maxBits=2500 erasures=1227
parse fail: truncated STOP

25 ms / 7/8:
TX: 1477 slots @ 25ms/slot, TX done in 36904ms
RX: maxBits=1881 erasures=470, len=54499, CRC mismatch

30 ms / 7/8:
TX: 1477 slots @ 30ms/slot, TX done in 44287ms
RX: maxBits=1802 erasures=181, len=63395, CRC mismatch
```

Why it failed:

- At 30 fps the receiver observes one strip every ~33.3 ms.
- A 30 ms slot aliases against 33.3 ms sampling. Preamble correlation becomes ambiguous and phase
  refinement of ±one bit cannot repair a multi-bit offset.
- 25 ms and 17 ms slots are structurally missed. The erasures are periodic, not random, so FEC sees
  long blackout bursts.
- Lowering FEC to 1/2 did not help: it is slower and still lacks enough observations.

Conclusion: **35 ms is the reliable floor for OOK on this receiver.**

### 4.2 Short payloads at faster slots

From `variable-payload-test`:

| Payload | Config | Erasures | Outcome |
|---|---|---:|---|
| `SOS`, 24 bits | OOK 25 ms, 7/8 | 110 | `truncated STOP` |
| `SOS`, 24 bits | OOK 17 ms, 1/2 | 418 | `truncated STOP` |
| `1`, 8 bits | OOK 25 ms, 7/8 | erasures break markers | fail |

Why it failed: shortening the frame lowers airtime but does not change the camera sampling rate. The
START/LEN/STOP markers still fall into erased slots, so even an 8-bit payload fails.

### 4.3 Camera1 “60 fps” high-speed path

Implemented in `60FPS_tests`:

- `USE_CAMERA1_HIGH_SPEED = true`, `HIGH_SPEED_MIN_FPS = 31`.
- For requested `fps >= 31`, RX uses Camera1 NV21 preview callbacks.
- Four reusable buffers, preview-only `SurfaceTexture` sink, exact FPS-range selection.
- AE/AWB lock after warm-up.
- `SurfaceTexture` timestamps paired with callback buffers.
- `GlFrameReader.kt` gained a `previewOnly` flag because the old GL `glReadPixels` path returned blank
  frames.

Camera1 capability evidence on BH:

```text
[10000,10000] [15000,15000] [15000,20000] [20000,20000] [5000,30000] [30000,30000]
```

At requested 60 fps, HAL selected `[30000,30000]`. Measured callbacks were **~25–32 fps**, not 60.

Nonblank frame samples at 1280x720 proved the camera was seeing light:

```text
lo~35-46, hi~249-255, swing~204-214
```

High-speed OOK results at RX fps 60:

| Bit period | Erasures | Outcome |
|---:|---:|---|
| 17 ms | `1231/2500` (~49%) | parse failed, `no STOP` / `truncated STOP` |
| 35 ms | 48–68 | parse failed, `no STOP` |
| 40 ms | 14–20 | parse failed, `truncated STOP` / CRC rejected |
| 50 ms | 1–2 | parse failed, `no STOP` |

Example at 50 ms:

```text
tryDecode span=60445ms lockAt=2012ms maxBits=1169 erasures=1
tryDecode span=61467ms lockAt=2012ms maxBits=1190 erasures=2
parse fail: no STOP

TX: 768 payload bits -> 1172 on-air bits, ~58.6s @ 20.0 bps, FEC=7/8
TX: 1172 slots @ 50ms/slot, est 58600ms (OOK)
TX done in 58553ms
```

High-speed 4-PPM results at RX fps 60:

| Sub-slot | Erasures | Outcome |
|---:|---:|---|
| 17 ms | 30 -> 153 growing | `body/LEN/CRC rejected`, `stopRun=130` |
| 35 ms | 303 -> 455 growing | `body/LEN/CRC rejected`, `stopRun=1161` |

```text
TX: 2344 slots @ 17ms/slot, est 39848ms (4-PPM), TX done in 39834ms
TX: 2344 slots @ 35ms/slot, est 82040ms (4-PPM), TX done in 82010ms
```

Why it failed:

- The Camera1 path produced nonblank timestamped frames, but the actual callback rate was still ~30 fps.
- NV21 callback/timestamp jitter added timing error relative to the stable Camera2 path.
- At 50 ms erasures dropped to 1–2, yet `no STOP` remained — the failure became alignment/jitter,
  not raw erasure count.
- **No modulation/timing combination on this path decoded a frame.**

### 4.4 Camera2 constrained high-speed path and GL readback

- Camera2 constrained high-speed sizes reported `[30,240]` and `[240,240]` for `640x480` and
  `1280x720`.
- Configuring these sessions **crashed the Samsung camera HAL**.
- The earlier GL `glReadPixels` sink returned blank frames.
- Therefore Camera2 high-speed was abandoned in favour of Camera1 NV21, which at least produced
  usable frames but still only ~30 fps.

### 4.5 Rolling-shutter RS-OOK paper-style physical layer

Implemented in `05131ba`:

- New modulation `MOD_ROLLING = "RS-OOK"` alongside legacy `OOK` and `4-PPM`.
- RX stays on Camera2 YUV at 30 fps to keep real frame timestamps and
  `SENSOR_ROLLING_SHUTTER_SKEW`.
- Rows are mapped to LED slots using `rowNs = skew / height`.
- TX emits one OOK slot per frame bit using the configured 2 ms or 6 ms period.
- Preamble acquisition correlates against the known alternating preamble plus 8 HIGH START bits.
  Strongest marker candidates are kept and CRC chooses between them.
- Soft decisions use the fraction of warm rows in each slot, with a 10–25% dead zone mapped to
  erasures.
- `RsInterleaver` spreads contiguous blackout bursts before RLL. Legacy OOK/4-PPM use
  `interleaved=false`.
- `MainActivity.kt` adds RS-OOK, the 180 bps preset, expected-payload plumbing, and honest UI text.
- Defaults: 6 ms / 1/2 FEC fallback. Button restores 2 ms / 1/2 FEC target.
- All temporary genie-aided diagnostics and forced phase overrides were removed before final commits.

Final production-build hardware results:

| Configuration | On-air bits | Nominal payload rate | Erasures | Result |
|---|---:|---:|---:|---|
| 2 ms, 1/2 FEC, 768-bit PRBS | 1997 | ~192 bps | 913 | No decode, CRC mismatch |
| 6 ms, 1/2 FEC, 768-bit PRBS | 1997 | ~64 bps | 718 | No decode, CRC mismatch |
| 2 / 6 ms, 7/8 FEC tuning runs | 1172 / 1997 | ~192 / ~64 bps | — | No decode |
| 6 ms, 1/2, rows reversed | 1997 | ~64 bps | — | No decode; reverted |
| 24-bit `SOS`, 6 ms, 1/2 | 137 | ~29 bps | 89 | No decode, CRC mismatch |
| 24-bit `SOS`, 2 ms, 1/2 | 137 | ~88 bps | 84 | No decode, CRC mismatch |

Final 2 ms / 1/2 evidence:

```text
TX: 768 payload bits -> 1997 on-air bits, ~3.994s @ 500 slots/s, 192 payload bps, FEC=1/2 (robust), mod=RS-OOK
TX done in 3993ms

preamble lock t=2245500000 score=708
tryDecode span=13818ms lockAt=2244ms maxBits=2500 erasures=913
parse fail: body/LEN/CRC rejected (start=16 stopRun=1989) z=3 badRll=0 body=1572 len=6406 info=768 convLen=1540 crc=aafa/b000
```

Final 6 ms / 1/2 evidence:

```text
TX: 768 payload bits -> 1997 on-air bits, ~11.982s @ 166 slots/s, 64 payload bps, FEC=1/2 (robust), mod=RS-OOK
TX done in 11979ms

preamble lock t=2212500000 score=950
tryDecode span=25116ms lockAt=2209ms maxBits=2500 erasures=718
parse fail: body/LEN/CRC rejected (start=16 stopRun=1989)
```

Short-text control at 6 ms:

```text
TX: 24 payload bits -> 137 on-air bits, ~0.822s @ 166 slots/s, 29 payload bps, FEC=1/2 (robust), mod=RS-OOK
TX done in 819ms

preamble lock t=2014500000 score=1032
tryDecode span=3816ms lockAt=2011ms maxBits=301 erasures=89
parse fail: body/LEN/CRC rejected (start=16 stopRun=129) z=3 badRll=0 body=84 len=208 info=24 convLen=52 crc=1c0b/28
```

Short-text control at 2 ms:

```text
preamble lock t=1847500000 score=659
tryDecode span=2320ms lockAt=1846ms maxBits=237 erasures=84
parse fail: body/LEN/CRC rejected (start=16 stopRun=129)
```

None of these runs emitted `RX decoded frame`, `phase refined`, or `phase selected from marker peak`.
The `stopRun=1989` plus 24 preamble/START bits confirms full frame boundary finding: the receiver
acquired the frame, but the coded body failed.

Why RS-OOK failed:

```text
RS frame n=30 skew=20.573716ms rowNs=28574.605555555554ns slots=11
```

- Sensor reads out for ~20.6 ms of each ~33.3 ms frame.
- At 2 ms/slot, ~6 consecutive slots per frame boundary have no observation.
- At 6 ms/slot, ~29% of slots are still erased after the dead-zone decision.
- Warm-row statistics showed ON/OFF separation (~60% warm rows for ON vs ~0% for OFF), but partial
  stripe edges created ambiguous slots.
- Widening the dead zone improved sign agreement to ~85% but erased ~36% of the stream.
- Rate-1/2 FEC could not absorb that combination of erasures plus soft ambiguity.
- Shortening the payload to 24 bits did not help; the same body decode failure occurred.
- Result: **no CRC-valid decode in RS-OOK mode on hardware.**

### 4.6 Rolling-shutter preview-size experiment

To test whether the skew was caused by the `1280x720` choice, the RS RX was temporarily switched to
smaller Camera2 YUV streams. All ran at ~30 fps:

| YUV stream | `SENSOR_ROLLING_SHUTTER_SKEW` | `rowNs` | Observed rate |
|---|---:|---:|---:|
| `1280x720` production | `20.573716 ms` | `28574.605555555554 ns` | ~30 fps |
| `640x480` temporary | `27.358665 ms` | `56997.21875 ns` | ~30 fps |
| `320x240` temporary | `27.358665 ms` | `113994.4375 ns` | ~30 fps |

Smaller previews were **worse**, not better. The experiment was reverted; production keeps
`1280x720`. This confirms there is no lower-skew rolling-shutter mode obtainable by simply asking
for a smaller preview on these phones.

### 4.7 4-PPM regression in the merged branch

On `60FPS_tests`, the pre-merge `ppm-constraint-test` 35 ms 4-PPM success did **not** reproduce.

```text
PPM preamble lock t=2919994791 score=761
PPM tryDecode span=90819ms bit=35ms symbols=629 erasures=64
PPM parse fail: body/LEN/CRC rejected (start=16 stopRun=100) z=1 body=60 len=20562
PPM tryDecode span=96918ms bit=35ms symbols=672 erasures=112
```

Compared with the pre-merge lock score of 862 and 0 erasures, the merged build had weak preamble
lock and rising erasures. This was logged as an open issue and is separate from the high-speed camera
path.

### 4.8 Spatial multiplexing experiment, for context

Branch: `spatial-multiplex-test @ 5de5b9e` (not merged).  
Instead of faster slots, this attempted 4 or 8 LED bars per 30 fps screen frame.

| Experiment | Data time | Bit match | BER | Erasure rate | Result |
|---|---:|---:|---:|---:|---|
| 4-bar, FEC 7/8 | ~12.3 s + cal | 87.1% | 12.9% | 2.8% | parse fail |
| 4-bar, FEC 7/8, alt run | ~12.3 s + cal | 88.1% | 11.9% | 3.6% | parse fail |
| 8-bar, FEC 1/2, irregular centers | ~10.5 s + cal | 56.9% | 43.1% | 3.3% | parse fail |
| 8-bar, FEC 1/2, equal-spaced fallback | ~10.5 s + cal | 81.8% | 18.2% | 7.1% | parse fail |
| 4-bar phase-gated 30 fps | ~12.3 s | 56.7% | 43.3% | ~6.5% | parse fail |
| High-speed 90 fps GL path | — | 0 usable frames | ~100% | 100% | blank frames |

Closest to the 10 s goal was 8-bar / 1/2 at ~10.5 s data + ~1.07 s calibration, but 18.2% BER is far
beyond what RLL + Viterbi + CRC can repair.

### 4.9 Temporary diagnostics, removed before final build

Genie-aided diagnostics were used only while debugging RS-OOK:

- Used the known default PRBS payload to check whether optical bits existed at the correct phase.
- Found a stable phase ~1.8 s after first RX frame with ~0.69 sign agreement at 1/2 FEC.
- Peak luma and warm-row statistics showed ON/OFF separation, but partial-stripe edges caused
  ambiguous slots.
- Widening the dead zone raised sign agreement to ~85% while erasing ~36% of the stream.
- CRC still failed.
- These diagnostics and a forced phase override were removed from the final production build.

---

## 5. Root-cause analysis

The failures have three separate causes:

1. **Sampling-rate limit.** The RX gets one useful strip per ~33.3 ms. Any slot shorter than about
   33 ms is periodically missed. 30 ms aliases; 25 ms and 17 ms produce 25–49% erasures.

2. **Rolling-shutter readout duty cycle.** The sensor reads out for ~20.6 ms of each ~33.3 ms frame
   at `1280x720`. In rolling-shutter slot mapping this covers most of the frame and leaves long
   contiguous blackout bursts. Smaller previews increased skew to ~27.4 ms.

3. **HAL/camera-path limits.** Camera1 advertises no usable >30 fps YUV preview range; requested 60
   fps falls back to `[30000,30000]` and delivers ~25–32 fps. Camera2 constrained high-speed sessions
   crash this Samsung HAL. The GL readback path produced blank frames. Therefore there is no tested
   API path that supplies enough independent observations per second.

FEC could not compensate because the erasures are **periodic and structural**, not random. RLL
soft-decoding then adds ambiguity at partial stripe edges. CRC rejects the resulting body.

---

## 6. Rates and timing

### Achieved

| Result | Rate |
|---|---:|
| 980-bit OOK in ~51.7 s | ~18.96 payload bps |
| 768-bit OOK in ~41.0 s | ~18.74 payload bps |
| 24-bit OOK in 3.92 s | ~6.1 payload bps |
| 980-bit 4-PPM in ~103.4 s | ~9.47 payload bps |
| 24-bit 4-PPM in 7.84 s | ~3.06 payload bps |

The old log field such as `@ 28.57 bps` at 35 ms is the **slot rate** (`1 / 35 ms`), not payload
throughput. Payload throughput is lower because of preamble, LEN, CRC, RLL, and FEC overhead.

### Nominal but not achieved

| Config | Slot rate | Nominal payload rate | Hardware result |
|---|---:|---:|---|
| RS-OOK 2 ms, 1/2 FEC, 768 bits | 500 slots/s | ~192 bps | No decode |
| RS-OOK 6 ms, 1/2 FEC, 768 bits | 166 slots/s | ~64 bps | No decode |
| RS-OOK 2 ms, 7/8 FEC, 768 bits | 500 slots/s | ~192 bps | No decode |

### 512-bit payload estimate under the verified 35 ms / 7/8 config

Using the same frame builder:

```text
512 payload bits
-> 588 conv bits (7/8 + tail)
-> 620 body bits (LEN 16 + conv 588 + CRC 16)
-> 775 RLL bits after 4B5B
-> 807 on-air slots (preamble 16 + START 8 + RLL 775 + STOP 8)
```

```text
807 × 35 ms = 28.245 s ≈ 28.2 s
Effective payload rate = 512 / 28.245 ≈ 18.1 bps
```

This is an estimate from the verified frame format, not a separately hardware-tested 512-bit run.

---

## 7. Camera API assessment

Measured paths:

| API/path | Result |
|---|---|
| Java Camera2 YUV 30 fps | Works; reliable baseline at 35 ms |
| Java Camera2 constrained high-speed 60/240 fps | Crashes Samsung HAL |
| Java Camera1 NV21 preview at requested 60 fps | HAL gives 30 fps; measured 25–32 fps; no decode |
| GL `glReadPixels` sink | Blank frames |
| Smaller Camera2 YUV sizes | Still 30 fps; higher skew; no benefit |

Not tested, with expectation based on the same HAL:

- **CameraX** wraps Camera2/Camera1; it cannot bypass the HAL cap or avoid the high-speed crash.
- **NDK Camera2** uses the same HAL and stream configurations; it may reduce Java-side overhead but
  cannot create 60 fps or shorten sensor readout.
- **ARCore** uses the same camera stack and does not expose arbitrary slot timing; on this device it
  would inherit the same limits.
- **Samsung Camera SDK** still uses the same HAL; no evidence of a usable sustained 60 fps YUV mode
  on this A34.

Even if a 60 fps callback were forced, a 20–27 ms rolling skew exceeds the 16.7 ms frame interval,
so rows would overlap multiple slot periods and the paper-style row-to-slot mapping would remain
ambiguous.

**Conclusion: sustained 60 fps for this app is not achievable on the tested A34 hardware.**

---

## 8. Current repository state

- Branch: `60FPS_tests`
- HEAD: latest commit on `60FPS_tests` (see `git log -1`)
- Working tree: clean
- Push: none performed
- Final APK installed on both KX and BH
- Production RS size: `1280x720`
- Production defaults: 6 ms / 1/2 FEC fallback; 2 ms / 1/2 target via preset button
- UI explicitly states that 180 bps has no verified hardware decode
- Offline/underwater session logging added: persistent file log, wake lock, arm/disarm, public
  `Documents/UFlashLogs` export, fatal-exception capture, 2 s heartbeat
- Persisted link metrics added: `LINK_METRIC` once per second with BER against the configured
  reference, attempt-based PER, optical SNR estimate, erasure rate, luma/noise, skew/row timing,
  lock score, and last decode failure; `RX_BER` at each CRC-valid decode

Final commits:

```text
Add offline/underwater session logging and controls
Add consolidated U-Flash test report
Document rolling-shutter preview-size experiment
Document short-text rolling-shutter test failure
Implement rolling-shutter RS-OOK physical layer; document failed hardware decode
```

---

## 9. Reproduction recipe

1. Build:

   ```bash
   ./gradlew :app:assembleDebug --offline --console=plain -q
   ```

2. Install on both phones:

   ```bash
   adb -s RZCX21Y63KX install -r app/build/outputs/apk/debug/app-debug.apk
   adb -s RZCX21Y5SBH install -r app/build/outputs/apk/debug/app-debug.apk
   ```

3. For the verified baseline, set both phones to `OOK`, `35` ms, `7/8 (fast)`, RX fps `30`, and
   `Random 768-bit (PRBS)`.
4. Press `RX start` on BH, then `TX: Send embedding` on KX.
5. Capture logs:

   ```bash
   adb -s RZCX21Y5SBH logcat -d -s UF_RX
   ```

6. For the RS experiment, select `RS-OOK`, use `2` ms or `6` ms, `1/2 (robust)`, and RX fps `30`.
   Expect preamble lock but CRC failure.

---

## 10. Evidence index

Repository documents:

- `60FPS_TEST_RESULTS.md` — rolling-shutter implementation, final RS failures, high-fps path, camera
  evidence, preview-size experiment
- `HALF_TIME_OOK_TEST.md` — 17/25/30 ms OOK failures
- `VARIABLE_PAYLOAD_TEST.md` — short payload results, 4-PPM short decode
- `PPM_CONSTRAINT_TEST.md` — 35 ms 4-PPM full-payload success on its own branch
- `UFLASH_MODEM_BRANCH_GUIDE.md` — verified 980-bit OOK baseline, error-rate table, spatial
  multiplexing context
- `UNDERWATER_120HZ_ROOT.md` — offline/underwater logging, 120 Hz feasibility, and rooting analysis
- `COMPLETE_TEST_REPORT.md` — this consolidated report

Raw logs in `/tmp/opencode/`:

```text
final_2ms_half_rx.txt
final_2ms_half_rx2.txt
final_6ms_half_rx.txt
short_text_2ms_rx.txt
short_text_6ms_rx.txt
rx_camera_dump.txt
RZCX21Y63KX_final_log.txt
RZCX21Y5SBH_final_log.txt
35ms_test.txt
ook17_half_log.txt
ppm_raw_chunks.txt
rx_60.txt
tx_60.txt
rx_words.txt
tx_frame.txt
```

---

## 11. Bottom line

The app can reliably move **about 19 payload bits/s** with OOK at 35 ms on these phones. The paper-style
rolling-shutter receiver was implemented and locks the preamble, but never turns the observed optical
bits into a CRC-valid 768-bit or even 24-bit frame. The 180 bps-class preset is a nominal transmit
configuration only. Closing the gap would require a sensor with shorter rolling skew, a genuinely
faster camera path, a stronger code, or a much cleaner parallel/spatial channel — not a smaller
payload or another SDK wrapper.
