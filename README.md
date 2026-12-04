# UFlash Probe (Galaxy A34, rolling-shutter feasibility)

Plain Kotlin + Camera2, no dependencies. NOT compiled or run in the environment it was written in:
open in Android Studio, let it sync, and fix any compile error it reports (send it to me).
Or copy `app/src/main/java/com/uflash/probe/*.kt` and the manifest permissions into your own project
(change the package line if yours differs).

## What it answers
| Question | Test | Where |
|---|---|---|
| What does the A34 expose (HW level, manual sensor, fps, high-speed, flash strength)? | Capability report | button 1 |
| How fast can `setTorchMode` toggle, with what jitter, are callbacks coalesced? | TX sweep | TX |
| Is per-frame torch control honoured, and how many frames does the flash lag? | TX per-frame burst | TX |
| Does the LED really blink at that rate, and what is the row time? | RX analyzer | RX |
| Are stripes/edges visible at 1-3 m, through the case, in water? | RX analyzer | RX |

## Protocol
1. Run **Capability report** on the A34 and keep the log. Look at: `hwLevel`, `MANUAL_SENSOR`,
   `SYNC_MAX_LATENCY`, exposure range, `highSpeed sizes`, `flashStrength`.
2. **TX sweep** (default 10,20,50,100,180,360 toggles/s). Pass: achieved rate within ~5% of target,
   `late>half-interval` under ~10%, `callbacks/calls` close to 1. U-Flash's "180 Hz" may mean
   180 cycles/s = 360 toggles/s, so the sweep covers both readings.
3. **TX per-frame burst** at 30 and 60 fps. Read `flash lag = N frame(s)` and the FLASH_STATE histogram.
4. **RX loopback on one phone**: RX camera = ultra-wide/macro id (default pick), point it at a white
   wall ~10 cm away, press RX start (exposure ~300 us, ISO 100, adjust until "saturated rows" ~0%),
   then run the TX sweep. If torch becomes unavailable while the RX camera is open, the TX log will
   show an error: use two phones instead (phone B = TX, phone A = RX, torch of B aimed at A's rear camera).
5. Set "Known TX toggles/s" to the rate being sent to get a calibrated row time, and compare with
   the nominal row time derived from `SENSOR_ROLLING_SHUTTER_SKEW`.
6. Repeat step 4/5 through the waterproof case, then in water.

## Reading the RX status
- `edges/frame` and `median edge spacing (rows)`: the edge-timestamp view. Spacing x row time = time between toggles.
- `toggles/s from edges`: should match the TX rate if row time is right.
- `autocorr period`: stripe period for fast square waves (>= 2 periods per frame).
- `contrast`: optical luma contrast. Under ~5% means no usable stripes.
- Frames are YUV luma only; sensor rows = image rows (no rotation applied).

## Recording an offline / underwater run
The app starts a new persistent session log each time it opens. It writes every event immediately
to the app-specific `files/logs/uflash_session_*.log` directory, so USB or network access is not
needed during a run and already-written lines survive an app/process exit or crash. Each line has
UTC wall time and milliseconds since that app session began. The file includes device/app details,
TX/RX events, receiver diagnostics, fatal exceptions, and one RX status sample per second while RX
is active.

Each status sample also writes a `LINK_METRIC` line with persisted link measurements:
`snr_db_est`, `luma_lo/hi/swing`, `noise_sigma`, `ber`, `bit_errors`, `bits_compared`,
`per_attempt`, `attempts`, `failures`, `decoded`, `erasures`, `erasure_rate`, `skew_ms`,
`row_ns`, `lock_score`, and the last decode failure. BER is available only when RX has the same
reference payload as TX: use the default deterministic `Random 768-bit (PRBS)` on both phones, or
type the same text/hex on both. PER is decode-attempt based, not a per-transmitted-packet count.
SNR is an optical luma estimate from the camera image, not an RF SNR.

For a run where the phone will be sealed or submerged:

1. Configure TX/RX as usual.
2. Tap **Arm offline run**. This holds a partial wake lock, starts a 2-second
   `OFFLINE_HEARTBEAT` line (battery, thermal state, RX/TX active flags), and prevents
   `onPause()` from stopping RX/TX if the activity is backgrounded.
3. Start RX and/or TX, then seal the phone. The app already requests `FLAG_KEEP_SCREEN_ON`; do not
   press the power button if you want the camera session to stay fully active.
4. After retrieval, tap **Export log** to copy the current file to
   `Documents/UFlashLogs/uflash_session_*.txt`, or use **Share session log**.
5. If USB is available after the run, pull the private file directly:
   `adb pull /sdcard/Android/data/com.uflash.probe/files/logs/ .`
   The public export is also visible over MTP/file manager in `Documents/UFlashLogs/`.

Each app launch creates a separate file; **Clear log view** only clears the on-screen history and does
not erase the recorded session. Offline mode is optional; normal runs still stop RX on pause. See
`UNDERWATER_120HZ_ROOT.md` for the 120 Hz feasibility and rooting analysis.

## Decision table (A34)
| Result | Meaning |
|---|---|
| Sweep sustains >= 360 toggles/s with low jitter | U-Flash-class transmitter possible |
| Sweep tops out ~20-100 toggles/s | rolling-shutter edge timing only; expect far lower than 180 bps |
| Per-frame lag >= 2 frames or FLASH_STATE PARTIAL common | per-frame control too sloppy for PPM |
| No MANUAL_SENSOR / exposure cannot go below ~1 ms | RX cannot resolve fast stripes |
| High-speed sizes NONE | 240/480 fps slow-mo is app-only; plan on 60 fps receive |
