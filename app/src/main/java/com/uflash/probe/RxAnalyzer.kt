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
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale

/**
 * Receiver-side probe. Captures YUV frames with manual exposure, builds a per-row luma
 * profile over the brightest column band, and estimates:
 *  - number of light/dark edges per frame and the spacing between them (in sensor rows)
 *  - dominant stripe period via autocorrelation
 *  - rolling-shutter row time (from SENSOR_ROLLING_SHUTTER_SKEW, or calibrated from a
 *    known TX toggle rate), which converts row spacing into a toggle rate in Hz.
 * All callbacks run on a single handler thread, so no extra locking is needed.
 */
class RxAnalyzer(
    private val ctx: Context,
    private val status: (String) -> Unit,
    private val log: (String) -> Unit
) {
    private val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var thread: HandlerThread? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null

    @Volatile private var skewNs = 0L
    @Volatile private var actualExpNs = 0L
    @Volatile var lastProfile: FloatArray? = null
    private var knownToggles = 0.0
    private var requestedExpNs = 0L

    private val frameTimes = ArrayDeque<Long>()
    private val spacingHist = ArrayDeque<Double>()
    private val edgesHist = ArrayDeque<Double>()
    private val contrastHist = ArrayDeque<Double>()
    private val periodHist = ArrayDeque<Double>()
    private val strengthHist = ArrayDeque<Double>()
    private var satPct = 0.0
    private var lastStatusMs = 0L
    private var lastSize = ""

    @SuppressLint("MissingPermission")
    fun start(cameraId: String, exposureUs: Long, iso: Int, fps: Int, knownTogglesPerSec: Double) {
        stop()
        knownToggles = knownTogglesPerSec
        val c = cm.getCameraCharacteristics(cameraId)
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList() ?: emptyList()
        if (!caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR))
            log("WARNING: camera $cameraId lacks MANUAL_SENSOR - manual exposure may be ignored")
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val all = map.getOutputSizes(ImageFormat.YUV_420_888).toList()
        val ok = all.filter {
            val d = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, it)
            d <= 0 || 1e9 / d >= fps - 0.5
        }
        val size = (if (ok.isNotEmpty()) ok else all).minByOrNull { Math.abs(it.width * it.height - 1280 * 720) }!!
        lastSize = "${size.width}x${size.height}"

        val expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        requestedExpNs = exposureUs * 1000L
        if (expRange != null) requestedExpNs = requestedExpNs.coerceIn(expRange.lower, expRange.upper)
        val isoV = if (isoRange != null) iso.coerceIn(isoRange.lower, isoRange.upper) else iso
        val frameNs = maxOf((1e9 / fps).toLong(), requestedExpNs + 100_000L)
        log("RX camera $cameraId  $lastSize  fps=$fps  exposure=${requestedExpNs / 1000}us  ISO=$isoV")

        val ht = HandlerThread("rx").also { it.start() }
        thread = ht
        val h = Handler(ht.looper)
        val rd = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
        reader = rd
        rd.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage()
            if (img != null) {
                try { analyze(img) } catch (e: Exception) { log("analyze error: $e") } finally { img.close() }
            }
        }, h)

        val metaCb = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                skewNs = res.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L
                actualExpNs = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                val t = res.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                frameTimes.addLast(t)
                while (frameTimes.size > 60) frameTimes.removeFirst()
            }
        }

        cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                device = d
                @Suppress("DEPRECATION")
                d.createCaptureSession(listOf(rd.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        b.addTarget(rd.surface)
                        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF)
                        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        b.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
                        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, requestedExpNs)
                        b.set(CaptureRequest.SENSOR_SENSITIVITY, isoV)
                        b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameNs)
                        b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                        b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                        b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                        try {
                            s.setRepeatingRequest(b.build(), metaCb, h)
                            log("RX streaming. Point at the TX flash (or a white wall lit by it).")
                        } catch (e: Exception) { log("setRepeatingRequest failed: $e") }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) { log("RX session configure failed") }
                }, h)
            }
            override fun onDisconnected(d: CameraDevice) { log("RX camera disconnected"); d.close() }
            override fun onError(d: CameraDevice, e: Int) { log("RX camera error $e"); d.close() }
        }, h)
    }

    fun stop() {
        try { session?.stopRepeating() } catch (e: Exception) {}
        try { session?.close() } catch (e: Exception) {}
        try { device?.close() } catch (e: Exception) {}
        try { reader?.close() } catch (e: Exception) {}
        thread?.quitSafely()
        session = null; device = null; reader = null; thread = null
        frameTimes.clear(); spacingHist.clear(); edgesHist.clear()
        contrastHist.clear(); periodHist.clear(); strengthHist.clear()
    }

    fun dumpProfile(): String? {
        val p = lastProfile ?: return null
        val f = File(ctx.getExternalFilesDir(null), "profile_${System.currentTimeMillis()}.csv")
        val sb = StringBuilder()
        sb.appendLine("# size=$lastSize exposure_ns=$actualExpNs skew_ns=$skewNs knownToggles=$knownToggles")
        sb.appendLine("row,luma")
        for (i in p.indices) sb.appendLine("$i,${p[i]}")
        f.writeText(sb.toString())
        return f.absolutePath
    }

    // ------------------------------------------------------------------ analysis
    private fun analyze(img: Image) {
        val plane = img.planes[0]
        val w = img.width
        val h = img.height
        val prof = rowProfile(plane.buffer, plane.rowStride, plane.pixelStride, w, h)
        lastProfile = prof

        // light 3-tap smoothing
        val sm = FloatArray(h) { i ->
            val a = prof[maxOf(0, i - 1)]; val b = prof[i]; val c = prof[minOf(h - 1, i + 1)]
            (a + b + c) / 3f
        }
        val sorted = sm.copyOf().also { it.sort() }
        val p10 = sorted[(h * 0.10).toInt()]
        val p90 = sorted[(h * 0.90).toInt().coerceAtMost(h - 1)]
        val contrast = if (p90 + p10 > 0) (p90 - p10) / (p90 + p10) * 100.0 else 0.0
        satPct = 100.0 * prof.count { it >= 250f } / h

        var spacing = 0.0
        var edges = 0
        if (p90 - p10 >= 6f) {
            val lo = p10 + 0.35f * (p90 - p10)
            val hi = p10 + 0.65f * (p90 - p10)
            val pos = ArrayList<Int>()
            var high = sm[0] > (lo + hi) / 2
            for (y in 1 until h) {
                if (!high && sm[y] > hi) { high = true; pos.add(y) }
                else if (high && sm[y] < lo) { high = false; pos.add(y) }
            }
            edges = pos.size
            if (pos.size >= 2) {
                val d = (1 until pos.size).map { (pos[it] - pos[it - 1]).toDouble() }.sorted()
                spacing = d[d.size / 2]
            }
        }
        val (period, strength) = autocorrPeriod(prof)

        push(edgesHist, edges.toDouble()); push(contrastHist, contrast)
        push(spacingHist, spacing); push(periodHist, period); push(strengthHist, strength)

        val now = System.currentTimeMillis()
        if (now - lastStatusMs >= 250) { lastStatusMs = now; publish(h) }
    }

    private fun push(q: ArrayDeque<Double>, v: Double) { q.addLast(v); while (q.size > 30) q.removeFirst() }
    private fun median(q: ArrayDeque<Double>): Double {
        if (q.isEmpty()) return 0.0
        val s = q.sorted(); return s[s.size / 2]
    }

    private fun publish(h: Int) {
        val fps = if (frameTimes.size >= 2) {
            val d = (1 until frameTimes.size).map { (frameTimes[it] - frameTimes[it - 1]) / 1e6 }.sorted()
            1000.0 / d[d.size / 2]
        } else 0.0
        val rowNs = if (skewNs > 0) skewNs.toDouble() / h else 0.0
        val spacing = median(spacingHist)
        val period = median(periodHist)
        val sb = StringBuilder()
        sb.append(String.format(Locale.US, "size %s | %.1f fps | exposure %.0f us | rolling skew %.2f ms | row time %.1f us (nominal)\n",
            lastSize, fps, actualExpNs / 1e3, skewNs / 1e6, rowNs / 1e3))
        sb.append(String.format(Locale.US, "contrast %.0f%% | saturated rows %.0f%% | edges/frame %.0f | median edge spacing %.1f rows\n",
            median(contrastHist), satPct, median(edgesHist), spacing))
        sb.append(String.format(Locale.US, "autocorr period %.1f rows (strength %.2f)\n", period, median(strengthHist)))
        if (rowNs > 0 && spacing > 0)
            sb.append(String.format(Locale.US, "=> toggles/s from edges (nominal row time): %.0f\n", 1e9 / (spacing * rowNs)))
        if (rowNs > 0 && period > 0)
            sb.append(String.format(Locale.US, "=> cycles/s from autocorr (nominal row time): %.0f\n", 1e9 / (period * rowNs)))
        if (knownToggles > 0 && spacing > 0) {
            val cal = 1e9 / (knownToggles * spacing)
            sb.append(String.format(Locale.US, "calibrated row time (TX=%.0f toggles/s): %.1f us%s\n",
                knownToggles, cal / 1e3, if (rowNs > 0) String.format(Locale.US, "  (x%.2f of nominal)", cal / rowNs) else ""))
        }
        if (satPct > 20) sb.append("WARNING: saturated - lower exposure or ISO\n")
        if (median(contrastHist) < 5) sb.append("No stripes: contrast too low (aim closer, raise exposure, or TX not toggling)\n")
        status(sb.toString())
    }

    /** Mean luma per sensor row over the brightest column band. */
    private fun rowProfile(buf: ByteBuffer, rs: Int, ps: Int, w: Int, h: Int): FloatArray {
        val colSum = LongArray(w)
        var r = 0
        while (r < h) {
            val base = r * rs
            for (x in 0 until w) colSum[x] += (buf.get(base + x * ps).toInt() and 0xFF).toLong()
            r += 4
        }
        val win = maxOf(16, w / 8)
        var cur = 0L
        for (x in 0 until win) cur += colSum[x]
        var best = cur
        var bestX = 0
        for (x in 1..(w - win)) {
            cur += colSum[x + win - 1] - colSum[x - 1]
            if (cur > best) { best = cur; bestX = x }
        }
        val out = FloatArray(h)
        for (y in 0 until h) {
            val base = y * rs + bestX * ps
            var s = 0
            for (x in 0 until win) s += buf.get(base + x * ps).toInt() and 0xFF
            out[y] = s.toFloat() / win
        }
        return out
    }

    /** Dominant stripe period (rows) via autocorrelation of the high-passed profile. */
    private fun autocorrPeriod(p: FloatArray): Pair<Double, Double> {
        val n = p.size
        val pre = DoubleArray(n + 1)
        for (i in 0 until n) pre[i + 1] = pre[i] + p[i]
        val x = DoubleArray(n) { i ->
            val a = maxOf(0, i - 20); val b = minOf(n, i + 21)
            p[i] - (pre[b] - pre[a]) / (b - a)
        }
        var e0 = 0.0
        for (v in x) e0 += v * v
        if (e0 < 1e-3) return Pair(0.0, 0.0)
        val maxLag = n / 2
        val ac = DoubleArray(maxLag + 2)
        for (k in 1..maxLag) {
            var s = 0.0
            for (i in 0 until n - k) s += x[i] * x[i + k]
            ac[k] = s / e0
        }
        var k = 1
        while (k < maxLag && ac[k] > 0) k++
        if (k >= maxLag - 2) return Pair(0.0, 0.0)
        var bestK = k
        var best = ac[k]
        for (j in k until maxLag) if (ac[j] > best) { best = ac[j]; bestK = j }
        if (best < 0.1) return Pair(0.0, best)
        var period = bestK.toDouble()
        if (bestK in 1 until maxLag) {
            val a = ac[bestK - 1]; val b = ac[bestK]; val c = ac[bestK + 1]
            val den = a - 2 * b + c
            if (den != 0.0) period += 0.5 * (a - c) / den
        }
        return Pair(period, best)
    }
}
