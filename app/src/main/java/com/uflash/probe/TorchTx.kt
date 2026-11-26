package com.uflash.probe

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

/**
 * Transmitter-side tests. These measure what the SOFTWARE side achieves. The physical LED
 * output must be confirmed with the RX analyzer (second phone, or the same phone's other
 * camera looking at a white wall).
 */
class TorchTx(ctx: Context, private val log: (String) -> Unit) {

    private val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    @Volatile var cancel = false

    fun flashCameraId(): String? = cm.cameraIdList.firstOrNull {
        val c = cm.getCameraCharacteristics(it)
        c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
            c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
    }

    // ---------------------------------------------------------------- Test 1
    /** Tight-loop CameraManager.setTorchMode() at each requested toggle rate (state changes / s). */
    fun runSweep(rates: List<Double>, seconds: Double) {
        cancel = false
        val id = flashCameraId() ?: run { log("No back camera with flash found"); return }
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        log("== setTorchMode sweep, camera $id ==")
        log("target | achieved | call ms p50/p95/max | late us p50/p95 | late>half-interval | callbacks/calls")
        for (r in rates) {
            if (cancel) break
            log(one(id, r, seconds))
            Thread.sleep(300)
        }
        try { cm.setTorchMode(id, false) } catch (e: Exception) {}
        log("== sweep done ==")
    }

    private fun one(id: String, rate: Double, seconds: Double): String {
        val intervalNs = (1e9 / rate).toLong()
        val n = (seconds * rate).toInt().coerceAtLeast(2)
        val callMs = DoubleArray(n)
        val lateUs = DoubleArray(n)
        val cbCount = AtomicInteger(0)
        val ht = HandlerThread("torchcb").also { it.start() }
        val cb = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                if (cameraId == id) cbCount.incrementAndGet()
            }
        }
        cm.registerTorchCallback(cb, Handler(ht.looper))
        Thread.sleep(100)          // let the initial "current state" callback arrive
        cbCount.set(0)

        var done = 0
        var state = false
        val t0 = System.nanoTime() + 50_000_000L
        var tEnd = t0
        try {
            for (i in 0 until n) {
                if (cancel) break
                val deadline = t0 + i * intervalNs
                spinUntil(deadline)
                val s = System.nanoTime()
                state = !state
                cm.setTorchMode(id, state)
                val e = System.nanoTime()
                callMs[i] = (e - s) / 1e6
                lateUs[i] = (s - deadline) / 1e3
                done++
                tEnd = e
            }
        } catch (ex: Exception) {
            cm.unregisterTorchCallback(cb); ht.quitSafely()
            return String.format(Locale.US, "%6.0f | ERROR %s: %s", rate, ex.javaClass.simpleName, ex.message)
        }
        Thread.sleep(150)
        val callbacks = cbCount.get()
        cm.unregisterTorchCallback(cb); ht.quitSafely()
        try { cm.setTorchMode(id, false) } catch (e: Exception) {}

        if (done == 0) return "no toggles completed"
        val elapsed = (tEnd - t0) / 1e9
        val halfIntervalUs = intervalNs / 2000.0
        val late = (0 until done).count { lateUs[it] > halfIntervalUs }
        return String.format(
            Locale.US, "%6.0f | %7.1f | %.2f/%.2f/%.2f | %.0f/%.0f | %d%% | %d/%d",
            rate, done / elapsed,
            pct(callMs, done, 0.5), pct(callMs, done, 0.95), pct(callMs, done, 1.0),
            pct(lateUs, done, 0.5), pct(lateUs, done, 0.95),
            100 * late / done, callbacks, done
        )
    }

    private fun spinUntil(deadline: Long) {
        while (true) {
            val rem = deadline - System.nanoTime()
            if (rem <= 0) return
            if (rem > 300_000) LockSupport.parkNanos(rem - 200_000)
        }
    }

    private fun pct(a: DoubleArray, n: Int, p: Double): Double {
        if (n == 0) return 0.0
        val s = a.copyOf(n); s.sort()
        return s[((n - 1) * p).toInt().coerceIn(0, n - 1)]
    }

    // ---------------------------------------------------------------- Test 2
    /**
     * Camera2 repeating burst [TORCH, OFF] so the flash is requested per frame. Logs the
     * FLASH_STATE reported for every frame, and how many frames the flash lags the request.
     * Resulting square wave = (fps/2) cycles/s = fps toggles/s.
     */
    @SuppressLint("MissingPermission")
    fun runPerFrame(seconds: Int, fps: Int) {
        cancel = false
        val id = flashCameraId() ?: run { log("No back camera with flash found"); return }
        val chars = cm.getCameraCharacteristics(id)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val size = map.getOutputSizes(ImageFormat.YUV_420_888).minByOrNull { it.width * it.height }!!
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        val range = ranges?.firstOrNull { it.lower == fps && it.upper == fps }
            ?: ranges?.filter { it.upper >= fps }?.minByOrNull { it.upper - fps }
            ?: ranges?.firstOrNull()
        log("== per-frame torch burst, camera $id, ${size.width}x${size.height}, AE range=$range ==")

        val ht = HandlerThread("perframe").also { it.start() }
        val h = Handler(ht.looper)
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
        reader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, h)

        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var err: String? = null
        val opened = CountDownLatch(1)
        val ready = CountDownLatch(1)

        fun cleanup() {
            try { session?.stopRepeating() } catch (e: Exception) {}
            try { session?.close() } catch (e: Exception) {}
            try { device?.close() } catch (e: Exception) {}
            try { reader.close() } catch (e: Exception) {}
            ht.quitSafely()
        }

        cm.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) { device = d; opened.countDown() }
            override fun onDisconnected(d: CameraDevice) { err = "disconnected"; d.close(); opened.countDown(); ready.countDown() }
            override fun onError(d: CameraDevice, e: Int) { err = "open error $e"; d.close(); opened.countDown(); ready.countDown() }
        }, h)
        if (!opened.await(5, TimeUnit.SECONDS) || device == null) {
            log("open failed: $err"); cleanup(); return
        }

        @Suppress("DEPRECATION")
        device!!.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) { session = s; ready.countDown() }
            override fun onConfigureFailed(s: CameraCaptureSession) { err = "configure failed"; ready.countDown() }
        }, h)
        if (!ready.await(5, TimeUnit.SECONDS) || session == null) {
            log("session failed: $err"); cleanup(); return
        }

        fun req(flashMode: Int) = device!!.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(reader.surface)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            if (range != null) set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
            set(CaptureRequest.FLASH_MODE, flashMode)
        }.build()

        val ts = ArrayList<Long>()
        val st = ArrayList<Int>()
        val rq = ArrayList<Int>()
        val cb = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                synchronized(ts) {
                    ts.add(res.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L)
                    st.add(res.get(CaptureResult.FLASH_STATE) ?: -1)
                    rq.add(r.get(CaptureRequest.FLASH_MODE) ?: -1)
                }
            }
        }
        try {
            session!!.setRepeatingBurst(listOf(req(CaptureRequest.FLASH_MODE_TORCH), req(CaptureRequest.FLASH_MODE_OFF)), cb, h)
        } catch (e: Exception) {
            log("setRepeatingBurst failed: ${e.message}"); cleanup(); return
        }
        var waited = 0
        while (waited < seconds * 10 && !cancel) { Thread.sleep(100); waited++ }
        cleanup()

        val snap = synchronized(ts) { Triple(ArrayList(ts), ArrayList(st), ArrayList(rq)) }
        val tsC: List<Long> = snap.first
        val stC: List<Int> = snap.second
        val rqC: List<Int> = snap.third
        val n = tsC.size
        if (n < 10) { log("only $n frames captured - inconclusive"); return }
        val dts = (1 until n).map { (tsC[it] - tsC[it - 1]) / 1e6 }.sorted()
        val med = dts[dts.size / 2]
        log(String.format(Locale.US, "frames=%d  median interval=%.2f ms (%.1f fps) -> torch toggles/s = %.1f", n, med, 1000.0 / med, 1000.0 / med))
        log("FLASH_STATE histogram (0=UNAVAIL 1=CHARGING 2=READY 3=FIRED 4=PARTIAL): " +
            stC.groupingBy { it }.eachCount().toSortedMap())

        fun expected(mode: Int) = if (mode == CaptureRequest.FLASH_MODE_TORCH) 3 else 2
        var bestK = 0
        var bestFrac = -1.0
        for (k in 0..4) {
            var m = 0; var tot = 0
            for (i in 0 until n - k) { tot++; if (stC[i + k] == expected(rqC[i])) m++ }
            val f = m.toDouble() / tot
            if (f > bestFrac) { bestFrac = f; bestK = k }
        }
        log(String.format(Locale.US, "best request->state match: %.0f%% with flash lag = %d frame(s)", bestFrac * 100, bestK))
        if (stC.toSet().size == 1) log("NOTE: FLASH_STATE never changes - the HAL may not report it; verify with the RX analyzer.")
        log("== per-frame test done ==")
    }
}
