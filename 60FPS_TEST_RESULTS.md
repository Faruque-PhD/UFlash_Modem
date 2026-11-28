# 60FPS_tests — high-fps RX path validation

Branch: `60FPS_tests` (from `main @ 2dc672e`, merged `variable-payload-test @ ef0173d`).

Devices: TX `RZCX21Y63KX` (KX), RX `RZCX21Y5SBH` (BH), both SM-A346E.
Payload: 768-bit PRBS, CRC16 + 4B5B RLL + convolutional FEC `7/8 (fast)`.
Frame size: `768 -> 880 conv -> 912 body -> 1140 RLL -> 1172 on-air bits`.

## Conclusion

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
