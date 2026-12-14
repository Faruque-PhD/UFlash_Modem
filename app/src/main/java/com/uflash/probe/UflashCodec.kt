package com.uflash.probe

import kotlin.math.abs
import kotlin.math.pow

/**
 * U-Flash style channel codec.
 *
 * Implements the paper's TX/RLL/PPM + convolutional-code chain in a pure-Kotlin form so it can
 * be unit-tested without an Android device:
 *   payload bits -> convolutional encoder (rate 1/2, K=3) -> puncturing -> 4B5B RLL
 *   -> framing (preamble/START/LEN/DATA/CRC/STOP) -> OOK or 4-PPM symbols
 * The receiver reverses this with soft-decision Viterbi.
 */

// ------------------------------------------------------------------------------------------------
// Framing constants (scaled from the paper's 200 ms bit / 800 ms START / 900 ms STOP design).
// ------------------------------------------------------------------------------------------------
object UflashFrame {
    const val PREAMBLE_BITS = 16
    const val START_BITS = 8      // HIGH marker; 4B5B guarantees <= 4 consecutive ones in data
    const val LEN_BITS = 16
    const val CRC_BITS = 16
    const val STOP_BITS = 8       // LOW marker; 4B5B guarantees <= 3 consecutive zeros in data
    val PREAMBLE: IntArray = IntArray(PREAMBLE_BITS) { if (it % 2 == 0) 1 else 0 }
    // GAP2-friendly preamble: pos0 always ON, pos1 alternates ON/OFF so lock can distinguish
    // a real pos1 slot from the camera dead gap (where pos1 would always read dark).
    // Pattern per 2-bit cycle (pos0,pos1): (1,1),(1,0),(1,1),(1,0),(1,1),(1,0),(1,1),(1,0)
    val PREAMBLE_GAP2: IntArray = IntArray(PREAMBLE_BITS) { i -> if (i % 4 == 1) 0 else 1 }

    val START: IntArray = IntArray(START_BITS) { 1 }
    val STOP: IntArray = IntArray(STOP_BITS) { 0 }
}

// ------------------------------------------------------------------------------------------------
// RLL interface + adaptive selection (paper Sec. 4.5/4.6 style).
// Paper states: d=f(I_amb), k=g(I_amb) (functions/table not specified). We implement a
// configurable mapping and keep fixed 4B5B as the proven default.
// ------------------------------------------------------------------------------------------------
data class RllParams(val d: Int = 0, val k: Int = 4, val name: String = "4B5B")

interface RllCodec {
    val params: RllParams
    fun encode(bits: List<Int>): List<Int>
    fun decodeSoft(soft: List<Int>): Pair<List<Int>, List<Int>>
    /** Encoded length for a body of [inputBits] bits (after padding to codec block). */
    fun encodedLen(inputBits: Int): Int
    /** True when encodedLen is exact/deterministic (block code). False for variable-length stuffing. */
    val fixedLength: Boolean get() = true
}

object AdaptiveRll {
    /**
     * Paper: d=f(I_amb), k=g(I_amb). Exact functions are NOT published.
     * These mappings are INFERRED / experimentally calibrated (do not claim paper-exact).
     * Accounts for camera gamma and Weber brightness sensitivity proxy (paper Eq.15 described).
     */
    @Volatile var gamma: Double = 2.2          // inferred default camera gamma
    @Volatile var weberFraction: Double = 0.02  // inferred Weber fraction (JND proxy)
    @Volatile var iRefLux: Double = 100.0      // inferred reference ambient
    @Volatile var kDark: Int = 6                // inferred k for dark/low ambient
    @Volatile var kMid: Int = 4                 // inferred k for mid ambient
    @Volatile var kBright: Int = 3              // inferred k for bright ambient

    fun paramsForAmbientLux(iAmbLux: Double): RllParams {
        val iAmb = kotlin.math.max(0.0, iAmbLux)
        // Gamma-compressed perceived brightness proxy (Eq.15 concept: gamma/Weber sensitivity).
        val perceived = (iAmb / kotlin.math.max(1.0, iRefLux)).pow(1.0 / kotlin.math.max(0.1, gamma))
        val weberDelta = weberFraction * kotlin.math.max(1.0, iAmb) // Weber sensitivity proxy (inferred, Eq.15 concept)
        // Inferred mapping direction: higher ambient/perceived brightness -> smaller k (shorter max run)
        // to preserve transitions under brightness compression/saturation. d kept 0 (inferred).
        val k = when {
            perceived >= 1.5 || iAmb >= 500.0 -> kBright
            perceived >= 0.7 || iAmb >= 100.0 -> kMid
            else -> kDark
        }.coerceIn(2, 7) // keep < START/STOP run length (8) so markers remain distinguishable
        val d = 0
        return RllParams(d = d, k = k, name = "DK(d=$d,k=$k,amb=${"%.0f".format(iAmb)}lx,g=${"%.2f".format(gamma)},W=${"%.3f".format(weberFraction)},dW=${"%.1f".format(weberDelta)},inferred)")
    }

    fun forAmbientLux(iAmbLux: Double): RllCodec {
        val p = paramsForAmbientLux(iAmbLux)
        return DkRllCodec(p)
    }

    fun byName(name: String, ambientLux: Double = 0.0): RllCodec = when {
        name.startsWith("4B5B") -> Rll4b5bCodec
        name.startsWith("Manchester") -> ManchesterRllCodec
        name.startsWith("Adaptive") || name.startsWith("DK") -> forAmbientLux(ambientLux)
        else -> Rll4b5bCodec
    }
}

object Rll4b5bCodec : RllCodec {
    override val params: RllParams = RllParams(0, 4, "4B5B")
    override fun encode(bits: List<Int>): List<Int> = Rll4b5b.encode(bits)
    override fun decodeSoft(soft: List<Int>): Pair<List<Int>, List<Int>> = Rll4b5b.decodeSoft(soft)
    override fun encodedLen(inputBits: Int): Int = ((inputBits + 3) / 4) * 5
    override val fixedLength: Boolean = true
}

/** Manchester line code: 0->01, 1->10. Max run length k=2, guaranteed transition per bit. */
object ManchesterRllCodec : RllCodec {
    override val params: RllParams = RllParams(0, 2, "Manchester")
    override fun encode(bits: List<Int>): List<Int> {
        val out = ArrayList<Int>(bits.size * 2)
        for (b in bits) {
            if ((b and 1) == 1) { out.add(1); out.add(0) } else { out.add(0); out.add(1) }
        }
        return out
    }
    override fun decodeSoft(soft: List<Int>): Pair<List<Int>, List<Int>> {
        val out = ArrayList<Int>(soft.size / 2)
        val conf = ArrayList<Int>(soft.size / 2)
        var i = 0
        while (i + 2 <= soft.size) {
            val a = soft[i]; val b = soft[i + 1]
            // 1 -> (1,-1), 0 -> (-1,1). score positive => bit 1.
            val score = a - b
            val bit = if (score >= 0) 1 else 0
            out.add(bit)
            val margin = kotlin.math.abs(score) / 2
            conf.add(maxOf(-127, minOf(127, (if (bit == 1) margin else -margin))))
            i += 2
        }
        return Pair(out, conf)
    }
    override fun encodedLen(inputBits: Int): Int = inputBits * 2
    override val fixedLength: Boolean = true
}

/**
 * Genuine (d,k) run-length constrained codec (max-run k enforced by bit stuffing; d supported as 0).
 * Paper specifies d=f(Iamb),k=g(Iamb) but does not publish f/g; d/k are configurable/inferred.
 * Variable-length: encodedLen is a worst-case bound (used only for budgeting); RX uses LEN/STOP logic.
 */
class DkRllCodec(
    override val params: RllParams,
) : RllCodec {
    override val fixedLength: Boolean = false

    override fun encode(bits: List<Int>): List<Int> {
        require(params.k >= 2) { "k must be >=2" }
        require(params.d == 0) { "Only d=0 is supported by this bit-stuffing (d,k) codec (d=${params.d}); d>0 requires block/sequence code (not implemented)." }
        val out = ArrayList<Int>(bits.size + bits.size / params.k + 4)
        var run = 0
        var last = -1
        for (raw in bits) {
            val b = raw and 1
            if (last != -1 && b == last && run >= params.k) {
                val stuffed = 1 - b
                out.add(stuffed)
                last = stuffed
                run = 1
            }
            out.add(b)
            run = if (b == last) run + 1 else 1
            last = b
        }
        return out
    }

    override fun decodeSoft(soft: List<Int>): Pair<List<Int>, List<Int>> {
        val out = ArrayList<Int>(soft.size)
        val conf = ArrayList<Int>(soft.size)
        var run = 0
        var last = -1
        var i = 0
        while (i < soft.size) {
            val s = soft[i]
            val b = if (s >= 0) 1 else 0
            if (last != -1 && b == last && run >= params.k) {
                // stuffed bit: drop it (it was inserted to break max run)
                i++
                last = b
                run = 1
                continue
            }
            out.add(b)
            conf.add(maxOf(-127, minOf(127, s)))
            run = if (b == last) run + 1 else 1
            last = b
            i++
        }
        return Pair(out, conf)
    }

    override fun encodedLen(inputBits: Int): Int {
        val stuffed = if (params.k > 0) (inputBits + params.k - 1) / params.k else 0
        return inputBits + stuffed
    }
}

// ------------------------------------------------------------------------------------------------
// 4B5B run-length-limited line code (100BASE-TX). Guarantees max 3 consecutive zeros and
// max 4 consecutive ones, so the 8-bit START/STOP markers can never appear in the payload.
// ------------------------------------------------------------------------------------------------
object Rll4b5b {
    private val ENC = intArrayOf(
        0b11110, 0b01001, 0b10100, 0b10101,
        0b01010, 0b01011, 0b01110, 0b01111,
        0b10010, 0b10011, 0b10110, 0b10111,
        0b11010, 0b11011, 0b11100, 0b11101
    )
    private val DEC = IntArray(32) { -1 }.apply { ENC.forEachIndexed { n, c -> this[c] = n } }

    /** Input length must be a multiple of 4 (caller pads). */
    fun encode(bits: List<Int>): List<Int> {
        require(bits.size % 4 == 0) { "4B5B needs a multiple of 4 bits" }
        val out = ArrayList<Int>(bits.size / 4 * 5)
        var i = 0
        while (i < bits.size) {
            var n = 0
            for (j in 0..3) n = (n shl 1) or (bits[i + j] and 1)
            val code = ENC[n]
            for (s in 4 downTo 0) out.add((code shr s) and 1)
            i += 4
        }
        return out
    }

    /** Returns decode result plus count of invalid symbols. */
    fun decode(bits: List<Int>): Pair<List<Int>, Int> {
        val out = ArrayList<Int>(bits.size / 5 * 4)
        var bad = 0
        var i = 0
        while (i + 5 <= bits.size) {
            var code = 0
            for (j in 0..4) code = (code shl 1) or (bits[i + j] and 1)
            val n = DEC[code]
            if (n < 0) bad++ else for (s in 3 downTo 0) out.add((n shr s) and 1)
            i += 5
        }
        return Pair(out, bad)
    }

    /**
     * As [decode], but an invalid 5-bit symbol is replaced by the nearest valid codeword when it
     * is within 2 bits. Short-bit-period camera captures have a few single-bit 0->1 errors from
     * adjacent LED strips; rejecting the whole frame on those is too strict, and the CRC still
     * verifies the corrected result.
     */
    fun decodeCorrected(bits: List<Int>): Pair<List<Int>, Int> {
        val out = ArrayList<Int>(bits.size / 5 * 4)
        var uncorrectable = 0
        var i = 0
        while (i + 5 <= bits.size) {
            var code = 0
            for (j in 0..4) code = (code shl 1) or (bits[i + j] and 1)
            var n = DEC[code]
            if (n < 0) {
                var bestD = 5
                for (candidate in ENC.indices) {
                    var d = 0
                    for (j in 0..4) d += if (((ENC[candidate] shr (4 - j)) and 1) != ((code shr (4 - j)) and 1)) 1 else 0
                    if (d < bestD) { bestD = d; n = candidate }
                }
                if (bestD > 2) { uncorrectable++; n = -1 }
            }
            if (n >= 0) for (s in 3 downTo 0) out.add((n shr s) and 1)
            i += 5
        }
        return Pair(out, uncorrectable)
    }

    /**
     * Maximum-likelihood 4B5B decode from soft values. Returns hard body bits and a soft value
     * per bit whose magnitude is the cost gap to the runner-up codeword, so the Viterbi stage can
     * repair the occasional group that was decoded to the wrong *valid* codeword.
     */
    fun decodeSoft(soft: List<Int>): Pair<List<Int>, List<Int>> {
        val out = ArrayList<Int>(soft.size / 5 * 4)
        val softOut = ArrayList<Int>(soft.size / 5 * 4)
        var i = 0
        while (i + 5 <= soft.size) {
            val costs = LongArray(16)
            for (candidate in ENC.indices) {
                var cost = 0L
                for (j in 0..4) {
                    val b = (ENC[candidate] shr (4 - j)) and 1
                    val s = soft[i + j]
                    // s == 0 means "no camera observation"; it must be neutral, not a weak 1.
                    cost += when {
                        s == 0 -> 0L
                        s > 0 -> if (b == 0) s.toLong() + 1 else 0L
                        else -> if (b == 1) (-s).toLong() else 0L
                    }
                }
                costs[candidate] = cost
            }
            // Soft MAP per data bit: min cost of all codewords carrying a 1 vs a 0.
            // 4B5B has codewords one bit apart, so with an erasure the two can tie; emitting
            // an erasure (soft 0) is far better than guessing, because the Viterbi stage
            // resolves it from the convolutional parity instead.
            val cost1 = LongArray(4) { Long.MAX_VALUE }
            val cost0 = LongArray(4) { Long.MAX_VALUE }
            for (candidate in ENC.indices) {
                for (s in 0..3) {
                    // The decoded nibble is the codeword *index*, not its 4 low bits.
                    val b = (candidate shr (3 - s)) and 1
                    if (b == 1) cost1[s] = minOf(cost1[s], costs[candidate])
                    else cost0[s] = minOf(cost0[s], costs[candidate])
                }
            }
            for (s in 0..3) {
                when {
                    cost1[s] < cost0[s] -> {
                        out.add(1)
                        softOut.add(minOf(127L, cost0[s] - cost1[s]).toInt())
                    }
                    cost0[s] < cost1[s] -> {
                        out.add(0)
                        softOut.add(-minOf(127L, cost1[s] - cost0[s]).toInt())
                    }
                    else -> { out.add(0); softOut.add(0) }
                }
            }
            i += 5
        }
        return Pair(out, softOut)
    }
}

// ------------------------------------------------------------------------------------------------
// Convolutional code K=3, rate 1/2, generators g1=7 (111), g2=5 (101), with puncturing.
// ------------------------------------------------------------------------------------------------
// ------------------------------------------------------------------------------------------------
// 4-PPM mapping (paper Sec. 4.6 / Eq.16-17 style).
// Nominal slot centers are 0,50,100,150 ns (paper); actual Android flashlight timing is ms-scale.
// β_i = (t̂_i + t̂_{i+1})/2 gives slot boundaries when per-color delays are known.
// ------------------------------------------------------------------------------------------------
object Ppm4 {
    const val SLOTS = 4
    data class SlotBoundary(val b01Ns: Double, val b12Ns: Double, val b23Ns: Double)
    /** Paper Eq.17: β_i = (t̂_i + t̂_{i+1}) / 2. */
    fun boundariesNs(tHatNs: DoubleArray): SlotBoundary {
        require(tHatNs.size == 4)
        return SlotBoundary((tHatNs[0]+tHatNs[1])/2.0,(tHatNs[1]+tHatNs[2])/2.0,(tHatNs[2]+tHatNs[3])/2.0)
    }
    fun mapBitsToSlots(bits: List<Int>): List<Int> {
        val out = ArrayList<Int>((bits.size + 1) / 2)
        var i = 0
        while (i < bits.size) {
            val sym = ((bits[i] and 1) shl 1) or (if (i + 1 < bits.size) bits[i + 1] and 1 else 0)
            out.add(sym and 3); i += 2
        }
        return out
    }
    fun demapSlotsToBits(slots: List<Int>): List<Int> {
        val out = ArrayList<Int>(slots.size * 2)
        for (s in slots) { out.add((s shr 1) and 1); out.add(s and 1) }
        return out
    }
    /** Soft demap from 4 slot confidences (higher = more likely ON). Returns 2 soft bits [-127..127]. */
    fun softDemap(slotScores: IntArray): IntArray {
        require(slotScores.size == 4)
        val b0 = (maxOf(slotScores[2], slotScores[3]) - maxOf(slotScores[0], slotScores[1])).coerceIn(-127, 127)
        val b1 = (maxOf(slotScores[1], slotScores[3]) - maxOf(slotScores[0], slotScores[2])).coerceIn(-127, 127)
        return intArrayOf(b0, b1)
    }

    /**
     * Dispersion-aware slot adjustment (paper Sec 4.5/4.6, Eq.17 boundary concept).
     * Applies inferred/calibrated per-slot timing offsets by reweighting slot scores.
     * Without per-channel RGB samples we approximate by shifting confidence toward adjacent slot
     * when offset indicates boundary moved; offsets are inferred (paper does not publish values).
     */
    fun adjustScoresByDispersion(slotScores: IntArray, slotOffsetNs: LongArray, subNs: Long): IntArray {
        if (slotOffsetNs.size != 4 || subNs <= 0L) return slotScores
        if (slotOffsetNs.all { it == 0L }) return slotScores
        val out = slotScores.copyOf()
        for (i in 0..3) {
            val shift = slotOffsetNs[i].toDouble() / subNs.toDouble()
            if (shift == 0.0) continue
            val j = when {
                shift > 0 -> minOf(3, i + 1)
                else -> maxOf(0, i - 1)
            }
            val delta = (kotlin.math.abs(shift) * (slotScores[i] - slotScores[j]) * 0.25).toInt()
            out[i] = (out[i] - delta).coerceIn(-32767, 32767)
            out[j] = (out[j] + delta).coerceIn(-32767, 32767)
        }
        return out
    }
}

// ------------------------------------------------------------------------------------------------
// Burst-aware Viterbi metric helper (paper Eq.25-27 style, configurable; paper omits exact formula).
// ------------------------------------------------------------------------------------------------
/** Inferred/tunable parameters for published burst-weight form w1=1+alpha*p_b, w2=1+beta*L_b. */
data class BurstMetricConfig(
    val alpha: Double = 1.0,      // inferred/tunable (paper gives form, not alpha)
    val beta: Double = 0.25,      // inferred/tunable
    val window: Int = 16,         // inferred/tunable estimation window
    val unreliableAbs: Int = 20,  // inferred/tunable soft-confidence threshold
    val enabled: Boolean = true
)

object BurstMetric {
    /** Published weight form (as provided): w1 = 1 + alpha*p_b, w2 = 1 + beta*L_b. */
    fun weightsFromBurstStats(
        burstProbability: Double,
        avgBurstLen: Double,
        alpha: Double = 1.0,
        beta: Double = 0.25
    ): Pair<Double, Double> {
        val p = burstProbability.coerceIn(0.0, 1.0)
        val l = avgBurstLen.coerceAtLeast(0.0)
        val w1 = 1.0 + alpha * p
        val w2 = 1.0 + beta * l
        return Pair(w1, w2)
    }

    /**
     * Estimate burst probability and average burst length from soft decisions.
     * Unreliable positions are erasures/low-confidence samples (|soft| <= unreliableAbs).
     * Returns (p_b, L_b, per-index weight multiplier for Viterbi branch metric).
     */
    fun estimate(
        soft: IntArray,
        cfg: BurstMetricConfig = BurstMetricConfig()
    ): Triple<Double, Double, DoubleArray> {
        val n = soft.size
        if (n == 0) return Triple(0.0, 0.0, DoubleArray(0))
        val unreliable = BooleanArray(n) { kotlin.math.abs(soft[it]) <= cfg.unreliableAbs }
        var unreliableCount = 0
        var bursts = 0
        var burstLenSum = 0
        var i = 0
        while (i < n) {
            if (unreliable[i]) {
                var len = 0
                while (i < n && unreliable[i]) { len++; i++ }
                bursts++
                burstLenSum += len
                unreliableCount += len
            } else i++
        }
        val pB = unreliableCount.toDouble() / n.toDouble()
        val lB = if (bursts > 0) burstLenSum.toDouble() / bursts.toDouble() else 0.0
        val (w1, w2) = weightsFromBurstStats(pB, lB, cfg.alpha, cfg.beta)
        // Inferred application: down-weight unreliable/bursty observations so Viterbi relies more on
        // reliable parity observations. Exact paper combination not specified.
        val weights = DoubleArray(n) { 1.0 }
        if (!cfg.enabled) return Triple(pB, lB, weights)
        i = 0
        while (i < n) {
            if (unreliable[i]) {
                val start = i
                var len = 0
                while (i < n && unreliable[i]) { len++; i++ }
                val localW = if (len >= 2) (1.0 / w2) else (1.0 / w1)
                for (j in start until start + len) weights[j] = localW.coerceIn(0.05, 1.0)
            } else {
                weights[i] = 1.0
                i++
            }
        }
        return Triple(pB, lB, weights)
    }
}

class ConvCodec(private val puncture: IntArray) {
    init { require(puncture.isNotEmpty()) }
    private val kept get() = puncture.count { it != 0 }

    /** Encode bits, flushing a 2-zero tail. */
    fun encode(bits: List<Int>): List<Int> {
        var s1 = 0
        var s2 = 0
        val out = ArrayList<Int>()
        var pi = 0
        fun emit(o: Int, idx: Int) {
            if (puncture[idx % puncture.size] != 0) out.add(o)
        }
        fun step(b: Int) {
            val g1 = b xor s1 xor s2
            val g2 = b xor s2
            s2 = s1; s1 = b
            emit(g1, pi++); emit(g2, pi++)
        }
        bits.forEach { step(it and 1) }
        repeat(2) { step(0) }
        return out
    }

    fun encodedLength(infoBits: Int): Int = (infoBits + 2) * kept * 2 / puncture.size +
        if (((infoBits + 2) * 2 * kept) % puncture.size == 0) 0 else 1

    /**
     * Soft-decision Viterbi decode. soft[i] in [-127, 127], 0 = erasure (punctured slot).
     * Inserts zero-metric placeholders at punctured positions, then runs a 4-state trellis.
     * Burst-aware weighting (published form): w1=1+alpha*p_b, w2=1+beta*L_b estimated from soft decisions.
     * Application of weights to branch metric is inferred (paper gives weight form, not full formula).
     */
    fun decode(soft: IntArray, infoBits: Int, burstCfg: BurstMetricConfig = BurstMetricConfig()): List<Int> {
        val unpuncturedLen = (infoBits + 2) * 2
        val expanded = IntArray(unpuncturedLen)
        var p = 0
        for (k in 0 until unpuncturedLen) {
            if (puncture[k % puncture.size] != 0) {
                expanded[k] = if (p < soft.size) soft[p] else 0
                p++
            }
        }

        val (_, _, weights) = BurstMetric.estimate(expanded, burstCfg)

        val nStates = 4
        val inf = 1_000_000
        val steps = infoBits + 2
        val metrics = IntArray(nStates) { inf }
        metrics[0] = 0
        val back = Array(steps) { IntArray(nStates) { -1 } }

        for (t in 0 until steps) {
            val next = IntArray(nStates) { inf }
            val nextBack = IntArray(nStates) { -1 }
            for (state in 0 until nStates) {
                val m = metrics[state]
                if (m >= inf) continue
                val s1 = state shr 1
                val s2 = state and 1
                for (b in 0..1) {
                    val g1 = b xor s1 xor s2
                    val g2 = b xor s2
                    val ns = (b shl 1) or s1
                    val idx = t * 2
                    var bm = 0.0
                    if (idx < expanded.size) {
                        val w = if (idx < weights.size) weights[idx] else 1.0
                        bm += w * (if (g1 == 1) expanded[idx] else -expanded[idx])
                    }
                    if (idx + 1 < expanded.size) {
                        val w = if (idx + 1 < weights.size) weights[idx + 1] else 1.0
                        bm += w * (if (g2 == 1) expanded[idx + 1] else -expanded[idx + 1])
                    }
                    val nm = m - bm.toInt()
                    if (nm < next[ns]) { next[ns] = nm; nextBack[ns] = state }
                }
            }
            for (s in 0 until nStates) { metrics[s] = next[s]; back[t][s] = nextBack[s] }
        }

        var cur = 0
        for (s in 1 until nStates) if (metrics[s] < metrics[cur]) cur = s
        val out = IntArray(steps)
        for (t in steps - 1 downTo 0) {
            val prev = back[t][cur]
            out[t] = cur shr 1
            cur = if (prev < 0) 0 else prev
        }
        return out.take(infoBits).toList()
    }

    val rate: Double get() = puncture.size / (2.0 * kept)

    companion object {
        val RATE_HALF = intArrayOf(1, 1)                 // 1/2
        val RATE_TWO_THIRDS = intArrayOf(1, 1, 1, 0)     // 2/3
        val RATE_THREE_QUARTERS = intArrayOf(1, 1, 0)    // 3/4
        val RATE_SEVEN_EIGHTHS = intArrayOf(1, 1, 0, 1, 1, 0, 0) // 7/8
    }
}

// ------------------------------------------------------------------------------------------------
// CRC-16/CCITT-FALSE
// ------------------------------------------------------------------------------------------------
object Crc16 {
    fun compute(bits: List<Int>): Int {
        var crc = 0xFFFF
        for (b in bits) {
            val mix = ((crc shr 8) xor (b and 1)) and 0xFF
            crc = ((crc shl 8) and 0xFFFF) xor TABLE[mix]
        }
        return crc and 0xFFFF
    }
    private val TABLE = IntArray(256) { i ->
        var c = i shl 8
        repeat(8) { c = if ((c and 0x8000) != 0) ((c shl 1) xor 0x1021) and 0xFFFF else (c shl 1) and 0xFFFF }
        c
    }
    fun toBits(value: Int): IntArray = IntArray(16) { (value shr (15 - it)) and 1 }
    fun fromBits(bits: List<Int>, offset: Int): Int {
        var v = 0
        for (i in 0..15) v = (v shl 1) or (bits[offset + i] and 1)
        return v
    }
}

// ------------------------------------------------------------------------------------------------
// Block interleaver for the rolling-shutter channel.
//
// This camera reads out for ~20.6 ms of every 33 ms frame, so ~6 consecutive 2 ms LED slots are
// unobservable at each frame boundary. A K=3 Viterbi decoder cannot span a 6-bit erasure burst.
// Writing the RLL line row-wise and reading it column-wise spreads one burst into widely separated
// erasures, which the existing FEC can repair. Only RS-OOK enables it; legacy modes are untouched.
// ------------------------------------------------------------------------------------------------
object RsInterleaver {
    private const val ROWS = 16

    /** Indices of the line bits in transmission order. */
    private fun order(n: Int): IntArray {
        val cols = (n + ROWS - 1) / ROWS
        val out = ArrayList<Int>(n)
        for (col in 0 until cols) {
            var row = 0
            while (row < ROWS) {
                val i = row * cols + col
                if (i < n) out.add(i)
                row++
            }
        }
        return out.toIntArray()
    }

    fun interleave(bits: List<Int>): List<Int> {
        val idx = order(bits.size)
        return List(bits.size) { bits[idx[it]] }
    }

    fun deinterleave(bits: List<Int>): List<Int> {
        val idx = order(bits.size)
        val out = MutableList(bits.size) { 0 }
        for (j in bits.indices) out[idx[j]] = bits[j]
        return out
    }
}

// ------------------------------------------------------------------------------------------------
// Frame build / parse.
// On-air bit order: PREAMBLE | START(1) | LEN(16) | PUNCTURED CONV | RLL | CRC(16) | STOP(0)
// Note: RLL is applied to [LEN + conv payload + CRC], so the line code protects the whole body.
// ------------------------------------------------------------------------------------------------
object UflashLink {
    data class TxConfig(val payloadBits: Int, val puncturing: IntArray, val modulation: String)

    /** Reason the most recent parseFrameSoft call failed; useful for RX diagnostics. */
    var lastFailure: String = ""
    private fun fail(reason: String): Pair<List<Int>, Int>? {
        lastFailure = reason
        return null
    }

    fun padToMultipleOf4(bits: List<Int>): List<Int> {
        val out = bits.toMutableList()
        while (out.size % 4 != 0) out.add(0)
        return out
    }

    /** Build the full on-air bit stream for one 980-bit (or any length) embedding. */
    fun buildFrame(
        payload: List<Int>, puncturing: IntArray, interleaved: Boolean = false, gap2: Boolean = false,
        rll: RllCodec = Rll4b5bCodec
    ): List<Int> {
        val conv = ConvCodec(puncturing).encode(payload)
        val len = payload.size
        val body = ArrayList<Int>(16 + conv.size + 16)
        for (b in Crc16.toBits(len)) body.add(b)
        body.addAll(conv)
        for (b in Crc16.toBits(Crc16.compute(conv))) body.add(b)
        val padded = padToMultipleOf4(body)
        val line = rll.encode(padded)
        val frame = ArrayList<Int>()
        frame.addAll((if (gap2) UflashFrame.PREAMBLE_GAP2 else UflashFrame.PREAMBLE).asList())
        frame.addAll(UflashFrame.START.asList())
        frame.addAll(if (interleaved) RsInterleaver.interleave(line) else line)
        frame.addAll(UflashFrame.STOP.asList())
        return frame
    }

    /** Parse a hard-decision bit stream (used by unit tests / clean channels). */
    fun parseFrame(raw: List<Int>, puncturing: IntArray, rll: RllCodec = Rll4b5bCodec): Pair<List<Int>, Int>? =
        parseFrameSoft(raw.map { if (it == 1) 100 else -100 }, puncturing, rll = rll)

    /**
     * Parse a soft bit stream. soft[i] in [-127, 127], 0 = erasure (no camera rows covered it).
     * START/STOP markers use confident thresholds so erasures cannot create false markers.
     */
    fun parseFrameSoft(
        soft: List<Int>, puncturing: IntArray, expectedBits: Int = -1,
        knownStart: Int = -1, knownStop: Int = -1, interleaved: Boolean = false,
        rll: RllCodec = Rll4b5bCodec,
        burstCfg: BurstMetricConfig = BurstMetricConfig()
    ): Pair<List<Int>, Int>? {
        val hi = 40
        val lo = -40
        // A 30 fps camera observes only ~1 of every 1.1 short slots, so an erasure inside a
        // marker run is common. When the receiver has locked the preamble it already knows
        // exactly where START and STOP are; use those indices instead of searching for runs.
        var start = knownStart
        if (start < 0) {
            start = -1
            var run = 0
            for (i in soft.indices) {
                if (soft[i] >= hi) { run++; if (run == UflashFrame.START_BITS) { start = i - run + 1; break } }
                else run = 0
            }
            if (start < 0) return fail("no START")
        }
        val bodyStart = start + UflashFrame.START_BITS
        var stopRunStart = knownStop
        if (stopRunStart < 0) {
            // Prefer deriving STOP from the LEN field at the head of the RLL body. Searching for
            // an 8-confident-LOW run is fragile on camera data: one noise-high at the STOP edge
            // moves the detected run many slots later, which then mis-decodes LEN and the CRC.
            // LEN is 16 bits = four 5-bit 4B5B groups, independent of where STOP is.
            // Only for fixed-length RLL where encodedLen is exact; variable-length stuffing makes
            // LEN-derived stop position ambiguous (encodedLen is worst-case bound).
            var lenDerived = false
            if (rll.fixedLength) {
                val probeGroups = 4 // decode first 16 body bits (LEN)
                val probeSoftLen = rll.encodedLen(probeGroups * 4)
                if (bodyStart + probeSoftLen <= soft.size) {
                    val peek = rll.decodeSoft(soft.subList(bodyStart, bodyStart + probeSoftLen)).first
                    if (peek.size >= 4) {
                        val len = Crc16.fromBits(peek, 0)
                        if (len in 1..4096) {
                            lenDerived = true
                            val convLen = ConvCodec(puncturing).encodedLength(len)
                            val bodyLen = UflashFrame.LEN_BITS + convLen + UflashFrame.CRC_BITS
                            val paddedBodyLen = ((bodyLen + 3) / 4) * 4
                            val lineLen = rll.encodedLen(paddedBodyLen)
                            val derived = bodyStart + lineLen
                            if (derived <= soft.size - UflashFrame.STOP_BITS) stopRunStart = derived
                        }
                    }
                }
                if (lenDerived && stopRunStart < 0) return fail("truncated STOP")
            }
        }
        if (stopRunStart < 0) {
            // Fallback for a corrupted LEN field: find the first 8-confident-LOW run.
            stopRunStart = -1
            var run = 0
            for (i in bodyStart until soft.size) {
                if (soft[i] <= lo) {
                    if (run == 0) stopRunStart = i
                    run++
                    if (run == UflashFrame.STOP_BITS) break
                } else run = 0
            }
            if (stopRunStart < 0 || stopRunStart <= bodyStart) return fail("no STOP")
        }
        if (stopRunStart + UflashFrame.STOP_BITS > soft.size) return fail("truncated STOP")

        var lastDetail = ""
        for (z in 0..3) {
            val stop = stopRunStart + z
            if (stop + UflashFrame.STOP_BITS > soft.size) break
            if ((stop until stop + UflashFrame.STOP_BITS).any { soft[it] >= hi }) continue

            val lineSoft = ArrayList<Int>()
            for (i in bodyStart until stop) lineSoft.add(soft[i])
            val line = if (interleaved) RsInterleaver.deinterleave(lineSoft) else lineSoft
            val (body, bodySoft) = rll.decodeSoft(line)
            val badRll = 0
            lastDetail = "z=$z rll=${rll.params.name} badRll=$badRll body=${body.size}"
            if (body.size < 32) continue
            val len = Crc16.fromBits(body, 0)
            val infoBits = if (expectedBits > 0) expectedBits else len
            lastDetail += " len=$len info=$infoBits"
            if (expectedBits <= 0 && (len <= 0 || len > 4096)) continue
            val convLen = ConvCodec(puncturing).encodedLength(infoBits)
            lastDetail += " convLen=$convLen"
            if (convLen <= 0 || body.size < 16 + convLen + 16) continue
            val gotCrc = Crc16.fromBits(body, 16 + convLen)
            // Let Viterbi use the RLL confidence to repair groups that mapped to the wrong
            // valid codeword, then verify by re-encoding the recovered payload.
            val softConv = IntArray(convLen) { bodySoft[16 + it] }
            val payload = ConvCodec(puncturing).decode(softConv, infoBits, burstCfg)
            val reencoded = ConvCodec(puncturing).encode(payload)
            lastDetail += " crc=${Crc16.compute(reencoded).toString(16)}/${gotCrc.toString(16)}"
            if (Crc16.compute(reencoded) != gotCrc) continue

            UflashLink.lastFailure = ""
            return Pair(payload, badRll)
        }
        return fail("body/LEN/CRC rejected (start=$start stopRun=$stopRunStart) $lastDetail")
    }
}

/** Deterministic pseudo-random 980-bit embedding for loopback testing. */
object Prbs {
    fun bits(n: Int, seed: Int = 0xACE1): List<Int> {
        var reg = seed and 0xFFFF
        val out = ArrayList<Int>(n)
        repeat(n) {
            val bit = ((reg shr 0) xor (reg shr 2) xor (reg shr 4) xor (reg shr 15)) and 1
            out.add(bit)
            reg = (reg shr 1) or (bit shl 15)
        }
        return out
    }
}
