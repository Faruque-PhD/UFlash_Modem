# Underwater logging, 120 Hz flash, and rooting notes

Date: 2026-12-03

Devices: `RZCX21Y63KX` (TX) and `RZCX21Y5SBH` (RX), both Samsung SM-A346E

Firmware observed: Android 16, build `A346EXXSFFZG4`, CSC `INS`, 2026-07-05 security patch

---

## 1. 120 Hz flash with a 240-bit payload

### Short answer

**TX-only: yes, the flash can be toggled at 120 Hz.** The current driver already toggles at 2 ms
slots (500 slots/s), so 8.333 ms is well within its timing range.

**RX with the current phones: no, a 120 Hz waveform cannot be decoded by a 30 fps rolling-shutter
camera at four slots per frame.** The obstacle is the sensor, not the flashlight driver.

### Why the receiver cannot see four 120 Hz slots per frame

At 30 fps:

```text
camera frame interval = 1000 / 30 = 33.333 ms
120 Hz slot period   = 1000 / 120 = 8.333 ms
slots per frame       = 33.333 / 8.333 = 4
```

That looks promising until the rolling-shutter readout is included:

```text
measured SENSOR_ROLLING_SHUTTER_SKEW at 1280x720 = 20.573716 ms
row time = 20.573716 ms / 720 rows = 28.5746 us/row
```

The rows are only exposed during the ~20.57 ms readout window. The remaining ~12.76 ms of each
33.33 ms frame has no new row data:

```text
20.573716 / 8.333 = 2.47 slots visible during readout
12.76 ms dead time = ~1.53 slot periods with no rows
```

So a 120 Hz signal presents only **about 2.5 independent slots per frame**, not 4, and there is a
gap longer than a slot. The boundaries also drift relative to the camera frame. A 4-slot-per-frame
receiver would need either:

- a sensor with `< ~8.3 ms` rolling skew,
- a true global-shutter / global-reset sensor at >= 120 fps, or
- a camera mode that actually delivers >= 120 independent frames/s.

We measured none of those on these A34s. Smaller preview sizes made the skew worse:

| Preview | Skew |
|---|---:|
| 1280x720 | 20.573716 ms |
| 640x480 | 27.358665 ms |
| 320x240 | 27.358665 ms |

### What “2 bits per symbol” would require

There are two different ideas:

1. **4-PPM / four time slots.** The app already implements this. Two bits select one of four
   sub-slots. At 35 ms per sub-slot it decodes, but it is 2x slower than OOK because each symbol
   needs four sub-slots. At 8.333 ms sub-slots on a 30 fps camera it would be sampled even worse.
2. **Four brightness levels (4-level amplitude).** This could carry 2 bits in one 8.333 ms symbol,
   but `CameraManager.setTorchMode()` only supports ON/OFF. A true 4-level flashlight would need
   current/PWM control at the driver or LED level, and the camera would have to recover the levels
   through exposure, white balance, LED aging, distance, and water attenuation. The current app
   does not have that hardware control or calibration.

### If we implement a 120 Hz experiment anyway

The TX side would need one code change: the UI and `UflashTx` use integer milliseconds, so exact
8.333 ms is not currently expressible. A microsecond-based slot period would allow 8.333 ms. For
the existing 7/8 framing, a 240-bit payload becomes:

```text
240 payload -> 277 conv -> 309 body -> 312 padded -> 390 RLL -> 422 on-air slots
422 x 8.333 ms = ~3.52 s (nominal TX only)
```

A raw 240-bit / 2-bits-per-symbol stream at 120 Hz would be:

```text
240 / 2 = 120 symbols
120 x 8.333 ms = 1.0 s (before framing/FEC)
```

Both are **transmit-time estimates only**. With the current 30 fps rolling shutter, the receiver
would see roughly 2–3 slots per frame and a blackout gap, so CRC decode is not expected. This is why
the 2 ms RS-OOK test (500 slots/s) failed even though the TX waveform was present.

**Recommendation:** do not spend the underwater run on 120 Hz/4-level modulation unless the goal is
only to capture TX waveform evidence. Use the verified 35 ms OOK configuration for any test where a
decoded frame matters.

---

## 2. Can rooting lock the cameras at 60 fps?

### Short answer

**Rooting is unlikely to give a sustained, usable 60 fps YUV stream on these A34s.** Root can change
software policy and let you inspect/patch vendor camera settings, but it cannot make the sensor or
HAL produce frames it does not support. The measured limits are in the HAL/sensor path, not in app
permissions.

What we already measured:

- Camera1 advertises only `[10000,10000]`, `[15000,15000]`, `[15000,20000]`, `[20000,20000]`,
  `[5000,30000]`, `[30000,30000]`. Requesting 60 fps selects `[30000,30000]` and delivers ~25–32 fps.
- Camera2 YUV sizes cap at ~30 fps.
- Camera2 constrained high-speed configurations (`640x480` and `1280x720`, ranges `[30,240]` and
  `[240,240]`) crash the Samsung HAL in the Java Camera2 path.
- Smaller preview resolutions do not reduce rolling skew; they increase it to ~27.36 ms.
- The Sensor readout is ~20.57 ms of each 33.33 ms frame, which is already too long for four 120 Hz
  slots and leaves long dead intervals.

Root could help with:

- reading global logcat (`READ_LOGS`) and kernel logs for HAL diagnostics;
- disabling battery/thermal throttling while testing;
- changing vendor camera properties or trying hidden SMVR/vendor modes;
- running a custom kernel/ROM with a different camera stack;
- automating `setprop`, `dumpsys`, and log collection.

Root will **not** reliably:

- add a 60 fps YUV output mode to the stock HAL;
- fix the constrained-high-speed HAL crash;
- reduce the physical rolling-shutter readout time;
- make four 120 Hz slots fit into a 30 fps frame;
- guarantee that a custom camera HAL works on this Exynos/MediaTek-specific device.

A custom ROM or vendor camera port might expose different modes, but that is a device-porting project,
not a toggle. Treat it as high-risk and unverified.

### Rooting the SM-A346E — high-level process and risks

Both test phones report:

```text
ro.product.model = SM-A346E
Android = 16
build = A346EXXSFFZG4
CSC = INS
sys.oem_unlock_allowed = 1
```

`sys.oem_unlock_allowed=1` means the bootloader appears unlockable, but you must still verify the
**OEM unlocking** switch is present and enabled in Developer options. If it is missing or greyed out,
stop; do not use a “universal unlock” tool.

Typical Samsung/Magisk workflow:

1. **Back up everything.** Bootloader unlock and the first Magisk install normally wipe user data.
2. Enable Developer options, USB debugging, and **OEM unlocking**.
3. Download the **exact** SM-A346E firmware for CSC `INS` and the current bootloader revision
   (`A346EXXSFFZG4`). Do not mix BL/AP/CP/CSC from different builds or regions.
4. Install the official Magisk app. Use **Select and Patch a File** on the stock `AP_...tar` on the
   same phone, producing `magisk_patched_....tar`.
5. Copy the patched AP back to the PC with `adb pull` (avoid MTP for the large file).
6. Boot to Download Mode (phone off, hold Volume Up + Volume Down, connect USB), unlock the
   bootloader, and accept the data wipe.
7. In Odin, flash the matching `BL`, the **patched AP**, `CP`, and the normal `CSC` (not
   `HOME_CSC` for the first install). Do not enable Re-Partition.
8. Complete the factory reset/first boot, reinstall Magisk, and verify root.
9. Reinstall the U-Flash APK, grant camera permission, and re-run the capability report.

Risks and consequences:

- **Knox warranty bit is one-way.** It cannot be reset by flashing stock firmware.
- Samsung Pay, Secure Folder, Knox Workspace, some banking/DRM/attestation features may stop working.
- OTA updates may fail or require re-patching; a wrong bootloader revision can brick or refuse to boot.
- Unlocked bootloader shows a warning screen at every boot.
- Rooting does not guarantee a camera improvement, and a bad vendor/HAL change can make the camera
  unusable until you restore stock firmware.

If the only goal is better logs, **you do not need root** for this app: the session log already writes
to app storage, and `adb pull` can retrieve it after the phone is dry. Root would only add global
logcat/kernel access.

Reference starting points (verify against your exact build before flashing):

- XDA Galaxy A34 Magisk guide: <https://xdaforums.com/t/root-magisk-how-to-root-your-samsung-galaxy-a34.4688785/>
- Samsung Magisk/Odin overview: <https://www.itechguides.com/how-to-root-an-eligible-samsung-device-with-magisk-and-odin/>
- KernelSU A34 thread (A346B/E/M/N/0): <https://xdaforums.com/t/kernel-a346b-e-m-n-0-kernelsu-v3-1-0-for-galaxy-a34-5g.4651234/>
- Firmware source used by guides: <https://samfw.com>

---

## 3. Offline/underwater logging in this build

### What was already present

`SessionLog.kt` creates a new file on every app launch and appends each event immediately with a
UTC timestamp and elapsed milliseconds. The log survives process death because every line is
flushed and closed.

Location:

```text
/sdcard/Android/data/com.uflash.probe/files/logs/uflash_session_YYYYMMDD_HHMMSS_mmm.log
```

### What was added for underwater runs

- **Arm offline run** button:
  - acquires a partial wake lock (`WAKE_LOCK` permission added);
  - prevents `onPause()` from stopping RX/TX while armed;
  - starts a 2-second `OFFLINE_HEARTBEAT` with battery %, thermal status, and `rxActive`/`txActive`.
- **Export log** button:
  - copies the current session log to `Documents/UFlashLogs/uflash_session_*.txt`;
  - works through MediaStore on Android 10+ without storage permission;
  - also leaves the original in app storage.
- **Fatal exception handler**:
  - writes `FATAL_EXCEPTION` plus stack trace to the session log before the process dies.
- Existing logging retained:
  - `SESSION_START`, device/app version;
  - TX slot count/rate/estimated time/actual duration;
  - RX camera geometry, rolling-shutter skew, streaming start;
  - `RX_STATUS` once per second (fps, threshold, swing, contrast, soft bits, decoded count);
  - `LINK_METRIC` once per second with the persisted link measurements:
    - `snr_db_est`, `luma_lo`, `luma_hi`, `luma_swing`, `noise_sigma`;
    - `ber`, `ber_pct`, `bit_errors`, `bits_compared`;
    - `per_attempt`, `per_attempt_pct`, `attempts`, `failures`, `decoded`;
    - `erasures`, `soft_bits`, `erasure_rate`, `skew_ms`, `row_ns`, `lock_score`, `failure`;
  - `RX_BER` at each CRC-valid decode, or an explicit `available=false` line when no reference is
    configured;
  - `RX_DIAG RS frame ...` every 30 rolling frames (skew, row time, slot count, luma min/max,
    threshold, swing, SNR estimate, noise);
  - decoded frames and CRC/parse failures;
  - `APP_PAUSE`, `SESSION_END`.

### Metric definitions and limits

- **BER** is the fraction of decoded payload bits that differ from the receiver's configured
  reference. It is only meaningful when both phones use the same payload:
  - keep both on the default `Random 768-bit (PRBS)`, which is deterministic (`seed=0xACE1`), or
  - enter the same text/hex payload on both phones before starting RX/TX.
  The receiver logs `RX_REFERENCE source=... bits=... crc16=...` at start so the reference can be
  checked after the run.
- **PER** is `failures / attempts` for frame-decode attempts. It is an attempt-based packet error
  rate, not a count of transmitted packets: the link currently has no per-frame sequence number, so
  a true end-to-end sent-packet PER cannot be reconstructed from these logs.
- **SNR** is `20 log10(luma_swing / (2 * dark-row sigma))`, an optical luma estimate from the same
  camera frame. It is useful for comparing underwater distances/turbidity and for diagnosing a
  weak or saturated stripe, but it is not an RF SNR and is not calibrated in absolute optical power.
- **Erasure rate** is the fraction of sampled soft bits that are exactly zero (no reliable
  ON/OFF decision). It is a direct indicator of missing rows, frame gaps, and phase/timing error.

### Underwater procedure

1. Install the current APK on both phones and grant camera permission.
2. Configure the desired mode. For a decodable test use **OOK, 35 ms, FEC 7/8, RX fps 30**.
   Keep the payload source identical on both phones: default `Random 768-bit (PRBS)`, or the same
   text/hex string. BER is not reported if the receiver has no matching reference.
3. On RX: press **RX start**. On TX: press **TX: Send embedding**.
4. Tap **Arm offline run** on both phones before sealing. Confirm the log line
   `OFFLINE_MODE ON wakeLock=held`.
5. Keep the phones still, point the TX flash at the RX camera, and seal/submerge.
6. After retrieval, tap **Export log**, or connect USB and run:

   ```bash
   adb pull /sdcard/Android/data/com.uflash.probe/files/logs/ .
   adb pull /sdcard/Documents/UFlashLogs/ .
   ```

7. Analyze at least:
   - `OFFLINE_HEARTBEAT` for battery/thermal and RX/TX state;
   - `RX_STATUS` for fps/contrast/soft-bit growth;
   - `LINK_METRIC` for BER, attempt-based PER, optical SNR estimate, erasures, and timing;
   - `RX_BER` and `RX_REFERENCE` to confirm the reference payload used for BER;
   - `RX_DIAG RS frame` for luma swing, threshold, slot count, SNR and noise;
   - `RX decoded frame` / `parse fail` for success or CRC failure;
   - `FATAL_EXCEPTION` for crashes.

### What the logs will and will not show

They will show receiver fps, contrast, luma swing, optical SNR estimate, soft-bit count, erasure
rate, BER against the configured reference, attempt-based PER, frame boundary diagnostics, decode
attempts, and crashes. They will **not** contain full raw camera frames or every logcat line; storing
full frames underwater would require a much larger capture path. If you need per-frame raw data,
that is a separate high-volume logging mode and should be budgeted for storage. A true sent-packet
PER would also need a frame counter in the protocol; the current value is explicitly
`per_attempt`.

---

## 4. Practical recommendation for the underwater tests

- Use **35 ms OOK, 7/8 FEC** for a decodable baseline, or **2/6 ms RS-OOK** only to capture
  waveform/failure evidence.
- Do **not** expect 120 Hz or 4-level modulation to decode on these phones.
- Do **not** root just to chase 60 fps; the measured HAL/sensor limits are the blocker. Root only if
  you specifically need global logcat/kernel diagnostics or want to attempt a custom ROM/HAL port.
- Arm offline mode on both phones, keep them still, and export/pull the session files immediately
  after retrieval.
