# 60FPS_tests — high-fps and rolling-shutter RX validation

Branch: `60FPS_tests` (from `main @ 2dc672e`, merged `variable-payload-test @ ef0173d`).

Devices: TX `RZCX21Y63KX` (KX), RX `RZCX21Y5SBH` (BH), both SM-A346E.
Payload: 768-bit PRBS, CRC16 + 4B5B RLL + convolutional FEC (`7/8 (fast)` for the earlier baseline, `1/2 (robust)` for the rolling-shutter tests).
Frame size (earlier 7/8 OOK baseline): `768 -> 880 conv -> 912 body -> 1140 RLL -> 1172 on-air bits`.

## Rolling-shutter RS-OOK (paper-style physical layer)

### Result

**No CRC-valid 768-bit frame was decoded on hardware.** The rolling-shutter physical layer is
implemented and the optical bits are present in the camera data, but neither the 180 bps-class
preset nor the slower fallback closed the link. This is a hardware test failure, not a passing
result: **do not claim 180 bps-class transmission on these A34 devices.**

| Configuration | Slot rate | FEC | On-air bits | Payload rate | Hardware outcome |
|---|---:|---|---:|---:|---|
| Target preset | 2 ms | 1/2 | 1997 | ~192 payload bps | No decode; ~37% erasures; CRC mismatch |
| Fallback test | 6 ms | 1/2 | 1997 | ~64 payload bps | No decode; ~29% erasures; CRC mismatch |
| Earlier tuning runs | 2 / 6 ms | 7/8 | 1172 / 1997 | ~192 / ~64 bps | No decode |
| Row direction reversed | 6 ms | 1/2 | 1997 | ~64 bps | No decode; reverted to `RS_ROWS_REVERSED=false` |
| Short text `SOS` (24 bits) | 6 ms | 1/2 | 137 | ~29 payload bps | No decode; CRC mismatch |
| Short text `SOS` (24 bits) | 2 ms | 1/2 | 137 | ~88 payload bps | No decode; CRC mismatch |

The 768-bit payload, CRC16, 4B5B RLL and convolutional FEC were kept unchanged. The rolling mode
adds an RS-only block interleaver so the camera's readout dead time is spread across the codeword.

### What was implemented

- `UflashRx.kt`: new `MOD_ROLLING = "RS-OOK"`. RX stays on Camera2 YUV at 30 fps so the real
  `android.sensor.rollingShutterSkew` timestamp and frame timestamps are available. Rows are
  mapped to LED slots with `rowNs = skew / height` and binned into one observation per slot.
- `UflashTx.kt`: the existing absolute-time flashlight driver emits one OOK slot per frame bit;
  RS-OOK uses the slot period configured in the UI (2 ms target, 6 ms fallback).
- `UflashRx.kt`: preamble acquisition correlates against the known alternating preamble plus the
  8 HIGH START bits, keeps the strongest marker candidates, and lets CRC choose among them.
- RS soft decisions use the fraction of "warm" rows in each slot (rows brighter than 15% of frame
  swing), with a 10–25% dead zone mapped to erasures. This was substantially cleaner than peak
  luma, which was dominated by partial stripe edges.
- `UflashCodec.kt`: `RsInterleaver` spreads contiguous camera blackout bursts before 4B5B/RLL;
  legacy OOK/4-PPM pass `interleaved=false`, so their frame format and behaviour are unchanged.
- `MainActivity.kt`: RS-OOK modulation option, target preset, expected-payload-length plumbing,
  and payload-bps TX logging. Defaults are the 6 ms/1/2 fallback; the target button restores
  2 ms/1/2. UI text explicitly says the 180 bps target has no verified hardware decode.
- All temporary genie-aided diagnostics and the forced phase override were removed from the final
  build. They were used only while debugging and are not part of the receiver.

### Camera/hardware evidence

The RX reports the same rolling-shutter geometry on every frame:

```text
RS frame n=30 skew=20.573716ms rowNs=28574.605555555554ns slots=11
```

The sensor reads out for ~20.6 ms of each ~33.3 ms frame. At 2 ms/slot this leaves about 6
consecutive slots with no observation at each frame boundary; at 6 ms/slot still ~29% of slots are
erasures after the soft-decision dead zone. Capability report confirms all useful YUV sizes cap at
~30 fps; Camera2 constrained high-speed sizes (`640x480`, `1280x720`, `[30,240]`, `[240,240]`)
crash this Samsung HAL, and the Camera1 NV21 path delivered only ~25–32 fps. There is no usable
API path to more frames per second on these devices, so the paper's rate has to come from sampling
many slots inside one rolling-shutter frame — which this sensor's readout duty cycle prevents.

### Final production-build tests

2 ms / 1/2 FEC target (RX start first, then TX preset + send):

```text
TX: 768 payload bits -> 1997 on-air bits, ~3.994s @ 500 slots/s, 192 payload bps, FEC=1/2 (robust), mod=RS-OOK
TX: 1997 slots @ 2ms/slot, est 3994ms (RS-OOK)
TX done in 3993ms

preamble lock t=2245500000 score=708
tryDecode span=13818ms lockAt=2244ms maxBits=2500 erasures=913
parse fail: body/LEN/CRC rejected (start=16 stopRun=1989) z=3 badRll=0 body=1572 len=6406 info=768 convLen=1540 crc=aafa/b000
```

6 ms / 1/2 FEC fallback (defaults, no preset tap):

```text
TX: 768 payload bits -> 1997 on-air bits, ~11.982s @ 166 slots/s, 64 payload bps, FEC=1/2 (robust), mod=RS-OOK
TX: 1997 slots @ 6ms/slot, est 11982ms (RS-OOK)
TX done in 11979ms

preamble lock t=2212500000 score=950
tryDecode span=25116ms lockAt=2209ms maxBits=2500 erasures=718
parse fail: body/LEN/CRC rejected (start=16 stopRun=1989)
```

Short text control, `SOS` = 24 payload bits → 137 on-air slots:

```text
TX: 24 payload bits -> 137 on-air bits, ~0.822s @ 166 slots/s, 29 payload bps, FEC=1/2 (robust), mod=RS-OOK
TX done in 819ms

preamble lock t=2014500000 score=1032
tryDecode span=3816ms lockAt=2011ms maxBits=301 erasures=89
parse fail: body/LEN/CRC rejected (start=16 stopRun=129) z=3 badRll=0 body=84 len=208 info=24 convLen=52 crc=1c0b/28

# same text at 2 ms/slot
preamble lock t=1847500000 score=659
tryDecode span=2320ms lockAt=1846ms maxBits=237 erasures=84
parse fail: body/LEN/CRC rejected (start=16 stopRun=129)
```

None of these runs emitted `RX decoded frame`, `phase refined`, or `phase selected from marker peak`.
The `stopRun=1989` plus 24 preamble/START bits confirms the receiver found the full 1997-slot
frame boundary; the failure is in the coded body, not a truncated capture.

### Why it fails (diagnosis, not production behaviour)

A temporary genie-aided search used the known default PRBS payload only to check whether the
optical signal existed at the correct phase. It found a stable phase ~1.8 s after the first RX frame
with ~0.69 sign agreement on observed slots at 1/2 FEC, but still failed CRC. Peak luma and warm-row
statistics showed ON/OFF separation (~60% warm rows for ON vs ~0% for OFF) but partial-stripe edges
created ambiguous slots; widening the dead zone raised sign agreement to ~85% while erasing ~36% of
the stream. Rate-1/2 FEC could not absorb that combination. This diagnostic was removed before the
final tests above.

### Honest status

- Implemented: complete paper-style rolling-shutter OOK TX/RX, real sensor timestamps, interleaver,
  acquisition, soft decisions, and unchanged 768-bit CRC/RLL/FEC framing.
- Verified: APK builds, installs, acquires the preamble, observes the full frame, and produces the
  correct frame length.
- **Not verified:** decoding. Neither the 768-bit PRBS nor a 24-bit `SOS` text payload has passed
  CRC on hardware in RS-OOK mode. Short payloads therefore do **not** rescue this implementation.
- A 10 s transmission of 768 payload bits would require ~5 ms/slot with 1/2 FEC, or ~8.5 ms/slot
  with 7/8 FEC. Both land in the same failing regime on these phones; the tested 6 ms/1/2 run took
  ~12 s and still failed.
- To close this link would need a sensor with shorter rolling skew (or real >30 fps delivery), a
  stronger/lower-rate code, or better optical/signal processing — not merely a smaller payload.
  None of those changes were used here because the task required keeping the existing 768-bit
  CRC/RLL/FEC format.

## Earlier high-fps path conclusion

| Path | Modulation | Timing | Result |
|---|---|---|---|
| High-speed (Camera1 NV21, RX fps 60) | OOK | 17 / 35 / 40 / 50 ms | **No successful transmission** |
| High-speed (Camera1 NV21, RX fps 60) | 4-PPM | 17 / 35 ms sub-slot | **No successful transmission** |
| Verified baseline (Camera2 YUV, RX fps 30) | OOK | 35 ms | **Success — decoded 768 bits** |
| Verified baseline (Camera2 YUV, RX fps 30) | 4-PPM | 35 ms sub-slot | Failed in this merged build (see open issue) |

The high-fps path was implemented and produces **nonblank, timestamped frames**, but the hardware
cannot actually run above 30 fps, and the extra timing error from the NV21 callback path prevents
a valid frame from being decoded at any tested bit period. Increasing the bit period to 50 ms
reduces erasures to 1–2 but still cannot recover the frame.

## What was implemented

- `UflashRx.kt`: `USE_CAMERA1_HIGH_SPEED = true`, `HIGH_SPEED_MIN_FPS = 31`. For `fps >= 31` the
  RX uses Camera1 NV21 preview callbacks with four reusable buffers, a preview-only
  `SurfaceTexture` sink, exact FPS-range selection, AE/AWB lock after warm-up, and
  `SurfaceTexture` frame timestamps paired with each callback buffer.
- `GlFrameReader.kt`: `previewOnly` flag so the `SurfaceTexture` is a camera sink only (the old
  GL `glReadPixels` path returned blank frames and Camera2 constrained high-speed sessions crash
  this Samsung HAL).
- `MainActivity.kt`: 768-bit default payload, 17 ms default bit period, 60 fps RX default.

### Camera capability evidence

Camera1 supported preview FPS ranges (BH, logcat `UF_RX`):

```text
[10000,10000] [15000,15000] [15000,20000] [20000,20000] [5000,30000] [30000,30000]
```

At a requested 60 fps the HAL selects `[30000,30000]`; measured callbacks are ~25–32 fps.
Nonblank frame samples at 1280x720: `lo~35-46`, `hi~249-255`, `swing~204-214`.
There is **no usable 60/120 fps mode** on this device through either Camera1 preview or Camera2
high-speed capture (the latter crashes the HAL).

### Rolling-shutter stream-size experiment

To check whether the readout skew is an artifact of the chosen preview resolution, the RS-OOK RX
was temporarily switched from `1280x720` to smaller Camera2 YUV streams. All of these ran at the
same ~30 fps, but the smaller streams were **worse**, not better:

| YUV stream | `SENSOR_ROLLING_SHUTTER_SKEW` | `rowNs` | Observed rate |
|---|---:|---:|---:|
| `1280x720` (production) | `20.573716 ms` | `28574.605555555554 ns` | ~30 fps |
| `640x480` (temporary) | `27.358665 ms` | `56997.21875 ns` | ~30 fps |
| `320x240` (temporary) | `27.358665 ms` | `113994.4375 ns` | ~30 fps |

The experiment was reverted; the production RS-OOK RX keeps `1280x720`. This also means the cameras
used here do not expose a lower-skew rolling-shutter mode by simply requesting a smaller preview.

## Test results

### High-speed path — OOK (RX fps 60)

| Bit period | Erasures | Outcome |
|---|---|---|
| 17 ms | `1231/2500` (~49%) | parse failed, `no STOP` / `truncated STOP` |
| 35 ms | 48–68 | parse failed, `no STOP` |
| 40 ms | 14–20 | parse failed, `truncated STOP` / CRC rejected |
| 50 ms | 1–2 | parse failed, `no STOP` |

Example (`50 ms`):

```text
tryDecode span=60445ms lockAt=2012ms maxBits=1169 erasures=1
tryDecode span=61467ms lockAt=2012ms maxBits=1190 erasures=2
parse fail: no STOP
```

TX confirmed a complete transmission:

```text
TX: 768 payload bits -> 1172 on-air bits, ~58.6s @ 20.0 bps, FEC=7/8 (fast)
TX: 1172 slots @ 50ms/slot, est 58600ms (OOK)
TX done in 58553ms
```

### High-speed path — 4-PPM (RX fps 60)

| Sub-slot | Erasures | Outcome |
|---|---|---|
| 17 ms | 30 -> 153 (growing) | `body/LEN/CRC rejected`, `stopRun=130` |
| 35 ms | 303 -> 455 (growing) | `body/LEN/CRC rejected`, `stopRun=1161` |

TX: `2344 slots @ 17ms/slot, est 39848ms (4-PPM)`, `TX done in 39834ms`.
TX: `2344 slots @ 35ms/slot, est 82040ms (4-PPM)`, `TX done in 82010ms`.

### Baseline path — OOK 35 ms (RX fps 30)

After the fixes below, this succeeds:

```text
tryDecode span=44120ms lockAt=2783ms maxBits=1182 erasures=0
phase refined by 1093us
decoded 768 bits: 0100111100100111000000010111001000011101000100101101000001011000...
```

TX: `TX done in 40988ms` (1172 slots @ 35 ms).

### Baseline path — 4-PPM 35 ms (RX fps 30)

Still failed in this merged build. Preamble lock was weak (`score=761`, versus `862` in the
pre-merge `PPM_CONSTRAINT_TEST.md` run) and erasures grew from 64 to 112 as the frame progressed:

```text
PPM preamble lock t=2919994791 score=761
PPM tryDecode span=90819ms bit=35ms symbols=629 erasures=64
PPM parse fail: body/LEN/CRC rejected (start=16 stopRun=100) z=1 body=60 len=20562
PPM tryDecode span=96918ms bit=35ms symbols=672 erasures=112
```

## Fixes applied during validation

Two real defects were found and fixed; both affected the 768-bit variable-length path:

1. `UflashRx.kt` — phase refinement was gated on `maxBits >= 1477`, a hard-coded 980-bit frame
   length. A 768-bit frame is only 1172 slots, so refinement never ran while the frame was being
   transmitted. The gate is now `maxBits >= 100` plus a `truncated STOP` guard.
2. `UflashCodec.kt` — `parseFrameSoft()` searched for an 8-confident-LOW run to find STOP. A single
   noise-high at the frame edge shifted the run by many slots and corrupted LEN. STOP is now
   derived from the LEN field at the head of the RLL body, with the old search kept as a fallback.

These fixes make the 768-bit OOK baseline decode reliably, but do **not** make the high-speed RX
path or the merged 4-PPM receiver work.

## Reproduction

1. Install the APK from this branch on both phones and grant camera permission.
2. Set both to `Random 768-bit (PRBS)`, `7/8 (fast)`, matching modulation and bit period.
3. Set RX fps to `60` for the high-speed path or `30` for the baseline path.
4. Press `RX start` on BH, then `TX: Send embedding` on KX.
5. Capture RX events with `adb -s RZCX21Y5SBH logcat -d -s UF_RX` and read the decoded indicator
   from the BH UI.

## Open issue

The pre-merge `ppm-constraint-test` branch decoded a 980-bit PPM frame with 0 erasures at 35 ms
sub-slots. The same timing on this merged branch produces a weak preamble lock and rising
erasures. The PPM soft-slot receiver needs a separate investigation; it is not caused by the
high-speed camera path.
