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
        resetCancel: Boolean = true
    ): Long {
        if (resetCancel) cancel = false
        val id = flashCameraId() ?: run { log("No back camera with flash found"); return 0L }
        running = true
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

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

        val startNs = System.nanoTime() + 100_000_000L
        val totalMs = slots.size * slotMs
        log("TX: ${slots.size} slots @ ${slotMs}ms/slot, est ${totalMs}ms (${modulation})")

        var lastState = false
        fun setTorch(on: Boolean) {
            if (on != lastState) {
                try { cm.setTorchMode(id, on) } catch (e: Exception) { log("torch error: ${e.message}") }
                lastState = on
            }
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
                sleepUntil(startNs + i * slotMs * 1_000_000L)
                setTorch(slots[i] == 1)
                if (i % 16 == 0) onProgress(i, slots.size)
            }
        } finally {
            running = false
            setTorch(false)
            try { cm.setTorchMode(id, false) } catch (e: Exception) {}
        }
        onProgress(slots.size, slots.size)
        return (System.nanoTime() - startNs) / 1_000_000L
    }
}
