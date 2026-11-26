package com.uflash.probe

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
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
import android.util.Log
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * U-Flash optical receiver.
 *
 * Uses the phone's rolling shutter as a high-rate ADC: each camera frame contains many
 * sequential bit periods, read out one sensor row at a time. Per-row luma is thresholded with
 * a sliding-window adaptive threshold (paper Section "Adaptive Thresholding"), and the
 * resulting soft bits are fed to the RLL + Viterbi chain.
 *
 * Optional paper techniques: gyroscope motion gating (drop blurred frames) and ambient-light
 * sensor feedback (offset the decision threshold when background illumination jumps).
 */
class UflashRx(
    private val ctx: Context,
    private val status: (String) -> Unit,
    private val log: (String) -> Unit
) {
    private val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private var thread: HandlerThread? = null
    private var decodeThread: HandlerThread? = null
    private var decodeHandler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null

    @Volatile private var skewNs = 0L
    @Volatile private var actualExpNs = 0L
    @Volatile private var fpsEst = 0.0
    @Volatile private var threshold = 128.0
    @Volatile private var swing = 0.0
    @Volatile private var contrast = 0.0
    @Volatile private var decodedCount = 0
    @Volatile private var lastDecoded = ""

    private var bitPeriodNs = 0L
    private var puncturing = ConvCodec.RATE_HALF
    private var onDecoded: ((List<Int>) -> Unit)? = null
    private var epochNs = -1L
    private var softBuf = ArrayList<Int>()
    private data class RowSample(val t: Long, val luma: Int)
    private val rowSamples = ArrayList<RowSample>()
    @Volatile private var lockedT = -1L
    @Volatile private var lockedScore = 0
    private val lumaWindow = ArrayDeque<Int>()
    private var ambientOffset = 0.0
    private var motionReject = 0

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            when (e.sensor.type) {
                Sensor.TYPE_GYROSCOPE -> {
                    val w = abs(e.values[0].toDouble()) + abs(e.values[1].toDouble()) + abs(e.values[2].toDouble())
                    if (w > 2.5) motionReject++ // rad/s: drop the next frame via flag
                }
                Sensor.TYPE_LIGHT -> {
                    val lux = e.values[0].toDouble()
                    ambientOffset = min(30.0, max(-30.0, (lux - 100.0) / 50.0))
                }
            }
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    @SuppressLint("MissingPermission")
    fun start(
        cameraId: String, exposureUs: Long, iso: Int, fps: Int,
        bitPeriodMs: Long, punct: IntArray, onDecodedFn: (List<Int>) -> Unit
    ) {
        stop()
        puncturing = punct
        onDecoded = onDecodedFn
        bitPeriodNs = bitPeriodMs * 1_000_000L
        epochNs = -1L
        softBuf.clear(); rowSamples.clear(); lumaWindow.clear()
        lockedT = -1L; lockedScore = 0
        lastDecodeTryMs = 0L
        motionReject = 0

        val c = cm.getCameraCharacteristics(cameraId)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val all = map.getOutputSizes(ImageFormat.YUV_420_888).toList()
        val ok = all.filter {
            val d = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, it)
            d <= 0 || 1e9 / d >= fps - 0.5
        }
        val size = (if (ok.isNotEmpty()) ok else all).minByOrNull { abs(it.width * it.height - 1280 * 720).toDouble() }!!
        val expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        var expNs = exposureUs * 1000L
        if (expRange != null) expNs = expNs.coerceIn(expRange.lower, expRange.upper)
        val isoV = if (isoRange != null) iso.coerceIn(isoRange.lower, isoRange.upper) else iso
        val frameNs = maxOf((1e9 / fps).toLong(), expNs + 100_000L)
        // Maximum diopters (minimum focus distance) maximally defocuses a nearby LED,
        // spreading its spot over many sensor rows so each bit window sees it.
        val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val focusV = if (minFocus > 0f) minFocus else 0f
        log("RX camera $cameraId ${size.width}x${size.height} fps=$fps exp=${expNs / 1000}us ISO=$isoV bit=${bitPeriodMs}ms focus=${focusV}d")

        val ht = HandlerThread("uflashrx").also { it.start() }
        thread = ht
        val h = Handler(ht.looper)
        val dt = HandlerThread("uflashdecode").also { it.start() }
        decodeThread = dt
        decodeHandler = Handler(dt.looper)
        val rd = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 4)
        reader = rd
        rd.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage()
            if (img != null) {
                try { analyze(img, h) } catch (e: Exception) { log("analyze error: $e") } finally { img.close() }
            }
        }, h)

        val metaCb = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                skewNs = res.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L
                actualExpNs = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            }
        }

        cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                device = d
                val configure = { s: CameraCaptureSession ->
                    session = s
                    val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    b.addTarget(rd.surface)
                    b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF)
                    b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusV)
                    b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
                    b.set(CaptureRequest.SENSOR_SENSITIVITY, isoV)
                    b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameNs)
                    b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                    b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                    b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                    try {
                        s.setRepeatingRequest(b.build(), metaCb, h)
                        log("RX streaming. Point the TX flash at this camera.")
                    } catch (e: Exception) { log("RX start failed: $e") }
                }
                val cb = object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) = configure(s)
                    override fun onConfigureFailed(s: CameraCaptureSession) { log("RX configure failed") }
                }
                d.createCaptureSession(listOf(rd.surface), cb, h)
            }
            override fun onDisconnected(d: CameraDevice) { log("RX disconnected"); d.close() }
            override fun onError(d: CameraDevice, e: Int) { log("RX error $e"); d.close() }
        }, h)

        sm.registerListener(sensorListener,
            sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE), SensorManager.SENSOR_DELAY_NORMAL)
        sm.registerListener(sensorListener,
            sm.getDefaultSensor(Sensor.TYPE_LIGHT), SensorManager.SENSOR_DELAY_NORMAL)
    }

    fun stop() {
        try { session?.stopRepeating() } catch (e: Exception) {}
        try { session?.close() } catch (e: Exception) {}
        try { device?.close() } catch (e: Exception) {}
        try { reader?.close() } catch (e: Exception) {}
        thread?.quitSafely()
        decodeThread?.quitSafely()
        session = null; device = null; reader = null; thread = null
        decodeThread = null; decodeHandler = null
        try { sm.unregisterListener(sensorListener) } catch (e: Exception) {}
        onDecoded = null
    }

    private var lastFrameNs = 0L
    private var lastStatusMs = 0L
    private var lastDecodeTryMs = 0L

    private fun analyze(img: Image, h: Handler) {
        val ts = img.timestamp
        if (motionReject > 0) { motionReject--; return } // IMU gating: drop blurred frame
        if (lastFrameNs > 0) {
            val dt = (ts - lastFrameNs) / 1e6
            if (dt in 5.0..500.0) fpsEst = fpsEst * 0.9 + (1000.0 / dt) * 0.1
        }
        lastFrameNs = ts
        val plane = img.planes[0]
        val w = img.width; val height = img.height
        val prof = rowProfile(plane.buffer, plane.rowStride, plane.pixelStride, w, height)

        // Adaptive threshold. A rolling-shutter frame contains only a few bright rows when
        // the LED is on, so percentiles over a long window are dominated by dark rows and
        // collapse to the fallback threshold. Use this frame's min/max instead: the LED
        // stripes are the only bright rows in the ROI, so they define the high level.
        val lo = (prof.minOrNull() ?: 0f).toDouble()
        val hi = (prof.maxOrNull() ?: 0f).toDouble()
        val frameSwing = hi - lo
        // Only calibrate from frames that actually contain the LED. A dark frame's max is
        // sensor noise (~17), and adapting to it would amplify that noise into a saturated
        // HIGH decision. Keep the last good LED-derived threshold for dark frames instead.
        if (hi >= 60.0) {
            threshold = (lo + hi) / 2.0 + ambientOffset
            swing = frameSwing
        }
        contrast = if (hi + lo > 0) frameSwing / (hi + lo) * 100.0 else 0.0

        // The LED spot is only a few sensor rows high, and it stays at the same rows while the
        // phones are still. One brightest-row sample per frame is therefore enough to represent
        // the optical waveform, and it keeps even a 52 s frame small enough to retain in full.
        // TX starts well after RX, so the preamble phase must be recovered from these samples.
        var bestRow = 0
        var bestVal = 0f
        for (r in prof.indices) {
            if (prof[r] > bestVal) { bestVal = prof[r]; bestRow = r }
        }
        val rowNs = if (skewNs > 0) skewNs.toDouble() / height else (1e9 / 30.0 / height)
        if (epochNs < 0) epochNs = ts
        val frameStart = ts - epochNs
        rowSamples.add(RowSample(frameStart + (bestRow * rowNs).toLong(), bestVal.toInt()))
        // ~200 s at 30 fps: plenty for the longest 980-bit frame at 35 ms/slot.
        if (rowSamples.size > 6000) {
            rowSamples.subList(0, rowSamples.size - 6000).clear()
        }

        // Decode on a separate thread: the camera callback must not be blocked by the
        // phase search, or ImageReader drops frames and creates artificial erasures.
        val decodeNow = System.currentTimeMillis()
        if (decodeNow - lastDecodeTryMs >= 1000 && swing > 0.0 && rowSamples.size >= 100) {
            lastDecodeTryMs = decodeNow
            val snapshot = ArrayList(rowSamples)
            val thr = threshold
            val sw = swing
            val bp = bitPeriodNs
            decodeHandler?.post { tryDecode(snapshot, thr, sw, bp, ts, h) }
        }

        val now = System.currentTimeMillis()
        if (now - lastStatusMs >= 250) {
            lastStatusMs = now
            h.post {
                status(String.format(
                    Locale.US,
                    "RX  %.1f fps | thr %.0f | swing %.0f | contrast %.0f%% | soft bits %d | decoded %d\nlast: %s",
                    fpsEst, threshold, swing, contrast, softBuf.size, decodedCount,
                    if (lastDecoded.length > 32) lastDecoded.take(32) + "…" else lastDecoded
                ))
            }
        }
    }

    private fun softFromLuma(luma: Int, thr: Double, sw: Double): Int {
        if (sw <= 0.0) return 0
        val v = ((luma - thr) / (sw / 2.0) * 110.0).toInt()
        return max(-127, min(127, v))
    }

    /** Strongest calibrated row sample inside [start, end), or an erasure if no rows cover it. */
    private fun softForSlot(samples: List<RowSample>, start: Long, end: Long, thr: Double, sw: Double): Int {
        if (samples.isEmpty() || end <= start) return 0
        var lo = 0
        var hi = samples.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (samples[mid].t < start) lo = mid + 1 else hi = mid - 1
        }
        if (lo >= samples.size || samples[lo].t >= end) return 0
        var maxLuma = 0
        var i = lo
        while (i < samples.size && samples[i].t < end) {
            if (samples[i].luma > maxLuma) maxLuma = samples[i].luma
            i++
        }
        return softFromLuma(maxLuma, thr, sw)
    }

    /**
     * Recover TX clock phase from the alternating preamble, then sample a full frame and
     * hand it to the codec. TX begins 100 ms after its button press, so RX-relative bins
     * are not valid; the preamble gives us the missing phase offset.
     */
    private fun tryDecode(
        samples: List<RowSample>, thr: Double, sw: Double,
        bp: Long, frameTs: Long, cameraHandler: Handler
    ) {
        if (sw <= 0.0 || samples.size < 100) return

        val markerBits = UflashFrame.PREAMBLE_BITS + UflashFrame.START_BITS
        val needNs = markerBits.toLong() * bp
        val lastT = samples.last().t
        val firstT = samples.first().t

        fun expected(k: Int): Int =
            if (k < UflashFrame.PREAMBLE_BITS) (if (k % 2 == 0) 1 else -1) else 1

        fun slotValue(t0: Long, k: Int): Int =
            softForSlot(samples, t0 + k.toLong() * bp, t0 + (k + 1L) * bp, thr, sw)

        fun scoreAt(t0: Long): Int {
            var score = 0
            for (k in 0 until markerBits) score += expected(k) * slotValue(t0, k)
            return score
        }

        fun headOk(t0: Long): Boolean {
            var erasures = 0
            var mismatches = 0
            for (k in 0 until markerBits) {
                val v = slotValue(t0, k)
                val e = expected(k)
                if (v == 0) erasures++ else if (v * e < 0) mismatches++
            }
            return erasures <= 2 && mismatches <= 1
        }

        // Lock to the real preamble once. Re-searching the tail would eventually find a
        // repeating PRBS pattern instead, because a 980-bit frame lasts much longer than
        // the preamble and the payload is pseudo-random.
        if (lockedT < 0L) {
            if (lastT - firstT < needNs + bp) return
            val coarse = maxOf(500_000L, bp / 4)
            val fine = maxOf(10_000L, bp / 512)
            var bestT = firstT
            var bestScore = Int.MIN_VALUE
            var t = firstT
            while (t + needNs <= lastT) {
                val sc = scoreAt(t)
                if (sc > bestScore) { bestScore = sc; bestT = t }
                t += coarse
            }
            val refineStart = maxOf(firstT, bestT - coarse)
            val refineEnd = minOf(lastT - needNs, bestT + coarse)
            t = refineStart
            while (t <= refineEnd) {
                val sc = scoreAt(t)
                if (sc > bestScore) { bestScore = sc; bestT = t }
                t += fine
            }
            if (bestScore < 900 || !headOk(bestT)) return
            lockedT = bestT
            lockedScore = bestScore
            Log.d("UF_RX", "preamble lock t=$bestT score=$bestScore")
        }

        val t0 = lockedT
        if (t0 < firstT || t0 > lastT) {
            lockedT = -1L
            lockedScore = 0
            return
        }
        if (lastT < t0 + needNs) return

        val maxBits = minOf(2500, ((lastT - t0) / bp).toInt() + 1)
        if (maxBits < 40) return
        val soft = ArrayList<Int>(maxBits)
        for (k in 0 until maxBits) soft.add(slotValue(t0, k))
        softBuf = soft

        UflashLink.parseFrameSoft(soft, puncturing)?.let { (payload, _) ->
            decodedCount++
            lastDecoded = payload.joinToString("")
            onDecoded?.invoke(payload)
            val score = lockedScore
            cameraHandler.post {
                rowSamples.clear()
                softBuf.clear()
                epochNs = frameTs
                lockedT = -1L
                lockedScore = 0
            }
            log("RX decoded frame #$decodedCount (${payload.size} bits, lock=$score)")
        }
    }

    /** Mean luma per sensor row over the brightest column band (LED ROI). */
    private fun rowProfile(buf: java.nio.ByteBuffer, rs: Int, ps: Int, w: Int, h: Int): FloatArray {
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
        var best = cur; var bestX = 0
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
}
