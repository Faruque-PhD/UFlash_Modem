package com.uflash.probe

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Process
import java.util.concurrent.locks.LockSupport

/**
 * U-Flash optical transmitter.
 *
 * Drives the rear flashlight with absolute-reference timing, so timing jitter does not
 * accumulate across a long frame. Supports the paper's two modulations:
 *   - OOK / RS-OOK: bit 1 = torch ON for one slot, bit 0 = OFF. RS-OOK uses short
 *             slots (~2 ms) that the receiver samples as rolling-shutter stripes.
 *   - 4-PPM: two bits select one of four time slots; exactly one slot is ON
 *             (combats chromatic dispersion; needs 2x the slot toggles/s of OOK)
 */
class UflashTx(ctx: Context, private val log: (String) -> Unit) {
    private val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    @Volatile var cancel = false
    @Volatile var running = false

    fun flashCameraId(): String? = cm.cameraIdList.firstOrNull {
        val c = cm.getCameraCharacteristics(it)
        c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
            c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
    }

    @SuppressLint("MissingPermission")
    fun transmit(
        bits: List<Int>, bitPeriodMs: Long, modulation: String,
        onProgress: (Int, Int) -> Unit,
        resetCancel: Boolean = true,
        framePeriodNs: Long = 33_333_333L,
        phaseOffsetNs: Long = 0L
    ): Long {
        if (resetCancel) cancel = false
        val id = flashCameraId() ?: run { log("No back camera with flash found"); return 0L }
        running = true
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

        val gap2 = modulation == "RS-GAP2"
        // Build the ON/OFF slot stream the torch will actually follow.
        // OOK: one slot per bit. 4-PPM experiment: two bits -> one of four sub-slots, each
        // sub-slot is one full bit period so a 30 fps camera sees every sub-slot. This halves
        // the PPM bit rate but removes the erasures that broke 17 ms PPM sub-slots.
        val slotMs: Long
        val slots: List<Int>
        if (modulation == "4-PPM") {
            slotMs = maxOf(1L, bitPeriodMs)
            val out = ArrayList<Int>(bits.size * 2)
            var i = 0
            while (i < bits.size) {
                val sym = ((bits[i] shl 1) or (if (i + 1 < bits.size) bits[i + 1] else 0)) and 3
                for (s in 0..3) out.add(if (s == sym) 1 else 0)
                i += 2
            }
            slots = out
        } else {
            slotMs = bitPeriodMs
            slots = bits
        }
        // Stable RS-OOK 1sym/frame: use actual 30fps frame period to avoid TX/RX clock drift.
        val slotNsOverride = if (modulation == "RS-OOK" && bitPeriodMs in 30L..34L) 33_333_333L else slotMs * 1_000_000L

        fun slotTimeNs(i: Int): Long {
            if (!gap2) return i.toLong() * slotNsOverride
            val cycle = i / 2
            val pos = i % 2
            val t = cycle.toLong() * framePeriodNs + phaseOffsetNs + pos.toLong() * slotMs * 1_000_000L
            // Keep non-negative; phaseOffset can be used to rotate alignment across repeats.
            return if (t >= 0L) t else 0L
        }

        val startNs = System.nanoTime() + 100_000_000L
        val totalMs = if (gap2) {
            (logicalSpanNs(slots.size, slotMs * 1_000_000L, framePeriodNs) / 1_000_000L)
        } else (slots.size.toLong() * slotNsOverride) / 1_000_000L
        val gapMs = if (gap2) (framePeriodNs / 1_000_000L - 2 * slotMs) else 0L
        val slotLabel = if (slotNsOverride % 1_000_000L == 0L) "${slotNsOverride / 1_000_000L}ms" else "${slotNsOverride / 1_000_000.0}ms"
        log("TX: ${slots.size} slots @ $slotLabel/slot, est ${totalMs}ms (${modulation}" +
            (if (gap2) ", gap2 cycle=${2 * slotMs + gapMs}ms gap=${gapMs}ms phase=${phaseOffsetNs/1_000_000}ms" else "") + ")")

        var lastState = false
        fun setTorch(on: Boolean) {
            // Always issue the command; dedup can hide missed/stale torch state across calls.
            try { cm.setTorchMode(id, on) } catch (e: Exception) { log("torch error: ${e.message}") }
            lastState = on
        }
        fun sleepUntil(t: Long) {
            while (true) {
                val rem = t - System.nanoTime()
                if (rem <= 0) return
                if (rem > 300_000L) LockSupport.parkNanos(rem - 200_000L)
            }
        }

        try {
            for (i in slots.indices) {
                if (cancel) break
                sleepUntil(startNs + slotTimeNs(i))
                setTorch(slots[i] == 1)
                // In GAP2 the 2nd slot of each cycle is followed by an idle gap; force OFF so the
                // gap is truly dark (otherwise the previous slot value leaks into the gap).
                if (gap2 && (i % 2 == 1)) {
                    sleepUntil(startNs + slotTimeNs(i) + slotMs * 1_000_000L)
                    setTorch(false)
                }
                if (i % 16 == 0) onProgress(i, slots.size)
            }
            // Hold last slot duration then turn off (so last symbol has full width).
            if (!cancel && slots.isNotEmpty()) {
                val lastEnd = startNs + slotTimeNs(slots.size - 1) + slotNsOverride
                sleepUntil(lastEnd)
                setTorch(false)
            }
        } finally {
            running = false
            setTorch(false)
            try { cm.setTorchMode(id, false) } catch (e: Exception) {}
        }
        onProgress(slots.size, slots.size)
        return (System.nanoTime() - startNs) / 1_000_000L
    }

    private fun logicalSpanNs(count: Int, slotNs: Long, framePeriodNs: Long): Long {
        if (count <= 0) return 0L
        val last = count - 1
        return (last / 2).toLong() * framePeriodNs + (last % 2).toLong() * slotNs + slotNs
    }
}
