package com.uflash.probe

/**
 * Receiver measurements persisted to the session log while RX is active.
 *
 * "BER" is only valid when the receiver has a reference payload (the deterministic PRBS
 * pattern or the same text/hex payload configured on both phones). "PER" is a decode-attempt
 * packet error rate: failed frame-decode attempts divided by all frame-decode attempts. It is
 * not an end-to-end sent-packet count, because the link has no per-frame sequence number.
 * "SNR" is an optical luma estimate, not an RF SNR: it compares the LED on/off luma separation
 * with the noise measured from dark rows in the same camera frame.
 */
data class RxLinkMetrics(
    val fps: Double,
    val threshold: Double,
    val contrastPct: Double,
    val lumaLo: Double,
    val lumaHi: Double,
    val lumaSwing: Double,
    val noiseSigma: Double,
    val snrDbEst: Double,
    val softBits: Int,
    val erasures: Int,
    val erasureRate: Double,
    val decodeAttempts: Long,
    val decodeFailures: Long,
    val decodedFrames: Long,
    val perAttempt: Double?,
    val ber: Double?,
    val bitErrors: Int,
    val bitsCompared: Int,
    val skewMs: Double,
    val rowNs: Double,
    val lockScore: Int,
    val lastFailure: String
)
