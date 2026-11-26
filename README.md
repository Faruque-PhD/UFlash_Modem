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
- `contrast`: SNR proxy. Under ~5% means no usable stripes.
- Frames are YUV luma only; sensor rows = image rows (no rotation applied).

## Decision table (A34)
| Result | Meaning |
|---|---|
| Sweep sustains >= 360 toggles/s with low jitter | U-Flash-class transmitter possible |
| Sweep tops out ~20-100 toggles/s | rolling-shutter edge timing only; expect far lower than 180 bps |
| Per-frame lag >= 2 frames or FLASH_STATE PARTIAL common | per-frame control too sloppy for PPM |
| No MANUAL_SENSOR / exposure cannot go below ~1 ms | RX cannot resolve fast stripes |
| High-speed sizes NONE | 240/480 fps slow-mo is app-only; plan on 60 fps receive |
