package com.uflash.probe

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.Camera
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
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
    companion object {
        /**
         * Camera2 high-speed sessions crash this Samsung HAL, and the legacy Camera1 preview
         * range stops at 30 fps. The GL/Camera1 90 fps experiment returned blank frames, so
         * stay on the working 30 fps YUV path.
         */
        const val USE_HIGH_SPEED = false

        /** Hidden CameraCharacteristics key; the public constant is not exposed by the SDK. */
        private val HIGH_SPEED_CONFIGS = CameraCharacteristics.Key<IntArray>(
            "android.control.availableHighSpeedVideoConfigurations", IntArray::class.java)
    }

    private val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private var thread: HandlerThread? = null
    private var decodeThread: HandlerThread? = null
    private var decodeHandler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var glReader: GlFrameReader? = null
    private var legacyCamera: Camera? = null
    private var fpsNs = 33_333_333L

    @Volatile private var skewNs = 0L
    @Volatile private var actualExpNs = 0L
    @Volatile private var fpsEst = 0.0
    @Volatile private var threshold = 128.0
    @Volatile private var swing = 0.0
    @Volatile private var contrast = 0.0
    @Volatile private var decodedCount = 0
    @Volatile private var lastDecoded = ""

    private var bitPeriodNs = 0L
    private var subPeriodNs = 0L
    private var modulation = "OOK"
    private var puncturing = ConvCodec.RATE_HALF
    private var onDecoded: ((List<Int>) -> Unit)? = null
    private var epochNs = -1L
    private var softBuf = ArrayList<Int>()
    private data class RowSample(val t: Long, val luma: Int)
    private val rowSamples = ArrayList<RowSample>()
    @Volatile private var lockedT = -1L
    @Volatile private var lockedScore = 0
    private var stripRow = -1.0
    @Volatile private var decodeBusy = false
    private val lumaWindow = ArrayDeque<Int>()
    /** Spatial mode: N soft bits per camera frame, serialized into the normal frame parser. */
    private val spatialSoft = ArrayList<Int>()
    private val rowProfiles = ArrayDeque<FloatArray>()
    private val colProfiles = ArrayDeque<FloatArray>()
    private var spatialRoiStart = -1
    private var spatialRoiEnd = -1
    private var spatialRoiFrozen = false
    private var spatialAxis = -1   // 0 = sensor rows, 1 = sensor columns
    private var spatialBandCenters = intArrayOf()
    private var spatialBandHalf = 0
    private val hotCenters = ArrayDeque<Int>()
    private val bandLumaHist = List(8) { ArrayDeque<Int>() }
    private var spatialFrameCount = 0
    private var spatialDebugFrames = 0
    private var spatialPreambleSeen = 0
    private var spatialStarted = false
    private var spatialStartFrame = -1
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
        bitPeriodMs: Long, punct: IntArray, modulationArg: String,
        onDecodedFn: (List<Int>) -> Unit
    ) {
        stop()
        puncturing = punct
        modulation = modulationArg
        onDecoded = onDecodedFn
        bitPeriodNs = bitPeriodMs * 1_000_000L
        subPeriodNs = maxOf(1L, bitPeriodMs) * 1_000_000L
        epochNs = -1L
        softBuf.clear(); rowSamples.clear(); lumaWindow.clear(); spatialSoft.clear()
        rowProfiles.clear(); colProfiles.clear(); spatialRoiStart = -1; spatialRoiEnd = -1; spatialRoiFrozen = false; spatialAxis = -1
        spatialBandCenters = intArrayOf(); spatialBandHalf = 0; hotCenters.clear()
        bandLumaHist.forEach { it.clear() }
        spatialFrameCount = 0; spatialPreambleSeen = 0; spatialStarted = false
        spatialStartFrame = -1
        lockedT = -1L; lockedScore = 0
        decodedCount = 0
        stripRow = -1.0
        lastDecodeTryMs = 0L
        motionReject = 0

        val c = cm.getCameraCharacteristics(cameraId)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val highSpeed = USE_HIGH_SPEED && fps > 60
        fpsNs = (1e9 / fps).toLong()
        var hsSize: Size? = null
        if (highSpeed) {
            // Constrained high-speed sessions only accept certain sizes. Prefer the smallest
            // one that reaches the requested fps: GL readback bandwidth is the bottleneck.
            val cfgs = c.get(HIGH_SPEED_CONFIGS) ?: IntArray(0)
            // Each entry is (width, height, minFps, maxFps, format) — 5 ints, not 4.
            var i = 0
            while (i + 4 < cfgs.size) {
                val w = cfgs[i]; val h = cfgs[i + 1]; val maxFps = cfgs[i + 3]
                if (w > 0 && h > 0 && maxFps >= fps &&
                    (hsSize == null || w * h < hsSize!!.width * hsSize!!.height))
                    hsSize = Size(w, h)
                i += 5
            }
            log("RX high-speed configs: " + cfgs.joinToString(" "))
            if (hsSize == null) {
                log("RX: camera $cameraId has no high-speed mode at $fps fps")
                return
            }
        }
        val size = if (highSpeed) hsSize!! else {
            val all = map.getOutputSizes(ImageFormat.YUV_420_888).toList()
            val ok = all.filter {
                val d = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, it)
                d <= 0 || 1e9 / d >= fps - 0.5
            }
            (if (ok.isNotEmpty()) ok else all).minByOrNull { abs(it.width * it.height - 1280 * 720).toDouble() }!!
        }
        val expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        var expNs = exposureUs * 1000L
        if (expRange != null) expNs = expNs.coerceIn(expRange.lower, expRange.upper)
        val isoV = if (isoRange != null) iso.coerceIn(isoRange.lower, isoRange.upper) else iso
        val frameNs = maxOf(fpsNs, expNs + 100_000L)
        // Maximum diopters (minimum focus distance) maximally defocuses a nearby LED,
        // spreading its spot over many sensor rows so each bit window sees it.
        val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val focusV = if (minFocus > 0f) minFocus else 0f
        log("RX camera $cameraId ${size.width}x${size.height} fps=$fps exp=${expNs / 1000}us ISO=$isoV bit=${bitPeriodMs}ms mod=$modulation focus=${focusV}d")

        val ht = HandlerThread("uflashrx").also { it.start() }
        thread = ht
        val h = Handler(ht.looper)
        val dt = HandlerThread("uflashdecode").also { it.start() }
        decodeThread = dt
        decodeHandler = Handler(dt.looper)

        // Camera2 constrained high-speed sessions reject YUV ImageReader surfaces, so use a
        // SurfaceTexture rendered into an offscreen RGBA FBO and read the pixels back there.
        val gl: GlFrameReader?
        val rd: ImageReader?
        if (highSpeed) {
            gl = GlFrameReader(size.width, size.height, h) { buf, ts ->
                try {
                    analyzeProfile(rowProfileRgba(buf, size.width, size.height), ts, size.height, h)
                } catch (e: Exception) { log("analyze error: $e") }
            }
            glReader = gl
            rd = null
        } else {
            gl = null
            rd = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 4)
            reader = rd
            rd.setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage()
                if (img != null) {
                    try { analyze(img, h) } catch (e: Exception) { log("analyze error: $e") } finally { img.close() }
                }
            }, h)
        }

        val metaCb = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                skewNs = res.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L
                actualExpNs = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            }
        }

        if (highSpeed) {
            @Suppress("DEPRECATION")
            startCamera1HighSpeed(cameraId, size, gl!!, fps)
        } else cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                device = d
                if (highSpeed) {
                    val stateCb = object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            try {
                                val cc = s as CameraConstrainedHighSpeedCaptureSession
                                val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                b.addTarget(gl!!.surface)
                                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps, fps))
                                b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                                // A high-speed session forces AUTO control/AE/AWB/AF and FAST
                                // post-processing, so manual exposure/focus requests are ignored.
                                cc.setRepeatingBurst(cc.createHighSpeedRequestList(b.build()), metaCb, h)
                                log("RX streaming high-speed ${size.width}x${size.height} @ ${fps}fps. Point the TX flash at this camera.")
                            } catch (e: Exception) { log("RX high-speed start failed: $e") }
                        }
                        override fun onConfigureFailed(s: CameraCaptureSession) { log("RX configure failed") }
                    }
                    try {
                        @Suppress("DEPRECATION")
                        d.createConstrainedHighSpeedCaptureSession(listOf(gl!!.surface), stateCb, h)
                    } catch (e: Exception) { log("RX high-speed configure failed: $e") }
                } else {
                    val configure = { s: CameraCaptureSession ->
                        session = s
                        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        b.addTarget(rd!!.surface)
                        if (modulation.startsWith("Screen")) {
                            // Screen bars need a focused image with distinct stripes. Let AE/AF
                            // settle normally; fixed exposure/ISO is far too dark on these phones.
                            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                            b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                        } else {
                            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF)
                            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusV)
                            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
                            b.set(CaptureRequest.SENSOR_SENSITIVITY, isoV)
                            b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameNs)
                            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                            b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                        }
                        b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                        try {
                            s.setRepeatingRequest(b.build(), metaCb, h)
                            log(if (modulation.startsWith("Screen"))
                                "RX streaming spatial. Point the TX screen at this camera."
                            else "RX streaming. Point the TX flash at this camera.")
                        } catch (e: Exception) { log("RX start failed: $e") }
                    }
                    val cb = object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) = configure(s)
                        override fun onConfigureFailed(s: CameraCaptureSession) { log("RX configure failed") }
                    }
                    d.createCaptureSession(listOf(rd!!.surface), cb, h)
                }
            }
            override fun onDisconnected(d: CameraDevice) { log("RX disconnected"); d.close() }
            override fun onError(d: CameraDevice, e: Int) { log("RX error $e"); d.close() }
        }, h)

        sm.registerListener(sensorListener,
            sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE), SensorManager.SENSOR_DELAY_NORMAL)
        sm.registerListener(sensorListener,
            sm.getDefaultSensor(Sensor.TYPE_LIGHT), SensorManager.SENSOR_DELAY_NORMAL)
    }

    @Suppress("DEPRECATION")
    private fun startCamera1HighSpeed(
        cameraId: String, size: android.util.Size, gl: GlFrameReader, fps: Int
    ) {
        val cam = Camera.open(cameraId.toIntOrNull() ?: 0)
        legacyCamera = cam
        val p = cam.parameters
        val ranges = p.supportedPreviewFpsRange
        log("RX Camera1 preview fps ranges: " +
            ranges.joinToString(" ") { "[${it[0]},${it[1]}]" })
        val best = ranges.maxByOrNull { it[1] }
        if (best != null) p.setPreviewFpsRange(best[0], best[1])
        p.setPreviewSize(size.width, size.height)
        p.previewFormat = ImageFormat.NV21
        cam.setPreviewTexture(gl.surfaceTexture)
        cam.parameters = p
        cam.startPreview()
        log("RX streaming Camera1 ${size.width}x${size.height} @ $fps fps. " +
            "Point the TX flash at this camera.")
    }

    fun stop() {
        try { session?.stopRepeating() } catch (e: Exception) {}
        try { session?.close() } catch (e: Exception) {}
        try { device?.close() } catch (e: Exception) {}
        try { reader?.close() } catch (e: Exception) {}
        try { legacyCamera?.stopPreview() } catch (e: Exception) {}
        try { legacyCamera?.release() } catch (e: Exception) {}
        legacyCamera = null
        try { glReader?.release() } catch (e: Exception) {}
        thread?.quitSafely()
        decodeThread?.quitSafely()
        decodeBusy = false
        spatialSoft.clear(); rowProfiles.clear(); colProfiles.clear()
        spatialRoiStart = -1; spatialRoiEnd = -1; spatialRoiFrozen = false; spatialAxis = -1
        spatialBandCenters = intArrayOf(); spatialBandHalf = 0; hotCenters.clear()
        bandLumaHist.forEach { it.clear() }
        spatialFrameCount = 0; spatialDebugFrames = 0
        spatialPreambleSeen = 0; spatialStarted = false; spatialStartFrame = -1
        session = null; device = null; reader = null; glReader = null; thread = null
        decodeThread = null; decodeHandler = null
        try { sm.unregisterListener(sensorListener) } catch (e: Exception) {}
        onDecoded = null
    }

    private var lastFrameNs = 0L
    private var lastStatusMs = 0L
    private var lastDecodeTryMs = 0L

    private fun analyze(img: Image, h: Handler) {
        val plane = img.planes[0]
        val colProf = if (modulation.startsWith("Screen")) {
            colProfile(plane.buffer, plane.rowStride, plane.pixelStride, img.width, img.height)
        } else null
        analyzeProfile(
            rowProfile(plane.buffer, plane.rowStride, plane.pixelStride, img.width, img.height),
            img.timestamp, img.height, h, colProf)
    }

    /** Shared rolling-shutter analyser for YUV frames and GL/RGBA high-speed frames. */
    private fun analyzeProfile(
        prof: FloatArray, ts: Long, height: Int, h: Handler,
        colProf: FloatArray? = null
    ) {
        if (motionReject > 0) { motionReject--; return } // IMU gating: drop blurred frame
        if (lastFrameNs > 0) {
            val dt = (ts - lastFrameNs) / 1e6
            if (dt in 1.0..500.0) fpsEst = fpsEst * 0.9 + (1000.0 / dt) * 0.1
        }
        lastFrameNs = ts

        if (modulation.startsWith("Screen")) {
            analyzeSpatial(prof, colProf, ts, height, h)
            return
        }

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
            threshold = lo + 0.55 * frameSwing + ambientOffset
            swing = frameSwing
        }
        contrast = if (hi + lo > 0) frameSwing / (hi + lo) * 100.0 else 0.0

        // The LED spot covers ~58 adjacent rows, read out over only ~1.7 ms of the 20.6 ms
        // rolling-shutter skew. Those 58 rows are 58 measurements of the *same* instant, not
        // 58 separate bit periods. Keep one observation per camera frame, timestamped at the
        // centre of the bright strip. This also removes the old failure mode where a 35 ms slot
        // contained dark rows from the next frame and a bright strip from the previous bit.
        val rowNs = if (skewNs > 0) skewNs.toDouble() / height else fpsNs.toDouble() / height
        if (epochNs < 0) epochNs = ts
        val frameStart = ts - epochNs
        val ledPresent = hi >= 60.0
        var centerRow = if (stripRow > 0.0) stripRow else height * 0.86
        var stripLuma = lo
        if (ledPresent && frameSwing > 0.0) {
            val cut = lo + 0.5 * frameSwing
            var sum = 0.0
            var rowSum = 0.0
            var n = 0
            var r = 0
            while (r < height) {
                if (prof[r] >= cut) { sum += prof[r]; rowSum += r; n++ }
                r++
            }
            if (n > 0) {
                centerRow = rowSum / n
                stripLuma = sum / n
                stripRow = centerRow
            }
        }
        rowSamples.add(RowSample(frameStart + (centerRow * rowNs).toLong(), stripLuma.toInt()))
        // One sample per frame: 30 fps x ~70 s = ~2100 samples. Keep a generous cap for
        // slower frames without risking the heap.
        if (rowSamples.size > 20_000) {
            rowSamples.subList(0, rowSamples.size - 15_000).clear()
        }

        // Decode on a separate thread: the camera callback must not be blocked by the
        // phase search, or ImageReader drops frames and creates artificial erasures.
        val decodeNow = System.currentTimeMillis()
        if (!decodeBusy && decodeNow - lastDecodeTryMs >= 1000 &&
            swing > 0.0 && rowSamples.size >= 100) {
            lastDecodeTryMs = decodeNow
            decodeBusy = true
            val snapshot = ArrayList(rowSamples)
            val thr = threshold
            val sw = swing
            val bp = bitPeriodNs
            decodeHandler?.post {
                try { tryDecode(snapshot, thr, sw, bp, ts, h) }
                finally { decodeBusy = false }
            } ?: run { decodeBusy = false }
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

    /**
     * Spatial mode: each camera frame contributes one soft bit per TX screen bar. The bits are
     * appended in bar order to [spatialSoft], which is exactly the serial OOK frame stream, so
     * the existing frame parser can be reused without any change to CRC/RLL/FEC.
     *
     * The TX screen does not necessarily fill the sensor. Rows are therefore calibrated from
     * their luma range over recent frames: rows that alternate with the bars have a large range,
     * while the room/background and the bottom bezel stay nearly constant. The longest such run
     * is the screen image, and the bars are sampled inside it rather than at fixed fractions of
     * the whole sensor.
     */
    private fun analyzeSpatial(
        prof: FloatArray, colProf: FloatArray?, ts: Long, height: Int, h: Handler
    ) {
        val bars = if (modulation == "Screen 4-bar") 4 else 8
        rowProfiles.addLast(prof.copyOf())
        if (rowProfiles.size > 75) rowProfiles.removeFirst()
        if (colProf != null) {
            colProfiles.addLast(colProf.copyOf())
            if (colProfiles.size > 75) colProfiles.removeFirst()
        }

        // A screen edge gives a large luma range on both axes, but only the bar axis forms
        // repeated bright bands. Score both axes from their recent maximum-luma profile and
        // prefer the one that actually resolves the expected number of bars.
        val rowScore = brightRunCount(rowProfiles, prof.size, bars)
        val colScore = if (colProf != null) brightRunCount(colProfiles, colProf.size, bars) else -1
        // The transmitter draws horizontal bars; after the latest realignment the receiver
        // sees them on sensor rows. Keep the row axis stable while calibrating.
        val axis = 0
        val axisProf = if (axis == 1) colProf!! else prof
        val axisHist = if (axis == 1) colProfiles else rowProfiles
        val axisLen = axisProf.size
        val axisName = if (axis == 1) "cols" else "rows"
        if (spatialAxis != axis) {
            spatialAxis = axis
            spatialRoiStart = -1; spatialRoiEnd = -1; spatialRoiFrozen = false
            spatialBandCenters = intArrayOf(); spatialBandHalf = 0; hotCenters.clear()
            bandLumaHist.forEach { it.clear() }
            spatialSoft.clear(); spatialPreambleSeen = 0; spatialStarted = false
            Log.d("UF_RX", "spatial axis switched to $axisName (rowScore=$rowScore colScore=$colScore)")
        }

        // AE keeps changing the apparent screen bounds. Freeze the ROI after the first
        // sufficiently wide detection; later detections often expand to the whole sensor and
        // move the sampled centers off the actual bars.
        val detectedRoi = if (spatialRoiStart >= 0 && spatialRoiFrozen) {
            Pair(spatialRoiStart, spatialRoiEnd)
        } else detectSpatialRoi(axisHist, axisLen)
        if (detectedRoi == null) {
            if (spatialDebugFrames++ % 30 == 0) {
                Log.d("UF_RX", "spatial ROI: waiting for screen bars ($axisName=$axisLen) " +
                    "range=${(axisProf.maxOrNull() ?: 0f).toInt()}..${(axisProf.minOrNull() ?: 0f).toInt()} " +
                    "profMax=${(prof.maxOrNull() ?: 0f).toInt()} colMax=${colProf?.let { (it.maxOrNull() ?: 0f).toInt() } ?: -1}")
            }
            val now = System.currentTimeMillis()
            if (now - lastStatusMs >= 250) {
                lastStatusMs = now
                h.post {
                    status(String.format(Locale.US,
                        "RX  %.1f fps | calibrating spatial ROI | frames %d",
                        fpsEst, spatialFrameCount))
                }
            }
            return
        }

        val roiStart = detectedRoi.first
        val roiEnd = detectedRoi.second
        if (spatialRoiStart < 0 ||
            (!spatialRoiFrozen && (
                Math.abs(roiStart - spatialRoiStart) > axisLen / 20 ||
                Math.abs(roiEnd - spatialRoiEnd) > axisLen / 20))) {
            spatialRoiStart = roiStart
            spatialRoiEnd = roiEnd
            spatialSoft.clear()
            val width = roiEnd - roiStart + 1
            if (!spatialRoiFrozen && width >= axisLen * 2 / 3) {
                spatialRoiFrozen = true
                Log.d("UF_RX", "spatial ROI frozen: $axisName=$roiStart..$roiEnd of $axisLen")
            } else {
                Log.d("UF_RX", "spatial ROI calibrated: $axisName=$roiStart..$roiEnd of $axisLen")
            }
        }

        var lo: Double = threshold - swing / 2.0
        var hi: Double = threshold + swing / 2.0
        if (!spatialStarted) {
            lo = Double.MAX_VALUE
            hi = -Double.MAX_VALUE
            for (p in axisHist) {
                for (y in spatialRoiStart..spatialRoiEnd) {
                    val v = p[y].toDouble()
                    if (v < lo) lo = v
                    if (v > hi) hi = v
                }
            }
            if (hi < 60f) return
            val frameSwing = (hi - lo).toDouble()
            threshold = lo + 0.50 * frameSwing
            swing = frameSwing
            contrast = if (hi + lo > 0) frameSwing / (hi + lo) * 100.0 else 0.0
        }

        if (!spatialStarted && spatialBandCenters.size != bars) {
            val hot = detectOneHotCenter(axisProf, axisLen)
            if (hot != null) {
                // The same bar is visible for several camera frames. Keep only distinct centers
                // so one slow sweep produces exactly one entry per bar.
                val minGap = axisLen / (bars * 3)
                if (hotCenters.none { abs(it - hot) < minGap }) hotCenters.addLast(hot)
                if (hotCenters.size > bars * 2 + 2) hotCenters.removeFirst()
                val cal = calibratedHotCenters(bars)
                if (cal != null) {
                    spatialBandCenters = cal.first
                    spatialBandHalf = cal.second
                    hotCenters.clear()
                    Log.d("UF_RX", "spatial bars calibrated from one-hot sweep: centers=${cal.first.joinToString(",")} half=${cal.second}")
                }
            } else {
                hotCenters.clear()
            }
            if (spatialBandCenters.size != bars) {
                val detected = detectSpatialBands(axisProf, bars, spatialRoiStart, spatialRoiEnd)
                if (detected != null) {
                    spatialBandCenters = detected.first
                    spatialBandHalf = detected.second
                    Log.d("UF_RX", "spatial bands detected from current profile: centers=${detected.first.joinToString(",")} half=${detected.second}")
                }
            }
        }
        val band = (spatialRoiEnd - spatialRoiStart + 1).toDouble() / bars
        val half = if (spatialBandCenters.size == bars) spatialBandHalf
                   else maxOf(2, (band * 0.30).toInt())
        val bandLumas = StringBuilder()
        val wordSoft = ArrayList<Int>(bars)
        for (i in 0 until bars) {
            val center = if (spatialBandCenters.size == bars) spatialBandCenters[i]
                         else (spatialRoiStart + (i + 0.5) * band).toInt()
            var sum = 0.0
            var n = 0
            for (y in maxOf(0, center - half)..minOf(axisLen - 1, center + half)) {
                sum += axisProf[y]; n++
            }
            val lum = if (n > 0) (sum / n).toInt() else lo.toInt()
            if (i > 0) bandLumas.append(',')
            bandLumas.append(lum)

            // AE changes the whole-frame brightness from one camera frame to the next, so a
            // single global threshold misclassifies dim bars. Track a short per-bar min/max
            // instead; fall back to the global threshold until both bit levels are observed.
            val hist = bandLumaHist[i]
            hist.addLast(lum)
            if (hist.size > 60) hist.removeFirst()
            val barLo = hist.minOrNull() ?: lo.toInt()
            val barHi = hist.maxOrNull() ?: hi.toInt()
            if (hist.size >= 12 && barHi - barLo >= 25) {
                wordSoft.add(softFromLuma(lum, (barLo + barHi) / 2.0, (barHi - barLo).toDouble()))
            } else {
                wordSoft.add(softFromLuma(lum, threshold, swing))
            }
        }
        spatialFrameCount++

        // The frame is PREAMBLE (alternating bars) | START (all bars white) | body. Use that
        // distinctive transition to discard camera frames captured before TX began; otherwise
        // the parser sees a false START in the static app UI.
        val allHigh = wordSoft.all { it >= 40 }
        val alternating = wordSoft.indices.all { i ->
            if (i % 2 == 0) wordSoft[i] >= 0 else wordSoft[i] <= 0
        } || wordSoft.indices.all { i ->
            if (i % 2 == 0) wordSoft[i] <= 0 else wordSoft[i] >= 0
        }
        if (!spatialStarted) {
            if (alternating) {
                spatialPreambleSeen++
                spatialSoft.clear()
            } else if (allHigh && spatialPreambleSeen > 0) {
                spatialStarted = true
                spatialStartFrame = spatialFrameCount
                spatialSoft.clear()
                // Insert a known preamble placeholder so parseFrameSoft's START index remains
                // PREAMBLE_BITS; the observed all-white word is the real START marker.
                repeat(UflashFrame.PREAMBLE_BITS) { spatialSoft.add(0) }
                spatialSoft.addAll(wordSoft)
                spatialPreambleSeen = 0
                Log.d("UF_RX", "spatial START locked frame=$spatialFrameCount word=$bandLumas")
            } else {
                if (!allHigh) spatialPreambleSeen = 0
                spatialSoft.clear()
            }
        } else {
            spatialSoft.addAll(wordSoft)
            if (spatialSoft.size > 20_000) {
                spatialSoft.subList(0, spatialSoft.size - 16_000).clear()
            }
        }

        if (spatialStarted) {
            val softStr = wordSoft.joinToString("") { if (it >= 40) "1" else if (it <= -40) "0" else "." }
            val preambleWords = UflashFrame.PREAMBLE_BITS / bars
            Log.d("UF_RX", "spatial word frame=$spatialFrameCount idx=${spatialFrameCount - spatialStartFrame + preambleWords} bits=$softStr lumas=$bandLumas")
        }
        if (true) {
            val profSample = StringBuilder()
            for (j in 0 until 64) {
                val y = (j * (height - 1) / 63)
                if (j > 0) profSample.append(',')
                profSample.append(prof[y].toInt())
            }
            val softStr = wordSoft.joinToString("") { if (it >= 40) "1" else if (it <= -40) "0" else "." }
            val colSample = StringBuilder()
            if (colProf != null) {
                for (j in 0 until 64) {
                    val x = (j * (colProf.size - 1) / 63)
                    if (j > 0) colSample.append(',')
                    colSample.append(colProf[x].toInt())
                }
            }
            Log.d("UF_RX", "spatial axis=$axisName rowS=$rowScore colS=$colScore prof=$profSample col=$colSample ROI=${spatialRoiStart}..${spatialRoiEnd} centers=${spatialBandCenters.joinToString(",")} half=$spatialBandHalf bands=$bandLumas soft=$softStr thr=${threshold.toInt()} sw=${swing.toInt()} started=$spatialStarted")
        }

        val now = System.currentTimeMillis()
        if (!decodeBusy && now - lastDecodeTryMs >= 300 && swing > 0.0 && spatialSoft.size >= 40) {
            lastDecodeTryMs = now
            decodeBusy = true
            val snapshot = ArrayList(spatialSoft)
            decodeHandler?.post {
                try {
                    val parsed = UflashLink.parseFrameSoft(snapshot, puncturing, -1)
                    if (parsed != null) {
                        decodedCount++
                        lastDecoded = parsed.first.joinToString("")
                        onDecoded?.invoke(parsed.first)
                        log("RX decoded frame #$decodedCount (${parsed.first.size} bits, spatial $bars-bar frame=$spatialFrameCount)")
                        h.post {
                            spatialSoft.clear()
                            spatialPreambleSeen = 0
                            spatialStarted = false
                            rowSamples.clear()
                            softBuf.clear()
                        }
                    } else {
                        Log.d("UF_RX", "spatial parse fail: ${UflashLink.lastFailure} soft=${spatialSoft.size}")
                    }
                } finally {
                    decodeBusy = false
                }
            } ?: run { decodeBusy = false }
        }

        if (now - lastStatusMs >= 250) {
            lastStatusMs = now
            h.post {
                status(String.format(
                    Locale.US,
                    "RX  %.1f fps | thr %.0f | swing %.0f | contrast %.0f%% | spatial bits %d | decoded %d\nlast: %s",
                    fpsEst, threshold, swing, contrast, spatialSoft.size, decodedCount,
                    if (lastDecoded.length > 32) lastDecoded.take(32) + "…" else lastDecoded
                ))
            }
        }
    }

    /** Number of hysteresis-qualified bright/dark transitions along one profile. */
    private fun transitionCount(p: FloatArray): Int {
        if (p.size < 16) return 0
        // Raw rows oscillate with sensor noise; count transitions on 32-bin means instead.
        val bins = 32
        val smooth = FloatArray(bins)
        for (i in 0 until bins) {
            val a = i * p.size / bins
            val b = maxOf(a + 1, (i + 1) * p.size / bins)
            var sum = 0f
            for (j in a until b) sum += p[j]
            smooth[i] = sum / (b - a)
        }
        val lo = smooth.minOrNull() ?: return 0
        val hi = smooth.maxOrNull() ?: return 0
        val range = hi - lo
        if (range < 25f) return 0
        val high = lo + 0.65f * range
        val low = lo + 0.35f * range
        var state = -1
        var count = 0
        for (v in smooth) {
            if (state <= 0 && v >= high) { state = 1; count++ }
            else if (state >= 0 && v <= low) { state = 0; count++ }
        }
        return count
    }

    /** Center of a single dominant bright band, else null (preamble/START have more). */
    private fun detectOneHotCenter(p: FloatArray, length: Int): Int? {
        if (length < 64) return null
        val lo = p.minOrNull() ?: return null
        val hi = p.maxOrNull() ?: return null
        if (hi < 100f || hi - lo < 40f) return null
        val threshold = lo + 0.65f * (hi - lo)
        val runs = ArrayList<Pair<Int, Int>>()
        var start = -1
        for (i in 0..length) {
            val bright = i < length && p[i] >= threshold
            if (bright && start < 0) start = i
            if (!bright && start >= 0) { runs.add(Pair(start, i - 1)); start = -1 }
        }
        val minW = maxOf(8, length / 40)
        val maxW = length / 3
        // Screen-edge slivers and blur tails create extra sub-threshold runs; only a single
        // bar-sized bright run is a valid one-hot calibration observation.
        val significant = runs.filter { it.second - it.first + 1 in minW..maxW }
        if (significant.size != 1) return null
        val run = significant[0]
        return (run.first + run.second) / 2
    }

    /** Four evenly spaced centers from a completed one-hot sweep. */
    private fun calibratedHotCenters(bars: Int): Pair<IntArray, Int>? {
        if (hotCenters.size < bars) return null
        val centers = hotCenters.takeLast(bars).sorted()
        val gaps = IntArray(bars - 1) { centers[it + 1] - centers[it] }
        val median = gaps.sorted()[gaps.size / 2]
        if (median <= 0 || gaps.any { it < median * 0.6 || it > median * 1.6 }) return null
        return Pair(centers.toIntArray(), maxOf(3, median / 4))
    }

    /** Number of bright bands in the max-luma profile; used to pick the bar axis. */
    private fun brightRunCount(hist: ArrayDeque<FloatArray>, length: Int, bars: Int): Int {
        if (hist.size < 6 || length < bars * 4) return 0
        val max = FloatArray(length) { -Float.MAX_VALUE }
        for (p in hist) {
            val n = minOf(length, p.size)
            for (i in 0 until n) if (p[i] > max[i]) max[i] = p[i]
        }
        val overallMax = max.maxOrNull() ?: return 0
        if (overallMax < 100f) return 0
        val threshold = overallMax * 0.65f
        val minLen = maxOf(4, length / 100)
        var count = 0
        var start = -1
        for (i in 0..length) {
            val bright = i < length && max[i] >= threshold
            if (bright && start < 0) start = i
            if (!bright && start >= 0) {
                if (i - start >= minLen) count++
                start = -1
            }
        }
        return count
    }

    /** Bright stripe centers from the current luma profile, constrained to the calibrated ROI. */
    private fun detectSpatialBands(
        prof: FloatArray, bars: Int, roiStart: Int, roiEnd: Int
    ): Pair<IntArray, Int>? {
        val length = prof.size
        val lo = maxOf(0, roiStart)
        val hi = minOf(length - 1, roiEnd)
        if (hi - lo < bars * 8) return null
        var overallMax = 0f
        for (i in lo..hi) overallMax = maxOf(overallMax, prof[i])
        if (overallMax < 100f) return null
        val threshold = overallMax * 0.65f
        val runs = ArrayList<Pair<Int, Int>>()
        var start = -1
        for (i in lo..hi) {
            if (prof[i] >= threshold) {
                if (start < 0) start = i
            } else if (start >= 0) {
                runs.add(Pair(start, i - 1)); start = -1
            }
        }
        if (start >= 0) runs.add(Pair(start, hi))
        val minLen = maxOf(6, (hi - lo + 1) / 60)
        val bright = runs.filter { it.second - it.first + 1 >= minLen }
        if (bright.size < bars) return null

        // Only accept a regular sequence of bands; anything else is a screen edge or noise and
        // the caller falls back to evenly spaced samples inside the ROI.
        val chosen = bright.take(bars)
        val centers = IntArray(bars) { (chosen[it].first + chosen[it].second) / 2 }
        val gaps = IntArray(bars - 1) { centers[it + 1] - centers[it] }
        val median = gaps.sorted()[gaps.size / 2]
        if (median <= 0 || gaps.any { it < median * 0.8 || it > median * 1.25 }) return null
        val shortest = chosen.minOf { it.second - it.first + 1 }
        val half = minOf(median / 3, maxOf(3, shortest / 3))
        return Pair(centers, maxOf(6, half))
    }

    /** Longest contiguous band of rows whose luma alternates with the screen bars. */
    private fun detectSpatialRoi(
        hist: ArrayDeque<FloatArray>, height: Int
    ): Pair<Int, Int>? {
        if (hist.size < 6) return null
        val min = FloatArray(height) { Float.MAX_VALUE }
        val max = FloatArray(height) { -Float.MAX_VALUE }
        for (p in hist) {
            val n = minOf(height, p.size)
            for (y in 0 until n) {
                val v = p[y]
                if (v < min[y]) min[y] = v
                if (v > max[y]) max[y] = v
            }
        }
        var maxRange = 0f
        var overallMax = 0f
        for (y in 0 until height) {
            maxRange = maxOf(maxRange, max[y] - min[y])
            overallMax = maxOf(overallMax, max[y])
        }
        if (maxRange < 30f || overallMax < 120f) return null

        // The screen's white bands are much brighter than any background in the camera view.
        // Using the peak level rather than only the luma range keeps the whole screen during
        // all-white START frames, when row-to-row variation temporarily disappears.
        val peakThreshold = overallMax * 0.65f
        val minRange = maxOf(20f, maxRange * 0.15f)
        var bestStart = -1
        var bestEnd = -1
        var curStart = -1
        for (y in 0 until height) {
            val candidate = max[y] >= peakThreshold && (max[y] - min[y] >= minRange || max[y] >= overallMax * 0.85f)
            if (candidate) {
                if (curStart < 0) curStart = y
            } else if (curStart >= 0) {
                if (y - curStart > bestEnd - bestStart) {
                    bestStart = curStart; bestEnd = y - 1
                }
                curStart = -1
            }
        }
        if (curStart >= 0 && height - curStart > bestEnd - bestStart) {
            bestStart = curStart; bestEnd = height - 1
        }
        if (bestStart < 0 || bestEnd - bestStart < height / 12) return null
        return Pair(maxOf(0, bestStart - 2), minOf(height - 1, bestEnd + 2))
    }

    private fun softFromLuma(luma: Int, thr: Double, sw: Double): Int {
        if (sw <= 0.0) return 0
        val v = ((luma - thr) / (sw / 2.0) * 110.0).toInt()
        return max(-127, min(127, v))
    }

    /** Frame observation inside [start, end), or an erasure when no camera frame covers it. */
    private fun softForSlot(
        samples: List<RowSample>, start: Long, end: Long, thr: Double, sw: Double,
        periodNs: Long = bitPeriodNs
    ): Int {
        if (samples.isEmpty() || end <= start) return 0
        var lo = 0
        var hi = samples.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (samples[mid].t < start) lo = mid + 1 else hi = mid
        }
        if (lo >= samples.size || samples[lo].t >= end) return 0
        val v = softFromLuma(samples[lo].luma, thr, sw)
        // A 33 ms camera strip drifts across 30 ms slots. When it lands within a few ms of a
        // boundary, timestamp jitter can assign it to the neighbouring (possibly opposite) bit.
        // Attenuate rather than hard-decide those samples; RLL/Viterbi handle soft erasures well.
        val edge = minOf(periodNs / 10, 3_000_000L)
        val dist = minOf(samples[lo].t - start, end - samples[lo].t)
        return if (dist < edge) (v * dist.toDouble() / edge).toInt() else v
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

        if (modulation == "4-PPM") {
            tryDecodePpm(samples, thr, sw, bp, subPeriodNs, frameTs, cameraHandler)
            return
        }

        val markerBits = UflashFrame.PREAMBLE_BITS + UflashFrame.START_BITS
        val needNs = markerBits.toLong() * bp
        val lastT = samples.last().t
        val firstT = samples.first().t

        fun expectedAt(t: Long): Int {
            if (t < 0) return 0
            val k = (t / bp).toInt()
            return if (k < UflashFrame.PREAMBLE_BITS) (if (k % 2 == 0) 1 else -1) else 1
        }

        fun slotValue(t0: Long, k: Int): Int =
            softForSlot(samples, t0 + k.toLong() * bp, t0 + (k + 1L) * bp, thr, sw)

        fun scoreAt(t0: Long): Int {
            // Correlate against the known preamble waveform at each camera sample's own
            // timestamp. Nominal bit-slot scoring creates false erasures once the bit period is
            // shorter than the 33 ms frame period: some slots contain no strip, others two.
            var lo = 0
            var hi = samples.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (samples[mid].t < t0) lo = mid + 1 else hi = mid
            }
            var i = lo
            val stop = t0 + needNs
            var score = 0
            while (i < samples.size && samples[i].t < stop) {
                score += expectedAt(samples[i].t - t0) * softFromLuma(samples[i].luma, thr, sw)
                i++
            }
            return score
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
            // About needNs/33ms frames carry the preamble; require roughly half of the
            // maximum possible correlation before accepting a lock.
            if (bestScore < 600) return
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
        val erasures = soft.count { it == 0 }
        Log.d("UF_RX", "tryDecode span=${(lastT - firstT) / 1_000_000}ms " +
            "lockAt=${(t0 - firstT) / 1_000_000}ms maxBits=$maxBits erasures=$erasures")

        // Variable-length experiment: read LEN from the frame instead of assuming 980 bits.
        // START comes from the preamble lock: the first START bit is often edge-attenuated
        // below the marker threshold, so searching for an 8-high run picks bit 17 and shifts
        // the whole frame. STOP is searched normally (no erasures at 35 ms).
        var parsed = UflashLink.parseFrameSoft(
            soft, puncturing, -1, UflashFrame.PREAMBLE_BITS, -1)
        // The LED strip is only ~1.7 ms of readout per 33 ms frame. With a 35 ms bit period the
        // strip drifts across a slot, and a sub-millisecond error in the row timestamp model can
        // push a few edge samples into the wrong slot. Refine the preamble phase against CRC.
        if (parsed == null && maxBits >= 1477) {
            // At 30 fps the preamble correlation peak is only a few ms wide. Search a full
            // half-bit in fine steps, nearest correction first, and let CRC pick the phase.
            val step = maxOf(50_000L, bp / 64)
            for (mag in 1..64) {
                var done = false
                for (sign in if (mag % 2 == 0) intArrayOf(1, -1) else intArrayOf(-1, 1)) {
                    val alt = t0 + sign * mag * step
                    if (alt < firstT || alt > lastT || lastT < alt + needNs) continue
                    val altMax = minOf(2500, ((lastT - alt) / bp).toInt() + 1)
                    if (altMax < 40) continue
                    val altSoft = ArrayList<Int>(altMax)
                    for (k in 0 until altMax) altSoft.add(slotValue(alt, k))
                    val altParsed = UflashLink.parseFrameSoft(
                        altSoft, puncturing, -1, UflashFrame.PREAMBLE_BITS, -1)
                    if (altParsed != null) {
                        parsed = altParsed
                        softBuf = altSoft
                        Log.d("UF_RX", "phase refined by ${sign * mag * step / 1000}us")
                        done = true
                        break
                    }
                }
                if (done) break
            }
        }
        if (parsed != null) {
            val payload = parsed.first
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
        } else {
            Log.d("UF_RX", "parse fail: ${UflashLink.lastFailure}")
        }
    }

    /**
     * 4-PPM receiver. TX groups two frame bits into one of four sub-slots, so frame bits are
     * recovered by soft-comparing the four sub-slot observations of each symbol. In this
     * experiment each sub-slot is one full bit period so a 30 fps camera observes every slot.
     * The OOK path above is untouched.
     */
    private fun tryDecodePpm(
        samples: List<RowSample>, thr: Double, sw: Double,
        bp: Long, subNs: Long, frameTs: Long, cameraHandler: Handler
    ) {
        if (sw <= 0.0 || samples.size < 100 || subNs <= 0L) return

        val symNs = subNs * 4L
        val preambleSymbols = UflashFrame.PREAMBLE_BITS / 2
        val startSymbols = UflashFrame.START_BITS / 2
        val markerSymbols = preambleSymbols + startSymbols
        val needNs = markerSymbols.toLong() * symNs
        val lastT = samples.last().t
        val firstT = samples.first().t

        // Preamble bits are 1,0,1,0... so every preamble pair is 10 -> sub-slot 2.
        // START is eight 1s -> pairs 11 -> sub-slot 3.
        fun expectedSub(k: Int): Int = if (k < preambleSymbols) 2 else 3

        fun scoreAt(t0: Long): Int {
            var lo = 0
            var hi = samples.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (samples[mid].t < t0) lo = mid + 1 else hi = mid
            }
            var i = lo
            val stop = t0 + needNs
            var score = 0
            while (i < samples.size && samples[i].t < stop) {
                val rel = samples[i].t - t0
                val k = (rel / symNs).toInt()
                val s = ((rel % symNs) / subNs).toInt()
                val v = softFromLuma(samples[i].luma, thr, sw)
                // A dark frame is not evidence for any sub-slot: with one-hot PPM, darkness
                // at three sub-slots would otherwise produce a strong false lock before TX.
                if (v > 0) score += if (s == expectedSub(k)) v else -v
                i++
            }
            return score
        }

        if (lockedT < 0L) {
            if (lastT - firstT < needNs + symNs) return
            val coarse = maxOf(500_000L, subNs / 2)
            val fine = maxOf(10_000L, subNs / 64)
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
            if (bestScore < 600) return
            lockedT = bestT
            lockedScore = bestScore
            Log.d("UF_RX", "PPM preamble lock t=$bestT score=$bestScore")
        }

        val t0 = lockedT
        if (t0 < firstT || t0 > lastT) {
            lockedT = -1L
            lockedScore = 0
            return
        }
        if (lastT < t0 + needNs) return

        // Variable-length experiment: collect all available symbols and let the parser find
        // STOP from the soft stream, instead of assuming a 980-bit frame (which delays any
        // decode attempt until ~104 s of samples have arrived).
        fun softAt(base: Long): Pair<List<Int>, Int> {
            val maxSymbols = minOf(1300, ((lastT - base) / symNs).toInt() + 1)
            if (maxSymbols < 12) return Pair(emptyList(), 0)
            val sub = ArrayList<Int>(maxSymbols * 4)
            for (j in 0 until maxSymbols * 4) {
                sub.add(softForSlot(
                    samples,
                    base + j.toLong() * subNs,
                    base + (j + 1L) * subNs,
                    thr, sw, subNs
                ))
            }
            val out = ArrayList<Int>(maxSymbols * 2)
            var erasures = 0
            var s = 0
            while (s < maxSymbols) {
                val a = sub[s * 4]
                val b = sub[s * 4 + 1]
                val c = sub[s * 4 + 2]
                val d = sub[s * 4 + 3]
                val sum = a + b + c + d
                // Higher is better: candidate sub-slot ON, the other three OFF.
                val score = intArrayOf(4 * a - sum, 4 * b - sum, 4 * c - sum, 4 * d - sum)
                // TX maps (first bit, second bit) to 2*first + second; emit MSB first.
                for (bitPos in 1 downTo 0) {
                    var best1 = Int.MIN_VALUE
                    var best0 = Int.MIN_VALUE
                    for (sym in 0..3) {
                        if (((sym shr bitPos) and 1) == 1) best1 = maxOf(best1, score[sym])
                        else best0 = maxOf(best0, score[sym])
                    }
                    val v = maxOf(-127, minOf(127, best1 - best0))
                    if (v == 0) erasures++
                    out.add(v)
                }
                s++
            }
            return Pair(out, erasures)
        }

        val (soft, erasures) = softAt(t0)
        Log.d("UF_RX", "PPM tryDecode span=${(lastT - firstT) / 1_000_000}ms " +
            "bit=${bp / 1_000_000}ms lockAt=${(t0 - firstT) / 1_000_000}ms " +
            "symbols=${soft.size / 2} erasures=$erasures")

        var parsed = if (soft.size >= 40)
            UflashLink.parseFrameSoft(soft, puncturing, -1, UflashFrame.PREAMBLE_BITS, -1)
        else null

        if (parsed == null && soft.size >= 40) {
            val step = maxOf(50_000L, subNs / 64)
            for (mag in 1..128) {
                var done = false
                for (sign in if (mag % 2 == 0) intArrayOf(1, -1) else intArrayOf(-1, 1)) {
                    val alt = t0 + sign * mag * step
                    if (alt < firstT || alt > lastT || lastT < alt + needNs) continue
                    val (altSoft, altEr) = softAt(alt)
                    if (altSoft.size < 40) continue
                    val altParsed = UflashLink.parseFrameSoft(
                        altSoft, puncturing, -1, UflashFrame.PREAMBLE_BITS, -1)
                    if (altParsed != null) {
                        parsed = altParsed
                        Log.d("UF_RX", "PPM phase refined by ${sign * mag * step / 1000}us erasures=$altEr")
                        done = true
                        break
                    }
                }
                if (done) break
            }
        }

        if (parsed != null) {
            val payload = parsed.first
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
            log("RX decoded frame #$decodedCount (${payload.size} bits, PPM, lock=$score)")
        } else {
            Log.d("UF_RX", "PPM parse fail: ${UflashLink.lastFailure}")
        }
    }

    /**
     * Same profile as [rowProfile], for the bottom-up RGBA bytes returned by glReadPixels.
     * The red channel is enough: the flashlight is white and the ROI selection only needs a
     * monotone brightness measure.
     */
    private fun rowProfileRgba(buf: java.nio.ByteBuffer, w: Int, h: Int): FloatArray {
        val colSum = LongArray(w)
        var by = 0
        while (by < h) {
            val base = (h - 1 - by) * w * 4
            var x = 0
            while (x < w) { colSum[x] += (buf.get(base + x * 4).toInt() and 0xFF).toLong(); x++ }
            by += 4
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
            val base = (h - 1 - y) * w * 4 + bestX * 4
            var s = 0
            for (x in 0 until win) s += buf.get(base + x * 4).toInt() and 0xFF
            out[y] = s.toFloat() / win
        }
        return out
    }

    /** Mean luma per sensor row over the brightest column band (LED ROI). */
    /** Mean luma per sensor column over the brightest row band; used to detect rotated screens. */
    private fun colProfile(buf: java.nio.ByteBuffer, rs: Int, ps: Int, w: Int, h: Int): FloatArray {
        val rowSum = LongArray(h)
        var y = 0
        while (y < h) {
            val base = y * rs
            var x = 0
            while (x < w) { rowSum[y] += (buf.get(base + x * ps).toInt() and 0xFF).toLong(); x += 4 }
            y++
        }
        // A wide averaging window smears slanted screen bars together. Screen mode samples a
        // narrow strip so the individual stripes stay distinct in the column profile.
        val win = if (modulation.startsWith("Screen")) 16 else maxOf(16, h / 8)
        var cur = 0L
        for (j in 0 until win) cur += rowSum[j]
        var best = cur; var bestY = 0
        for (j in 1..(h - win)) {
            cur += rowSum[j + win - 1] - rowSum[j - 1]
            if (cur > best) { best = cur; bestY = j }
        }
        val out = FloatArray(w)
        for (x in 0 until w) {
            var s = 0L
            for (j in bestY until bestY + win) s += buf.get(j * rs + x * ps).toInt() and 0xFF
            out[x] = s.toFloat() / win
        }
        return out
    }

    private fun rowProfile(buf: java.nio.ByteBuffer, rs: Int, ps: Int, w: Int, h: Int): FloatArray {
        val colSum = LongArray(w)
        var r = 0
        while (r < h) {
            val base = r * rs
            for (x in 0 until w) colSum[x] += (buf.get(base + x * ps).toInt() and 0xFF).toLong()
            r += 4
        }
        val win = if (modulation.startsWith("Screen")) 16 else maxOf(16, w / 8)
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
