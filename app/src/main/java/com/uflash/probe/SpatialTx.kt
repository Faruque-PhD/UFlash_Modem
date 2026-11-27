package com.uflash.probe

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import java.util.concurrent.locks.LockSupport

/**
 * Experimental spatial-modulation transmitter.
 *
 * Instead of toggling the flashlight, this draws [bars] horizontal white/black stripes on the
 * TX screen. One frame bit per stripe is displayed for exactly one camera frame (~33 ms at 30
 * fps), so a 30 fps receiver reads 4 or 8 on-air bits per frame. The bit stream is the same
 * OOK frame (preamble/START/LEN/FEC/CRC/STOP), just serialized N bits per frame instead of
 * 1 bit per 35 ms slot.
 */
class SpatialTx(
    private val activity: Activity,
    private val log: (String) -> Unit
) {
    @Volatile var cancel = false

    private var overlay: BarsView? = null
    private var oldBrightness = -1f
    private var oldFlags = 0

    private inner class BarsView : View(activity) {
        private val white = Paint().apply { color = Color.WHITE; style = Paint.Style.FILL }
        private val black = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }
        private var bits = BooleanArray(8)

        fun setWord(word: Int, n: Int) {
            if (bits.size != n) bits = BooleanArray(n)
            // Bar 0 is the top band; bit 0 of the word is transmitted first.
            for (i in 0 until n) bits[i] = ((word shr (n - 1 - i)) and 1) == 1
        }

        fun setOneHot(bar: Int, n: Int) {
            if (bits.size != n) bits = BooleanArray(n)
            for (i in 0 until n) bits[i] = i == bar
        }

        override fun onDraw(c: Canvas) {
            val w = width
            val h = height
            c.drawRect(Rect(0, 0, w, h), black)
            val band = h.toFloat() / bits.size
            val gap = band * 0.06f
            for (i in bits.indices) {
                if (!bits[i]) continue
                val top = (i * band + gap).toInt()
                val bottom = ((i + 1) * band - gap).toInt()
                c.drawRect(Rect(0, top, w, bottom), white)
            }
        }
    }

    private fun sleepUntil(targetNs: Long) {
        while (true) {
            val rem = targetNs - System.nanoTime()
            if (rem <= 0L) return
            LockSupport.parkNanos(if (rem > 300_000L) rem - 200_000L else rem)
        }
    }

    fun transmit(frameBits: List<Int>, bars: Int, fps: Int, onProgress: (Int, Int) -> Unit): Long {
        cancel = false
        if (bars != 4 && bars != 8) {
            log("Spatial TX: unsupported bar count $bars")
            return 0L
        }

        // Group the serial frame into N-bit words. Zero padding at the end only extends STOP.
        val words = ArrayList<Int>()
        var i = 0
        while (i < frameBits.size) {
            var w = 0
            for (j in 0 until bars) {
                w = (w shl 1) or (if (i + j < frameBits.size) frameBits[i + j] else 0)
            }
            words.add(w)
            i += bars
        }

        val frameNs = 1_000_000_000L / fps.coerceIn(1, 120)
        // One slow one-hot sweep lets the receiver locate every bar before the real frame.
        val calFrames = bars
        // Hold each bar for four camera frames. A two-frame step aliases with the camera and
        // straddles bar edges often enough that the receiver cannot collect stable centers.
        val calStepNs = frameNs * 4
        val calStartNs = System.nanoTime() + 150_000_000L
        val startNs = calStartNs + calFrames.toLong() * calStepNs
        log("TX: ${frameBits.size} on-air bits -> ${words.size} frames x $bars bits @ $fps fps, est ${((words.size + calFrames * 4) * frameNs) / 1_000_000}ms (Screen $bars-bar)")

        activity.runOnUiThread {
            val lp = activity.window.attributes
            oldBrightness = lp.screenBrightness
            oldFlags = lp.flags
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            activity.window.attributes = lp
            val v = BarsView()
            v.setOneHot(0, bars)
            val fp = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT)
            activity.addContentView(v, fp)
            v.bringToFront()
            overlay = v
        }
        // Give the UI thread a chance to add and lay out the overlay before the first
        // calibration step. Waiting until just before the data phase would replay the whole
        // one-hot sweep in a burst, so the receiver would never see individual bars.
        sleepUntil(calStartNs - 50_000_000L)

        val t0 = System.nanoTime()
        for (c in 0 until calFrames) {
            if (cancel) break
            sleepUntil(calStartNs + c.toLong() * calStepNs)
            activity.runOnUiThread {
                overlay?.setOneHot(c % bars, bars)
                overlay?.invalidate()
            }
        }
        var k = 0
        while (k < words.size && !cancel) {
            sleepUntil(startNs + k.toLong() * frameNs)
            val word = words[k]
            activity.runOnUiThread {
                overlay?.setWord(word, bars)
                overlay?.invalidate()
            }
            onProgress(k + 1, words.size)
            k++
        }
        val elapsed = System.nanoTime() - t0

        activity.runOnUiThread {
            overlay?.parent?.let { (it as? ViewGroup)?.removeView(overlay) }
            overlay = null
            val lp = activity.window.attributes
            lp.screenBrightness = oldBrightness
            lp.flags = oldFlags
            activity.window.attributes = lp
        }
        return elapsed / 1_000_000L
    }
}
