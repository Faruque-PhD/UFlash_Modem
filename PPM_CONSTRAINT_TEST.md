# 4-PPM constraint test branch

Branch: `ppm-constraint-test` (from `uflash-modem @ c327807`).

## What changed

The verified OOK path is unchanged. This branch only relaxes the timing constraint for the
4-PPM experiment:

- `UflashTx.kt`: a 4-PPM sub-slot is now one full bit period (`35 ms`), not `bitPeriod / 2`.
  Four sub-slots carry two frame bits, so one PPM symbol is `140 ms` and the PPM bit rate is
  `14.2857 bps` at the 35 ms setting.
- `UflashRx.kt`: the PPM receiver uses the same `35 ms` sub-slot duration.
- `MainActivity.kt`: TX estimate/bitrate log reflects the slower PPM symbol rate and the UI
  states that 4-PPM uses 35 ms sub-slots. FEC remains user-selectable; 7/8 is unchanged.

Rationale: at 30 fps the receiver gets one observation every ~33 ms. The original 17 ms PPM
sub-slot left ~24% of frame bits erased, which 7/8 FEC could not repair. With 35 ms sub-slots,
a bright sub-slot is always observed by the rolling shutter and the measured erasure count is 0.

## Verified loopback (KX TX -> BH RX)

Settings on both phones: `4-PPM`, `35 ms`, `7/8 (fast)`.

TX (KX) log:

```text
TX: 980 payload bits -> 1477 on-air bits, ~103.39s @ 14.2857 bps, FEC=7/8 (fast)
TX: 2956 slots @ 35ms/slot, est 103460ms (4-PPM)
TX done in 103429ms
```

RX (BH) log:

```text
PPM preamble lock t=4368666666 score=862
PPM tryDecode ... symbols=739 erasures=0
PPM phase refined by 546us erasures=0
RX decoded frame #1 (980 bits, PPM, lock=862)
```

The decoded payload starts with the expected PRBS bits:

```text
01001111001001110000000101110010...
```

CRC16/RLL/FEC all passed. OOK remains at the original `35 ms`, `1477 slots`, `~51.7 s`
configuration and was not modified.

## Reproduction

1. Install this branch APK on both phones.
2. Set both to `4-PPM`, `35`, `7/8 (fast)`.
3. On BH press `RX start`, then on KX press `TX: Send embedding`.
4. Wait ~104 s. BH should show `decoded 1` and log a 980-bit PPM frame.

Earlier attempt with 17 ms sub-slots failed CRC even after forcing rate-1/2 FEC, so the
sub-slot duration change is the decisive constraint change.
