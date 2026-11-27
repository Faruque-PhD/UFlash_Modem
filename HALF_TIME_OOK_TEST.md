# Half-time OOK feasibility test

Question: can the verified 35 ms OOK link (~51.7 s for 980 bits) be halved to
17 ms/slot (~25 s) on the current hardware?

Answer: **No.** All sub-35 ms OOK settings fail on the receiving phone.

## Hardware limit

Both Galaxy A34 receivers stream the camera at **30 fps** (~33.33 ms per frame).
The RX extracts one rolling-shutter strip per frame, so it can make at most one
observation per 33.33 ms. The bit period must be at least ~33 ms for every slot
to be seen. Shorter slots are aliased: the receiver observes only a fraction of
them and the rest become erasures.

Measured erasure rates (BH receiver, `tryDecode ... erasures=N`):

| Slot | Erasures | Observed rate |
|-----:|---------:|--------------:|
| 35 ms | 0 | 100% (verified baseline) |
| 30 ms | ~10% | fails frame sync |
| 25 ms | ~25% | fails CRC |
| 17 ms | ~49% | fails CRC / STOP |

## Test results

All tests: KX TX -> BH RX, OOK, PRBS 980-bit payload, both phones on the
`ppm-constraint-test` APK (OOK path unchanged from `uflash-modem @ c327807`).

### 17 ms, FEC 7/8 (theoretical half time, ~25 s)

TX (KX):

```text
TX: 980 payload bits -> 1477 on-air bits, ~25.109s @ 58.8235 bps, FEC=7/8 (fast)
TX: 1477 slots @ 17ms/slot, est 25109ms (OOK)
TX done in 25096ms
```

RX (BH):

```text
tryDecode span=42220ms lockAt=4190ms maxBits=2238 erasures=1100
parse fail: body/LEN/CRC rejected (start=16 stopRun=1469)
```

`decoded 0`. Erasure rate ~49%: the 30 fps sampler sees every other 17 ms slot.

### 17 ms, FEC 1/2 (rate-1/2 cannot save it, ~43 s)

TX (KX):

```text
TX: 980 payload bits -> 2527 on-air bits, ~42.959s @ 58.8235 bps, FEC=1/2 (robust)
TX: 2527 slots @ 17ms/slot, est 42959ms (OOK)
TX done in 42947ms
```

RX (BH):

```text
tryDecode span=70585ms lockAt=13226ms maxBits=2500 erasures=1227
parse fail: truncated STOP
```

`decoded 0`. Rate-1/2 FEC gives only one parity bit per information bit; at
~49% *periodic* erasures the trellis has too few observations, and the punctured
RLL soft-decode adds ambiguity. So even the slower 43 s rate-1/2 frame does not
decode at 17 ms.

### 25 ms, FEC 7/8 (~37 s)

TX: `1477 slots @ 25ms/slot`, `TX done in 36904ms`.
RX: `maxBits=1881 erasures=470` (~25%), `len=54499`, CRC mismatch, `decoded 0`.

### 30 ms, FEC 7/8 (~44 s)

TX: `1477 slots @ 30ms/slot`, `TX done in 44287ms`.
RX: `maxBits=1802 erasures=181` (~10%), but `len=63395` instead of 980 and
CRC mismatch. Here the loss is frame alignment: the preamble correlation is
ambiguous when the 33.33 ms camera sampling aliases a 30 ms slot, and phase
refinement (+/- one bit) cannot recover a multi-bit offset. `decoded 0`.

## Conclusion

- The theoretical half-time OOK transfer (~25 s at 17 ms/slot) is **not
  achievable** with this receiver. TX can produce the waveform, but the 30 fps
  camera cannot sample it.
- Lowering FEC to 1/2 does not help: it still fails and is slower (~43 s).
- Intermediate 25 ms and 30 ms settings also fail.
- The **reliable floor remains 35 ms/slot, 1477 slots, ~51.7 s** (OOK) with
  7/8 FEC, CRC16 and RLL intact.
- To go materially faster, the receiver needs either a working >90 fps camera
  path (Camera2 high-speed crashes this Samsung HAL; Camera1 caps at 30 fps) or
  spatial multiplexing (several LED regions observed in parallel per frame).
