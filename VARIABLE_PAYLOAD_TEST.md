# Variable-payload / 4-PPM experiment results

Branch: `variable-payload-test` (based on `ppm-constraint-test @ af230f4`).
The verified fixed-length baselines remain on `ppm-constraint-test`.

## What changed

- TX (`MainActivity.payloadBits`): text and hex payloads are no longer zero-padded /
  truncated to 980 bits. A text message of length L sends exactly 8L bits; a hex or
  bit string sends exactly the bits typed. The random PRBS mode still emits 980 bits.
- RX OOK (`UflashRx.tryDecode`): payload length is read from the frame's LEN field
  (`expectedBits = -1`) instead of hard-coding 980. START is taken from the preamble
  lock index and STOP is searched from the soft stream. START must come from the lock:
  the first START bit is frequently edge-attenuated to a soft value of 23, below the
  marker threshold of 40, so searching for an 8-high run picks bit 17 and shifts the
  entire frame by one bit.
- RX 4-PPM (`UflashRx.tryDecodePpm`): collects all available symbols (up to 1300)
  and attempts a decode as soon as 40 soft bits are available, instead of waiting for
  a complete 980-bit frame (~104 s of samples).
- RX state: `decodedCount` is reset in `start()` so a new capture reports frame #1.

## 4-PPM baseline (full 980-bit embedding)

From `PPM_CONSTRAINT_TEST.md` (verified on `ppm-constraint-test`):

| Config | TX | RX |
| --- | --- | --- |
| 4-PPM, 35 ms sub-slots, FEC 7/8, 980-bit PRBS | 2956 slots, ~103.4 s | `symbols=739 erasures=0`, decoded 980 bits (lock=862) |

4-PPM uses one full bit period per sub-slot and carries 2 bits per 4 sub-slots, so
it is **2x slower than OOK**: ~103.4 s vs ~51.7 s for the same 980-bit embedding.
It is not a route to a 5–10 s full-embedding transfer; it was a constraint experiment.

## Short payload measurements

TX phone KX `RZCX21Y63KX`, RX phone BH `RZCX21Y5SBH`, 30 fps, 300 us, ISO 100.

| Payload | Mod / slot | FEC | TX on-air | Airtime | RX result |
| --- | --- | --- | --- | --- | --- |
| Text `SOS` (24 bits) | OOK 35 ms | 7/8 | 112 slots | 3.92 s | **decoded** `010100110100111101010011`, 0 erasures |
| Text `SOS` (24 bits) | OOK 25 ms | 7/8 | 112 slots | 2.80 s | fail: 110 erasures, `truncated STOP` |
| Text `SOS` (24 bits) | OOK 17 ms | 1/2 | 137 slots | 2.33 s | fail: 418 erasures, `truncated STOP` |
| Text `1` (8 bits) | OOK 25 ms | 7/8 | 87 slots | 2.18 s | fail: erasures break frame markers |
| Text `SOS` (24 bits) | 4-PPM 35 ms | 7/8 | 224 slots | 7.84 s | **decoded** 24 bits, `lock=925`, 0–2 erasures |

Evidence for the successful 4-PPM short run:

```
TX: 24 payload bits -> 112 on-air bits, ~7.84s @ 14.285714285714286 bps, FEC=7/8 (fast)
TX: 224 slots @ 35ms/slot, est 7840ms (4-PPM)
TX done in 7808ms

RX camera 0 1280x720 fps=30 exp=300us ISO=100 bit=35ms mod=4-PPM
PPM preamble lock t=6645307291 score=925
PPM tryDecode span=8754ms bit=35ms lockAt=6616ms symbols=16 erasures=1
RX decoded frame #1 (24 bits, PPM, lock=925)
RX  30.0 fps | ... | decoded 1 | last: 010100110100111101010011
```

## Answers to the original questions

**Did we try the 4-PPM code?** Yes. It is reliable, but its full-payload baseline is
~103.4 s (2x the OOK ~51.7 s) because each PPM sub-slot is a whole bit period.
For a 24-bit text payload it transmits in ~7.8 s and decodes correctly here.

**Do smaller numbers/texts work at lower symbol rates?** The payload size does reduce
airtime exactly as expected (8-bit text = 87 OOK slots, 24-bit text = 112 OOK slots
vs 1477 slots for 980 bits), but shortening the frame does **not** make faster slots
decodable. At 25 ms and 17 ms the receiver still sees enough erasures (~25% and ~49%)
from the 30 fps LED-strip readout to lose the STOP run, so even an 8-bit payload fails.
The reliable floor remains 35 ms/slot on this receiver.

Consequently:

- 5–10 s is achievable only with small payloads (e.g. 24-bit text at 3.9 s OOK or
  7.8 s 4-PPM).
- The full 980-bit embedding cannot meet 5–10 s without a receiver that samples much
  faster than 30 fps (roughly 147–294 observations/s for 3.4–6.8 ms slots).
