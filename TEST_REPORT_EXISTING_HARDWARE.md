# UFlashProbe Existing-Hardware Test Report (A34)

Date: 2026-12-09 (local session logs)  
Branch: `mediacodec-hs-probe` (based on `Uflash_full_code` / `60FPS_tests` history)  
Devices (both connected):
- RX: `RZCX21Y5SBH` (Samsung SM-A346E, Android 16)
- TX: `RZCX21Y63KX` (Samsung SM-A346E, Android 16)

Scope: flashlight-to-camera optical tests only (no screen-to-camera). No push.  
Note: Some temporary preset changes were made for adb-driven test automation and are not committed as a clean test matrix.

## 1) What we were trying to do

- Send data using the phone flashlight (TX) and decode it using the other phone camera (RX).
- Keep the existing U-Flash-style coding/decoding chain (payload + CRC16 + convolutional FEC + 4B5B + framing), and test faster rolling-shutter modes.
- Check whether A34 can capture 60/120/240 fps (recording/high-speed paths) and whether 4:3 crop gives larger rolling-shutter readout coverage.
- Goal context from user: acoustic method transfers in <10 s; optical should be faster if possible.

## 2) Technical terms (what they mean and how they affect results)

| Term | Meaning in this project | Effect on result |
|---|---|---|
| **Flashlight TX** | TX phone toggles its rear LED/torch ON/OFF to represent bits/symbols. | LED rise/fall, driver timing, and phone API latency limit how fast symbols can be toggled reliably. |
| **Camera RX** | RX phone records frames and samples brightness to recover bits. | Camera FPS, exposure, ISO, noise, focus, and readout timing determine whether ON/OFF states are visible. |
| **Frame rate (fps)** | Frames captured per second (30 fps = one frame every 33.33 ms). | Higher fps gives more sampling opportunities. On A34 normal capture was 30 fps. |
| **Frame period** | Time between frames. At 30 fps: 33.333 ms. | Sets the max timing budget per frame. A 60-slots/s design at 30 fps means 2 slots/frame. |
| **Rolling shutter** | CMOS camera exposes/reads rows sequentially (top-to-bottom), not all at once. | A fast flash change appears as bright/dark horizontal stripes in one frame. This can encode multiple symbols per frame, but only inside the readout window. |
| **Rolling-shutter skew** | Time from first row to last row readout (`SENSOR_ROLLING_SHUTTER_SKEW`). | Determines how much of the frame period is usable for stripe timing. Bigger usable skew (up to frame period) gives more usable stripe area. |
| **Readout window** | Portion of frame where rows are being read (≈ skew). | Symbols landing here can be seen as stripes. |
| **Dead gap** | Frame period minus readout window; rows not carrying that symbol timing. | Symbols landing in dead gap are missed/ambiguous (erasures). This was the key A34 limit. |
| **Readout coverage** | `skew / frame_period * 100%`. | Higher is better for multi-symbol-per-frame. 1440x1080 gave 82.03%, 1280x720 gave 61.69%. |
| **Resolution/crop** | Image size/mode (e.g. 1280x720 16:9, 1440x1080 4:3). | Different modes can change sensor readout/skew. On A34, 4:3 1440x1080 gave larger skew than 16:9 1280x720. |
| **OOK (On-Off Keying)** | 1 bit per symbol: ON=1, OFF=0 (legacy frame-brightness mode in this codebase). | Simple/robust at slow rates; limited by frame rate when using whole-frame brightness. |
| **4-PPM (4-Pulse Position Modulation)** | Symbol encodes data by pulse position among 4 slots (2 bits/symbol). | More timing-sensitive; can be less efficient in this implementation at tested settings. |
| **RS-OOK** | Rolling-shutter OOK: flash toggles per short slot; RX reads row stripes inside frame. | Potentially faster than frame-brightness OOK, but needs accurate row->time mapping and phase alignment. |
| **RS-GAP2 (2sym/frame gap-skip)** | Rolling-shutter mode that places 2 data slots per frame and leaves a gap (designed around readout + dead gap). | Aims for 2 symbols/frame (higher rate) while avoiding the dead gap; still sensitive to TX/RX phase alignment. |
| **Slot / bit period (ms)** | Duration of one symbol slot (e.g. 10 ms). | Shorter slot = higher raw rate but less light energy/SNR per symbol and tighter timing tolerance. Longer slot = slower but more robust. |
| **Phase / alignment** | Timing offset between TX symbol edges and RX frame/readout window. | Wrong phase puts symbols in dead gap or across row boundaries -> erasures/bad lock. |
| **Phase rotation (blind)** | TX shifts start phase across repeats (0 / 11.11 / 22.22 ms for 3 repeats) so some repeat may align better. | Improves chance of alignment without backchannel, but not guaranteed. |
| **Preamble** | Known bit pattern at frame start. | RX uses it to find timing/lock (`t0`). If missed, decode fails. |
| **Lock** | RX estimate of symbol timing/phase from received samples. | Good lock is required before payload bits can be sampled correctly. |
| **4B5B RLL** | Run-Length Limited line code mapping 4 data bits to 5-bit symbols. | Prevents long runs of same bit; helps clock recovery and avoids marker ambiguity. Adds overhead (slower payload rate). |
| **CRC16** | 16-bit checksum over payload. | Detects corrupted decoded payloads. "No decode" in logs usually means no CRC-valid frame. |
| **Convolutional FEC (1/2, K=3), puncturing** | Forward error correction; encoder adds redundancy, Viterbi decodes. Puncturing (e.g. 7/8) reduces redundancy. | More redundancy (1/2) tolerates errors but lowers payload bps; less redundancy (7/8) is faster but fragile. |
| **Interleaver** | Spreads bits before/after coding. | Helps when errors come in bursts (e.g. one bad frame region), but adds complexity/latency. |
| **SNR (signal-to-noise ratio, dB)** | Brightness separation (ON vs OFF) relative to noise, estimated from luma samples. | Higher SNR = easier thresholding/decoding. Low SNR causes bit flips/erasures. |
| **BER (bit error rate)** | Fraction of compared bits that are wrong. | Direct decode-quality metric; high BER prevents CRC pass. |
| **PER (packet error rate)** | Fraction of decode attempts/frames that fail. | Shows reliability over attempts; PER near 100% means unusable link. |
| **Erasures** | Samples/symbols marked unknown/ambiguous (not confidently 0 or 1). | Too many erasures removes information needed by FEC/CRC. Dead-gap crossings often appear as erasures. |
| **Luma** | Brightness value from camera image (Y channel). | Used as RX signal for thresholding/soft decisions. |
| **Threshold (`tau = mu + omega*sigma`)** | Adaptive decision boundary from local mean/noise. | Controls ON/OFF decision; bad threshold causes false 0/1 decisions. |
| **CamcorderProfile / minFrameDuration** | Android-reported camera/recording capabilities. | Tells what FPS/mode API advertises. On A34, 60fps recording profiles not exposed; min frame duration 33.33ms for tested modes. |
| **Constrained high-speed session** | Android Camera2 high-speed capture mode (special API). | Can expose 120/240 fps on some phones; on A34 it was advertised but crashed (`camera error=4`) in probe. |
| **MediaCodec surface** | Encoder input surface used for recording/stream output. | Useful for recording-path probes, but not the same as raw YUV row access used by RS decoder. |

## 3) Environment / hardware notes

- A34 rear camera 0 was the only exposed back camera (main, f/1.8, 4.65mm, flash available). Internal ultrawide/macro IDs were not exposed to app Camera2 IDs.
- RX/TX default camera selection in app uses camera 0 for these devices (RX default falls back to first back camera; only back camera is camera 0).
- Normal camera YUV on A34 is 30 fps (33.33 ms frame period).

## 4) Tests performed in this session

### T1. Camera capability / recording-path check (RX phone, camera 0)
**Log:** `uflash_session_20261209_021608_875.log`

**Method:** In-app capability dump (`CamCapabilityProbe.dump`).
- Checked CamcorderProfile availability/params.
- Checked `getOutputMinFrameDuration` for `YUV_420_888`, `PRIVATE`, `SurfaceTexture`, `MediaRecorder` at selected sizes.
- Checked high-speed sizes/FPS ranges.

**Observed:**
- CamcorderProfile: 480P/720P/1080P/2160P available at 30fps; no 60fps/high-speed profiles.
- `minFrameDuration` = 33,333,333 ns for all tested classes/sizes (640x480..3840x2160).
- High-speed advertised: sizes `[640x480, 1280x720]`, fps ranges `[[240,240],[30,240]]`.

**Result:** 60fps not advertised by public APIs on A34. 120/240 only advertised in high-speed metadata.

### T2. Normal 60fps recording-path probe (not constrained high-speed)
**Log:** `uflash_session_20261209_021608_875.log`

**Method:** `Normal60Probe` (MediaCodec input surface, `TEMPLATE_RECORD`, requested `[60,60]`).
- Tried 1920x1080@60 request.
- Tried 1280x720@60 request.

**Observed:**
- 1080p: `actualAe=[60,60]` echoed, but `frameDurNs=33350000`, measured ~29.9-30.1 fps.
- 720p: same, `frameDurNs=33350000`, measured ~29.2-30.8 fps.

**Result:** No real 60fps delivery; camera clamped to ~30fps.

### T3. Constrained high-speed MediaCodec probe (earlier in this branch)
**Log:** `uflash_session_20261208_185650_716.log` (previous run)

**Method:** `HsProbe` (`SESSION_HIGH_SPEED` + MediaCodec AVC surface).

**Observed:** selected 1280x720/[240,240], session started, then `camera error=4` and disconnect.

**Result:** High-speed path crashed on A34; not usable.

### T4. Rolling-shutter skew / readout-coverage probe
**Log:** `uflash_session_20261209_021916_192.log`

**Method:** `CamCapabilityProbe.probeSkews` on camera 0 at 30fps, reading `SENSOR_ROLLING_SHUTTER_SKEW`.

**Observed:**
- 640x480: skew 27.359 ms, coverage 82.03%
- 720x480: skew 27.359 ms, coverage 82.03%
- 960x720: skew 27.359 ms, coverage 82.03%
- 1280x720: skew 20.574 ms, coverage 61.69%
- 1440x1080: skew 27.359 ms, coverage 82.03%
- 1920x1080: skew 20.574 ms, coverage 61.69%
- 1440x1440: skew 27.359 ms, coverage 82.03%
- 2880x2160: not supported in YUV probe

**Result:** 4:3/cropped modes (including 1440x1080) give ~82% readout coverage (better for RS). 16:9 720p/1080p give ~61.7%.

### T5. RS-GAP2 optical test (7ms, 1440x1080)
**Logs:** TX `uflash_session_20261209_023548_483.log`, RX `uflash_session_20261209_023548_471.log`

**Config:**
- Modulation: RS-GAP2 (2 symbols/frame gap-skip)
- RX size: 1440x1080 (82% readout)
- Slot: 7 ms
- FEC: 1/2 (robust preset)
- Payload: SOS (short text)
- Repeat: 8
- TX phase rotation: 0 / 11 / 22 ms across repeats
- FPS: 30

**Observed:**
- TX completed 8/8 repeats (total 18,327 ms), 137 slots, GAP2 cycle 33ms (gap 19ms).
- RX confirmed 27.359ms skew / row 25,332 ns.
- RX saw signal (swing 255, SNR reports up to ~25dB) and preamble-like samples.
- Decode attempts failed: `truncated STOP`, `body/LEN/CRC rejected`; 0 decoded frames.

**Result:** No CRC-valid decode.

### T6. RS-GAP2 optical test (10ms, 1440x1080)
**Logs:** TX `uflash_session_20261209_121505_810.log`, RX `uflash_session_20261209_121505_786.log`

**Config:**
- Modulation: RS-GAP2
- RX size: 1440x1080
- Slot: 10 ms
- FEC: 1/2
- Payload: SOS
- Repeat: 8
- TX phase rotation: 0 / 11 / 22 ms
- FPS: 30

**Observed:**
- TX completed 8/8 repeats (total 18,354 ms), GAP2 cycle 33ms (gap 13ms).
- RX confirmed 27.359ms skew.
- RX saw strong signal (swing 255, SNR ~19 dB in later attempts).
- Decode attempts failed with `body/LEN/CRC rejected`; 0 decoded frames.

**Result:** No CRC-valid decode.

### T7. RS-OOK optical test (20ms, 1440x1080)
**Logs:** TX `uflash_session_20261209_121856_472.log`, RX `uflash_session_20261209_121856_447.log`

**Config:**
- Modulation: RS-OOK (rolling-shutter 1-symbol slot mode)
- RX size: 1440x1080
- Slot: 20 ms
- FEC: 1/2
- Payload: SOS
- Repeat: 8
- FPS: 30

**Observed:**
- TX completed 8/8 repeats (total 22,001 ms), 137 slots @20ms.
- RX confirmed 27.359ms skew.
- RX saw strong signal (SNR ~23-25 dB, swing 255) but poor lock/parse (`lock_score=0` in later status, attempts=0/failures reported, bad LEN/CRC parse).
- 0 decoded frames.

**Result:** No CRC-valid decode.

## 5) Prior verified baseline (important context, earlier sessions)

Not rerun in this session, but previously verified on same A34 class setup (from project report/checkpoint):
- **OOK 35 ms, FEC 7/8, 30 fps, 768-bit PRBS:** CRC-valid decode, ~41.0 s (≈18.7 payload bps).
- **OOK 35 ms, FEC 7/8, 30 fps, 980-bit PRBS:** CRC-valid decode, ~51.7 s (≈19.0 payload bps).
- Short SOS (24-bit) also decoded at 35ms OOK.

These are the only reliable decoded full-payload baselines recorded in project notes.

## 6) What the results mean

- **60/120/240 fps not usable on this A34 via tested public paths.** Normal and recording-surface paths clamp to 30fps; high-speed API probe crashed HAL.
- **1440x1080 improves readout geometry** (82% coverage vs 61.7%), which is good for RS modes, but it did **not** solve decode.
- **RS-GAP2 and RS-OOK tests still failed to CRC-decode** on A34, even with 1440x1080 and phase rotation (GAP2).
- Main remaining blocker for 2-sym/frame is likely **phase/alignment + robust lock/decoding under dead-gap/stripe ambiguity**, not just readout coverage. (Clock sync between phones is not the blocker.)
- **Current verified optical speed (A34): ~19 payload bps** (768-bit in ~41s). This is slower than the reported acoustic <10s transfer.

## 7) Recommended next hardware-only tests

1. Measured 2-step phase calibration (manual, no protocol handshake): RX identifies best phase offset from calibration burst; TX uses that fixed offset.
2. Re-run GAP2 at 1440x1080 (10ms then 8ms) with fixed phase offset from calibration.
3. Add RS-OOK phase-rotation/repeat strategy (currently GAP2 only rotates phase in TX path).
4. Run controlled exposure/ISO/distance/dark-ambient sweep and compare BER/PER/erasures.
5. Only after a short SOS decodes: run 768-bit max payload and report real payload bps.

## 8) Manual 2-step phase calibration experiment (follow-up)

Goal: 1440x1080 + RS-GAP2 10ms + measured phase calibration (manual 2-step), then compare against 35ms OOK 768-bit baseline (~41s).

### Step 1 — Phase sweep calibration (SOS, short)
**Logs:** TX `uflash_session_20261209_131536_768.log`, RX `uflash_session_20261209_131536_745.log`

**Config:**
- RS-GAP2, 10ms slot, 1/2 FEC, 30fps, 1440x1080
- Payload: SOS (24-bit text: `01010011 01001111 01010011`)
- 8 repeats, phase sweep 0,4,8,12,16,20,24,28 ms (4ms steps across 33.33ms frame)
- TX total: 18,393 ms

**Observed:**
- **Decode 1:** 2026-12-09T07:46:23.341Z (during repeat 2, phase=4ms window). `decoded 1 last: 010100110100111101010011` (SOS), `BER=0.000000`, `bit_errors=0`, `bits_compared=24`, `PER attempt 66.67%` (2 failures before first success in that window), `erasures=2`, `skew_ms=27.359`.
- **Decode 2:** 2026-12-09T07:46:30.741Z (around repeat 4/5 boundary, phase 12-16ms window). Same SOS payload, BER 0.
- 0 decoded before this sweep run in same session context; sweep produced the first CRC-valid RS-GAP2 decodes on A34.

**Result:** **PASS for short SOS** (CRC-valid, BER 0). Best observed phase from this run: **4ms** (first clean decode).

### Step 2 — Fixed-phase 768-bit test
**Logs:** TX `uflash_session_20261209_132003_606.log`, RX `uflash_session_20261209_132003_598.log`

**Config:**
- RS-GAP2, 10ms slot, 1/2 FEC, 30fps, 1440x1080
- Payload: PRBS 768-bit (`spPayloadMode=0`)
- Repeat: 2
- Fixed phase: 4ms
- TX reported: `768 payload bits -> 1997 on-air bits, ~32.944s/frame @ 100 slots/s, 23 payload bps/frame, repeats=2, estTotal=66.388s`

**Observed:**
- TX completed 2/2 repeats, total 66,579 ms (33.29s + 33.29s).
- RX saw strong signal (SNR ~24.5 dB, swing 255, skew 27.359ms) but **no CRC-valid decode**.
- RX end status: `decoded=0`, `attempts=0 failures=64`, `lock_score=0`, `failure=truncated STOP`, `erasures=5 soft_bits=476`.

**Result:** **FAIL for 768-bit** (no decode).

## 9) Comparison to baseline

| Metric | 35ms OOK baseline (prior, verified) | GAP2 10ms fixed-phase 4ms (this session) |
|---|---:|---:|
| Payload | 768-bit PRBS | 768-bit PRBS |
| Mode | Legacy OOK, frame-brightness | RS-GAP2 rolling-shutter, 2 sym/frame |
| RX size | 1280x720 (30fps) | 1440x1080 (30fps, 82% readout) |
| FEC | 7/8 | 1/2 |
| Airtime (TX) | ~41.0 s (1 frame, verified) | 32.94 s/frame, 66.58 s for 2 repeats (no decode) |
| Payload bps (TX frame) | ~18.7 bps | ~23.3 bps (frame rate only) |
| CRC-valid decode | **YES** | **NO** (short SOS YES, 768-bit NO) |
| BER | 0 (verified) | N/A (no valid 768-bit decode) |

## 10) Conclusion of this follow-up

- Manual phase calibration works: phase sweep found a working phase (4ms) and produced **CRC-valid SOS decode (BER 0)** for RS-GAP2 10ms at 1440x1080. This confirms 2-sym/frame is physically decodable on A34 when phase is aligned.
- The same fixed phase did **not** scale to 768-bit (long frame). Likely causes: timing drift over 33s frame, lock loss, insufficient phase margin, or symbol-boundary errors accumulating across long payload.
- Because 768-bit did not decode reliably at 10ms, 8ms/7ms was not attempted (would be less reliable).
- Fastest **verified reliable** 768-bit optical on A34 remains: **35ms OOK, 7/8 FEC, 30fps, ~41s (~18.7 payload bps)**.
- Fastest **verified decoded** optical signal in this session: **RS-GAP2 10ms, 1440x1080, phase-calibrated, SOS 24-bit CRC-valid BER 0** (short frame only).
