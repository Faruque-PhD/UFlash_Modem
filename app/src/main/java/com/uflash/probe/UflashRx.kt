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
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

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
    private val log: (String) -> Unit,
    private val diagnostic: (String) -> Unit = { Log.d("UF_RX", it) }
) {
    companion object {
        /** Paper-style rolling-shutter OOK: one LED ON/OFF slot per 1/bitPeriod second. */
        const val MOD_ROLLING = "RS-OOK"

        /** This A34 sensor exposes image rows in the reverse of readout order. */
        const val RS_ROWS_REVERSED = false

        /**
         * 60FPS_tests: Camera2 constrained high-speed sessions crash this Samsung HAL, and the
         * legacy Camera1 GL/SurfaceTexture path returned blank frames. Use Camera1 NV21 preview
         * callbacks instead: they deliver real pixel buffers, which we timestamp at callback
         * time and analyse on the RX handler thread.
         *
         * Rolling-shutter mode deliberately stays on Camera2 YUV so that real sensor timestamps
         * and SENSOR_ROLLING_SHUTTER_SKEW metadata are available; row-to-time mapping is the
         * whole physical layer in that mode.
         */
        const val USE_CAMERA1_HIGH_SPEED = true

        /** At or above this fps, bypass the 30-fps Camera2 YUV path. */
        const val HIGH_SPEED_MIN_FPS = 31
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

    @Volatile var active = false
    @Volatile private var skewNs = 0L
    @Volatile private var actualExpNs = 0L
    @Volatile private var fpsEst = 0.0
    @Volatile private var threshold = 128.0
    @Volatile private var swing = 0.0
    @Volatile private var contrast = 0.0
    @Volatile private var decodedCount = 0
    @Volatile private var lastDecoded = ""

    // Persisted link metrics. These are snapshots of receiver measurements, not RF measurements.
    @Volatile private var referenceBits: List<Int> = emptyList()
    @Volatile private var decodeAttempts = 0L
    @Volatile private var decodeFailures = 0L
    @Volatile private var lastErasures = 0
    @Volatile private var lastSoftBits = 0
    @Volatile private var lastBer: Double? = null
    @Volatile private var lastBitErrors = -1
    @Volatile private var lastBitsCompared = 0
    @Volatile private var lumaLo = 0.0
    @Volatile private var lumaHi = 0.0
    @Volatile private var lumaSwing = 0.0
    @Volatile private var noiseSigma = 0.0
    @Volatile private var snrDbEst = 0.0
    @Volatile private var lastDecodeFailure = ""
    @Volatile private var currentHeight = 0

    private var bitPeriodNs = 0L
    private var subPeriodNs = 0L
    private var modulation = "OOK"
    private var rollingShutter = false
    private var skewLogged = false
    private var expectedBits = -1
    private var puncturing = ConvCodec.RATE_HALF
    private var onDecoded: ((List<Int>) -> Unit)? = null
    private var epochNs = -1L
    private var softBuf = ArrayList<Int>()
    private data class RowSample(
        val t: Long, var luma: Int, var warm: Int = 0, var rows: Int = 1
    )
    private val rowSamples = ArrayList<RowSample>()
    @Volatile private var lockedT = -1L
    @Volatile private var lockedScore = 0
    private var stripRow = -1.0
    @Volatile private var decodeBusy = false
    private val lumaWindow = ArrayDeque<Int>()
    private var ambientOffset = 0.0
    private var motionReject = 0

    @Volatile private var highSpeedActive = false
    private var hsFrames = 0
    private var rollingFrames = 0
    private var previewW = 0
    private var previewH = 0
    private val hsTimestamps = ArrayDeque<Long>()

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
        expectedPayloadBits: Int = -1,
        referencePayload: List<Int> = emptyList(),
        onDecodedFn: (List<Int>) -> Unit
    ) {
        stop()
        active = true
        puncturing = punct
        modulation = modulationArg
        rollingShutter = modulationArg == MOD_ROLLING
        referenceBits = referencePayload.toList()
        expectedBits = if (rollingShutter) {
            if (referenceBits.isNotEmpty()) referenceBits.size else expectedPayloadBits
        } else -1
        onDecoded = onDecodedFn
        bitPeriodNs = bitPeriodMs * 1_000_000L
        subPeriodNs = maxOf(1L, bitPeriodMs) * 1_000_000L
        epochNs = -1L
        softBuf.clear(); rowSamples.clear(); lumaWindow.clear()
        lockedT = -1L; lockedScore = 0
        decodedCount = 0
        decodeAttempts = 0L
        decodeFailures = 0L
        lastErasures = 0
        lastSoftBits = 0
        lastBer = null
        lastBitErrors = -1
        lastBitsCompared = 0
        lastDecodeFailure = ""
        currentHeight = 0
        stripRow = -1.0
        lastDecodeTryMs = 0L
        skewLogged = false
        motionReject = 0
        hsFrames = 0
        rollingFrames = 0
        hsTimestamps.clear()

        val c = cm.getCameraCharacteristics(cameraId)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        // Rolling-shutter mode needs Camera2 metadata (real timestamps + skew) and a 30 fps
        // YUV stream; Camera1 cannot report the row readout span, so never take the HS path.
        highSpeedActive = !rollingShutter && USE_CAMERA1_HIGH_SPEED && fps >= HIGH_SPEED_MIN_FPS
        fpsNs = (1e9 / fps).toLong()
        // Camera1 preview callbacks do not expose SENSOR_ROLLING_SHUTTER_SKEW. This A34 rear
        // camera measured ~20.6 ms in the Camera2 baseline; using the full 33 ms frame period
        // pushed edge samples into neighbouring slots and broke CRC at 35-50 ms.
        // In RS mode the first few frames use fpsNs as a fallback until metadata arrives.
        skewNs = if (highSpeedActive) 20_600_000L else 0L

        val size: Size
        if (highSpeedActive) {
            // The actual size is selected inside startCamera1Preview() from Camera1's own
            // supported-preview list, because Camera2 high-speed size tables differ.
            size = Size(0, 0)
        } else {
            val all = map.getOutputSizes(ImageFormat.YUV_420_888).toList()
            val ok = all.filter {
                val d = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, it)
                d <= 0 || 1e9 / d >= fps - 0.5
            }
            val pool = if (ok.isNotEmpty()) ok else all
            // 4K YUV reports a 20.6 ms skew too but only streams at ~15 fps on this HAL, so it
            // worsens the duty cycle. 1280x720 is the largest size that actually runs at 30 fps.
            size = pool.minByOrNull { abs(it.width * it.height - 1280 * 720).toDouble() }!!
        }
        val expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        var expNs = exposureUs * 1000L
        if (expRange != null) expNs = expNs.coerceIn(expRange.lower, expRange.upper)
        val isoV = if (isoRange != null) iso.coerceIn(isoRange.lower, isoRange.upper) else iso
        val frameNs = maxOf(fpsNs, expNs + 100_000L)
        val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val focusV = if (minFocus > 0f) minFocus else 0f
        val sizeLabel = if (highSpeedActive) "Camera1-preview" else "${size.width}x${size.height}"
        val modeLabel = if (rollingShutter) "RS-YUV" else if (highSpeedActive) "HS-NV21" else "YUV"
        log("RX camera $cameraId $sizeLabel fps=$fps mode=$modeLabel " +
            "exp=${expNs / 1000}us ISO=$isoV bit=${bitPeriodMs}ms mod=$modulation focus=${focusV}d")

        val ht = HandlerThread("uflashrx").also { it.start() }
        thread = ht
        val h = Handler(ht.looper)
        val dt = HandlerThread("uflashdecode").also { it.start() }
        decodeThread = dt
        decodeHandler = Handler(dt.looper)

        if (highSpeedActive) {
            @Suppress("DEPRECATION")
            startCamera1Preview(cameraId, fps, h)
        } else {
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
                    if (rollingShutter && !skewLogged && skewNs > 0L) {
                        skewLogged = true
                        log("RX rolling shutter skew=${skewNs / 1_000_000.0}ms " +
                            "row=${skewNs / 1e6 / size.height * 1e3}us " +
                            "slots/frame=${skewNs.toDouble() / bitPeriodNs}")
                    }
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
                override fun onDisconnected(d: CameraDevice) { active = false; log("RX disconnected"); d.close() }
                override fun onError(d: CameraDevice, e: Int) { active = false; log("RX error $e"); d.close() }
            }, h)
        }

        sm.registerListener(sensorListener,
            sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE), SensorManager.SENSOR_DELAY_NORMAL)
        sm.registerListener(sensorListener,
            sm.getDefaultSensor(Sensor.TYPE_LIGHT), SensorManager.SENSOR_DELAY_NORMAL)
    }

    /**
     * Validated high-fps path for 60FPS_tests.
     *
     * Camera2 constrained high-speed sessions crash this Samsung HAL, and the earlier GL
     * SurfaceTexture readback produced blank frames. Camera1 preview callbacks return real
     * NV21 buffers. We use a preview-only SurfaceTexture as the camera sink and analyse the
     * callback buffers, timestamped with System.nanoTime() at delivery.
     */
    @Suppress("DEPRECATION")
    private fun startCamera1Preview(cameraId: String, fps: Int, h: Handler) {
        val cam = Camera.open(cameraId.toIntOrNull() ?: 0)
        legacyCamera = cam
        val p = cam.parameters

        val sizes = p.supportedPreviewSizes
        val targetArea = if (fps >= 90) 640L * 480L else 1280L * 720L
        val chosen = sizes.minByOrNull {
            abs(it.width.toLong() * it.height.toLong() - targetArea).toDouble()
        } ?: sizes.last()
        previewW = chosen.width
        previewH = chosen.height

        val ranges = p.supportedPreviewFpsRange
        val rangeText = "RX Camera1 preview fps ranges: " +
            ranges.joinToString(" ") { "[${it[0]},${it[1]}]" }
        log(rangeText); Log.d("UF_RX", rangeText)
        val targetFps = fps * 1000
        val range = ranges.filter { it[1] >= targetFps }
            .minByOrNull { abs(it[1] - targetFps) + abs(it[0] - targetFps) / 10.0 }
            ?: ranges.maxWithOrNull(compareBy<IntArray> { it[0] }.thenBy { it[1] })
        if (range != null) {
            p.setPreviewFpsRange(range[0], range[1])
            val rangeSet = "RX Camera1 fps range set to [${range[0]},${range[1]}] for target $fps, size=${previewW}x${previewH}"
            log(rangeSet); Log.d("UF_RX", rangeSet)
        }

        p.previewFormat = ImageFormat.NV21
        p.setPreviewSize(previewW, previewH)
        if (p.supportedFocusModes.contains(Camera.Parameters.FOCUS_MODE_FIXED))
            p.focusMode = Camera.Parameters.FOCUS_MODE_FIXED
        if (p.isAutoExposureLockSupported) p.autoExposureLock = false
        if (p.isAutoWhiteBalanceLockSupported) p.autoWhiteBalanceLock = false
        p.exposureCompensation = 0
        cam.parameters = p

        // A preview surface is required before startPreview(). We do not read this texture;
        // the NV21 preview callbacks below are the frames we analyse.
        glReader = GlFrameReader(previewW, previewH, h, { _, _ -> }, previewOnly = true)
        // SurfaceTexture carries the camera's real frame timestamp. Pair it with the NV21
        // preview callback so row samples are not timestamped by callback-delivery jitter.
        hsTimestamps.clear()
        glReader!!.surfaceTexture.setOnFrameAvailableListener({ st ->
            // Some HALs emit 0 for the first frames; that would poison the decode epoch.
            if (st.timestamp > 0L) hsTimestamps.addLast(st.timestamp)
        }, h)
        cam.setPreviewTexture(glReader!!.surfaceTexture)

        val bufSize = previewW * previewH * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8
        repeat(4) { cam.addCallbackBuffer(ByteArray(bufSize)) }
        cam.setPreviewCallbackWithBuffer { data, _ ->
            val copy = data.copyOf()
            cam.addCallbackBuffer(data)
            val fallbackTs = System.nanoTime()
            h.post {
                val ts = if (hsTimestamps.isNotEmpty()) hsTimestamps.removeFirst() else fallbackTs
                try {
                    analyzeNv21(copy, previewW, previewH, ts, h)
                } catch (e: Exception) {
                    log("analyze error: $e")
                }
            }
        }
        cam.startPreview()

        // Lock exposure/white balance after a short warm-up so strip luma is stable. The
        // per-frame adaptive threshold still compensates for residual brightness changes.
        h.postDelayed({
            try {
                val locked = cam.parameters
                if (locked.isAutoExposureLockSupported) locked.autoExposureLock = true
                if (locked.isAutoWhiteBalanceLockSupported) locked.autoWhiteBalanceLock = true
                cam.parameters = locked
                log("RX Camera1 AE/AWB locked")
            } catch (e: Exception) { log("RX AE lock failed: $e") }
        }, 600)

        log("RX streaming Camera1 NV21 ${previewW}x${previewH} @ $fps fps. " +
            "Point the TX flash at this camera.")
    }

    private fun analyzeNv21(data: ByteArray, w: Int, h: Int, ts: Long, handler: Handler) {
        analyzeProfile(rowProfile(java.nio.ByteBuffer.wrap(data), w, 1, w, h), ts, h, handler)
    }

    fun stop() {
        active = false
        try { session?.stopRepeating() } catch (e: Exception) {}
        try { session?.close() } catch (e: Exception) {}
        try { device?.close() } catch (e: Exception) {}
        try { reader?.close() } catch (e: Exception) {}
        try {
            legacyCamera?.setPreviewCallbackWithBuffer(null)
            legacyCamera?.stopPreview()
            legacyCamera?.release()
        } catch (e: Exception) {}
        legacyCamera = null
        highSpeedActive = false
        hsFrames = 0
        hsTimestamps.clear()
        skewNs = 0L
        try { glReader?.release() } catch (e: Exception) {}
        thread?.quitSafely()
        decodeThread?.quitSafely()
        decodeBusy = false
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
        analyzeProfile(
            rowProfile(plane.buffer, plane.rowStride, plane.pixelStride, img.width, img.height),
            img.timestamp, img.height, h)
    }

    /** Shared rolling-shutter analyser for YUV frames and GL/RGBA high-speed frames. */
    private fun analyzeProfile(prof: FloatArray, ts: Long, height: Int, h: Handler) {
        if (motionReject > 0) { motionReject--; return } // IMU gating: drop blurred frame
        if (lastFrameNs > 0) {
            val dt = (ts - lastFrameNs) / 1e6
            if (dt in 1.0..500.0) fpsEst = fpsEst * 0.9 + (1000.0 / dt) * 0.1
        }
        lastFrameNs = ts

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
            if (rollingShutter) {
                // Peak luma is dominated by stripe edges. The fraction of rows in a slot that
                // are warmer than 15% of the frame swing is a much cleaner ON/OFF measure;
                // map it to 0..255 and use a 12% decision level.
                threshold = 0.12 * 255.0 + ambientOffset
                swing = 255.0
            } else {
                threshold = lo + 0.55 * frameSwing + ambientOffset
                swing = frameSwing
            }
        }
        contrast = if (hi + lo > 0) frameSwing / (hi + lo) * 100.0 else 0.0
        currentHeight = height
        lumaLo = lo
        lumaHi = hi
        lumaSwing = frameSwing
        noiseSigma = estimateNoiseSigma(prof, lo, hi)
        // This is an optical OOK SNR proxy: on/off luma separation against dark-row noise.
        // It is not an RF SNR and it is not calibrated in absolute optical power.
        snrDbEst = if (frameSwing > 0.0 && noiseSigma > 0.0) {
            (20.0 * log10(max(1.0, frameSwing) / max(1.0, 2.0 * noiseSigma)))
                .coerceIn(-20.0, 80.0)
        } else 0.0

        if (highSpeedActive && ++hsFrames % 30 == 0) {
            diagnostic("HS frame n=$hsFrames lo=${lo.toInt()} hi=${hi.toInt()} " +
                "swing=${frameSwing.toInt()} contrast=${"%.1f".format(contrast)} " +
                "snr=${"%.1f".format(snrDbEst)}dB fps=${"%.1f".format(fpsEst)} rows=$height")
        }

        if (rollingShutter) {
            // Paper-style physical layer: the rolling shutter is a row-addressable ADC. Bin the
            // ROI luma profile into LED slots using the measured sensor readout skew. At 30 fps
            // and ~20.6 ms skew a 2 ms slot yields ~10 samples/frame instead of one, which is
            // what makes a 180 bps-class raw stream possible on this hardware.
            addRollingSamples(prof, ts, height)
        } else {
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
        }
        // Bound memory. RS mode emits ~10 samples/frame (~300/s), legacy mode ~30/s.
        if (rowSamples.size > 20_000) {
            rowSamples.subList(0, rowSamples.size - 15_000).clear()
        }

        // Decode on a separate thread: the camera callback must not be blocked by the
        // phase search, or ImageReader drops frames and creates artificial erasures.
        val decodeNow = System.currentTimeMillis()
        if (!decodeBusy && decodeNow - lastDecodeTryMs >= 1000 &&
            swing > 0.0 && rowSamples.size >= 100) {
            diagnostic("DECODE POST busy=$decodeBusy dt=${decodeNow - lastDecodeTryMs} " +
                "swing=${swing.toInt()} samples=${rowSamples.size} handler=${decodeHandler != null}")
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
     * Convert one rolling-shutter frame into one soft observation per LED slot.
     *
     * Sensor row y was exposed at `frameStart + y * rowNs`, where rowNs comes from
     * SENSOR_ROLLING_SHUTTER_SKEW (or fpsNs before metadata arrives). We map every row of the
     * ROI profile into its LED slot and keep the brightest row in that slot: a bright LED blob
     * occupies only a few tens of rows, so a mean over the whole slot would dilute it.
     */
    private fun addRollingSamples(prof: FloatArray, ts: Long, height: Int) {
        val rowNs = if (skewNs > 0) skewNs.toDouble() / height else fpsNs.toDouble() / height
        if (rowNs <= 0.0 || bitPeriodNs <= 0L || height <= 0) return
        if (epochNs < 0) epochNs = ts
        val frameStart = ts - epochNs
        val frameEnd = frameStart + (height * rowNs).toLong()
        val bp = bitPeriodNs

        val firstSlot = Math.floorDiv(frameStart, bp)
        val lastSlot = Math.floorDiv(frameEnd + bp - 1L, bp)
        val floor = prof.minOrNull() ?: 0f
        val peak = prof.maxOrNull() ?: 0f
        val span = peak - floor
        val warmCut = floor + 0.15 * span
        fun merge(dst: RowSample, src: RowSample) {
            dst.luma = maxOf(dst.luma, src.luma)
            dst.warm += src.warm
            dst.rows += src.rows
        }
        val frameSamples = ArrayList<RowSample>()
        var pending: RowSample? = null
        for (k in firstSlot..lastSlot) {
            val slotStart = k * bp
            val slotEnd = slotStart + bp
            // Use floating-point row times: truncating the 28.5746 us row period to 28 us
            // accumulated ~0.4 ms per frame and created spurious one-row slots.
            val t0Row = Math.floor((slotStart - frameStart) / rowNs).toInt()
            val t1Row = Math.ceil((slotEnd - frameStart) / rowNs).toInt()
            val (a, b) = if (RS_ROWS_REVERSED)
                Pair(height - t1Row, height - t0Row) else Pair(t0Row, t1Row)
            val r0 = a.coerceIn(0, height - 1)
            val r1 = b.coerceIn(r0 + 1, height)
            var best = prof[r0]
            var warm = 0
            var r = r0
            while (r < r1) {
                if (prof[r] > best) best = prof[r]
                if (prof[r] >= warmCut) warm++
                r++
            }
            val smp = RowSample(slotStart + bp / 2L, best.toInt(), warm, r1 - r0)
            // Frame-boundary arithmetic leaves one-row slivers. They are neither ON nor OFF;
            // fold them into the adjacent real slot of the same camera frame.
            if (r1 - r0 < 12) {
                val last = frameSamples.lastOrNull()
                if (last != null) merge(last, smp) else pending = pending?.let { merge(it, smp); it } ?: smp
            } else {
                if (pending != null) { merge(smp, pending!!); pending = null }
                frameSamples.add(smp)
            }
        }
        if (pending != null) {
            val last = frameSamples.lastOrNull()
            if (last != null) merge(last, pending!!) else frameSamples.add(pending!!)
        }
        rowSamples.addAll(frameSamples)
        val added = frameSamples.size

        if (++rollingFrames % 30 == 0) {
            diagnostic("RS frame n=$rollingFrames skew=${skewNs / 1e6}ms " +
                "rowNs=${rowNs}ns slots=$added total=${rowSamples.size} " +
                "lo=${(prof.minOrNull() ?: 0f).toInt()} hi=${(prof.maxOrNull() ?: 0f).toInt()} " +
                "thr=${threshold.toInt()} swing=${swing.toInt()} " +
                "snr=${"%.1f".format(snrDbEst)}dB noise=${"%.1f".format(noiseSigma)}")
        }
    }

    /**
     * Estimate the camera luma noise from rows that are clearly dark. The ROI is normally
     * dominated by dark rows, so this measures the noise floor without being pulled up by the
     * bright LED stripe. Returns 0 when there are too few dark rows to make an estimate.
     */
    private fun estimateNoiseSigma(prof: FloatArray, lo: Double, hi: Double): Double {
        if (prof.size < 8 || hi <= lo) return 0.0
        val darkCut = lo + 0.25 * (hi - lo)
        var sum = 0.0
        var sumSq = 0.0
        var n = 0
        for (v in prof) {
            if (v <= darkCut) {
                val d = v.toDouble()
                sum += d
                sumSq += d * d
                n++
            }
        }
        if (n < 8) return 0.0
        val mean = sum / n
        val variance = max(0.0, sumSq / n - mean * mean)
        return sqrt(variance)
    }

    private fun softFromLuma(luma: Int, thr: Double, sw: Double): Int {
        if (sw <= 0.0) return 0
        val v = ((luma - thr) / (sw / 2.0) * 110.0).toInt()
        return max(-127, min(127, v))
    }

    /** One soft RS-OOK observation from a slot sample; ambiguous partial stripes become erasures. */
    private fun softOfRsSample(smp: RowSample): Int {
        if (smp.rows <= 0) return 0
        val frac = smp.warm.toDouble() / smp.rows
        if (frac > 0.10 && frac < 0.25) return 0
        return softFromLuma((255.0 * frac).toInt(), 0.12 * 255.0 + ambientOffset, 255.0)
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
        val smp = samples[lo]
        val v = if (rollingShutter) softOfRsSample(smp) else softFromLuma(smp.luma, thr, sw)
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
            // The alternating preamble alone is too short at 6 ms/slot: sparse rolling-shutter
            // samples create several equally good peaks. The following 8 HIGH START bits are
            // also known, so include them and ignore only the unknown payload.
            return when {
                k < UflashFrame.PREAMBLE_BITS -> if (k % 2 == 0) 1 else -1
                k < UflashFrame.PREAMBLE_BITS + UflashFrame.START_BITS -> 1
                else -> 0
            }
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
                val v = if (rollingShutter) softOfRsSample(samples[i]) else softFromLuma(samples[i].luma, thr, sw)
                score += expectedAt(samples[i].t - t0) * v
                i++
            }
            return score
        }

        // Lock to the real preamble once. Re-searching the tail would eventually find a
        // repeating PRBS pattern instead, because a 980-bit frame lasts much longer than
        // the preamble and the payload is pseudo-random.
        val markerPeaks = ArrayList<Pair<Int, Long>>()
        if (lockedT < 0L) {
            if (lastT - firstT < needNs + bp) return
            val coarse = maxOf(500_000L, bp / 4)
            val fine = maxOf(10_000L, bp / 512)
            var bestT = firstT
            var bestScore = Int.MIN_VALUE
            val peaks = markerPeaks
            fun offer(sc: Int, tt: Long) {
                if (sc <= bestScore) return
                bestScore = sc; bestT = tt
                peaks.add(sc to tt)
                if (peaks.size > 40) {
                    peaks.sortByDescending { it.first }
                    while (peaks.size > 8) peaks.removeAt(peaks.lastIndex)
                    bestScore = peaks[0].first; bestT = peaks[0].second
                }
            }
            var t = firstT
            while (t + needNs <= lastT) {
                offer(scoreAt(t), t)
                t += coarse
            }
            val refineStart = maxOf(firstT, bestT - coarse)
            val refineEnd = minOf(lastT - needNs, bestT + coarse)
            t = refineStart
            while (t <= refineEnd) {
                offer(scoreAt(t), t)
                t += fine
            }
            peaks.sortByDescending { it.first }
            diagnostic("preamble search best=$bestScore t=$bestT span=${(lastT - firstT) / 1_000_000}ms")
            // About needNs/33ms frames carry the preamble; require roughly half of the
            // maximum possible correlation before accepting a lock.
            if (bestScore < 600) return
            lockedT = bestT
            lockedScore = bestScore
            diagnostic("preamble lock t=$bestT score=$bestScore")
        }

        var t0 = lockedT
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
        lastSoftBits = soft.size
        lastErasures = erasures
        diagnostic("tryDecode span=${(lastT - firstT) / 1_000_000}ms " +
            "lockAt=${(t0 - firstT) / 1_000_000}ms maxBits=$maxBits erasures=$erasures")

        // Variable-length experiment: read LEN from the frame instead of assuming 980 bits.
        // START comes from the preamble lock: the first START bit is often edge-attenuated
        // below the marker threshold, so searching for an 8-high run picks bit 17 and shifts
        // the whole frame. STOP is searched normally (no erasures at 35 ms).
        val knownStop = if (rollingShutter && expectedBits > 0) {
            val convLen = ConvCodec(puncturing).encodedLength(expectedBits)
            val bodyLen = UflashFrame.LEN_BITS + convLen + UflashFrame.CRC_BITS
            UflashFrame.PREAMBLE_BITS + UflashFrame.START_BITS + ((bodyLen + 3) / 4) * 5
        } else -1
        decodeAttempts++
        var parsed = UflashLink.parseFrameSoft(
            soft, puncturing, expectedBits, UflashFrame.PREAMBLE_BITS, knownStop, rollingShutter)
        // Sparse rolling-shutter samples produce several nearly equal marker peaks. Keep the
        // top candidates and let CRC pick the real frame instead of blindly trusting the
        // highest correlation value.
        if (parsed == null && rollingShutter) {
            for ((_, cand) in markerPeaks.sortedByDescending { it.first }.take(8)) {
                if (cand == t0) continue
                if (cand < firstT || cand > lastT || lastT < cand + needNs) continue
                val n = minOf(2500, ((lastT - cand) / bp).toInt() + 1)
                if (n < 40) continue
                val candSoft = ArrayList<Int>(n)
                for (k in 0 until n) candSoft.add(slotValue(cand, k))
                val candParsed = UflashLink.parseFrameSoft(
                    candSoft, puncturing, expectedBits, UflashFrame.PREAMBLE_BITS, knownStop,
                    rollingShutter)
                if (candParsed != null) {
                    parsed = candParsed
                    t0 = cand
                    lockedT = cand
                    soft.clear(); soft.addAll(candSoft)
                    softBuf = candSoft
                    diagnostic("phase selected from marker peak rel=${(cand - firstT) / 1_000_000}ms")
                    break
                }
            }
        }
        // The LED strip is only ~1.7 ms of readout per 33 ms frame. With a 35 ms bit period the
        // strip drifts across a slot, and a sub-millisecond error in the row timestamp model can
        // push a few edge samples into the wrong slot. Refine the preamble phase against CRC.
        // Do not gate this on the old 980-bit frame length (1477 slots): a 768-bit frame is
        // much shorter, so that gate could delay refinement until after TX had finished.
        if (parsed == null && maxBits >= 100 && UflashLink.lastFailure != "truncated STOP") {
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
                        altSoft, puncturing, expectedBits, UflashFrame.PREAMBLE_BITS, knownStop,
                        rollingShutter)
                    if (altParsed != null) {
                        parsed = altParsed
                        softBuf = altSoft
                        diagnostic("phase refined by ${sign * mag * step / 1000}us")
                        done = true
                        break
                    }
                }
                if (done) break
            }
        }
        lastSoftBits = softBuf.size
        lastErasures = softBuf.count { it == 0 }
        if (parsed != null) {
            val payload = parsed.first
            recordDecoded(payload, "RS")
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
            decodeFailures++
            lastDecodeFailure = UflashLink.lastFailure
            diagnostic("parse fail: $lastDecodeFailure")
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
            diagnostic("PPM preamble lock t=$bestT score=$bestScore")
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
        softBuf = ArrayList(soft)
        lastSoftBits = soft.size
        lastErasures = erasures
        diagnostic("PPM tryDecode span=${(lastT - firstT) / 1_000_000}ms " +
            "bit=${bp / 1_000_000}ms lockAt=${(t0 - firstT) / 1_000_000}ms " +
            "symbols=${soft.size / 2} erasures=$erasures")

        val attempted = soft.size >= 40
        if (attempted) decodeAttempts++
        var parsed = if (attempted)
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
                        softBuf = ArrayList(altSoft)
                        lastSoftBits = altSoft.size
                        lastErasures = altEr
                        diagnostic("PPM phase refined by ${sign * mag * step / 1000}us erasures=$altEr")
                        done = true
                        break
                    }
                }
                if (done) break
            }
        }

        lastSoftBits = softBuf.size
        lastErasures = softBuf.count { it == 0 }
        if (parsed != null) {
            val payload = parsed.first
            recordDecoded(payload, "PPM")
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
            if (attempted) decodeFailures++
            lastDecodeFailure = UflashLink.lastFailure
            diagnostic("PPM parse fail: $lastDecodeFailure")
        }
    }

    /** Record a CRC-valid payload, its BER against the configured reference, and the counters. */
    private fun recordDecoded(payload: List<Int>, tag: String) {
        decodedCount++
        lastDecoded = payload.joinToString("")
        lastDecodeFailure = ""
        val ref = referenceBits
        if (ref.isNotEmpty() && ref.size == payload.size) {
            var errors = 0
            for (i in payload.indices) if (payload[i] != ref[i]) errors++
            lastBitErrors = errors
            lastBitsCompared = payload.size
            lastBer = errors.toDouble() / payload.size
            log(String.format(
                Locale.US,
                "RX_BER tag=%s bits=%d errors=%d ber=%.6f (%.3f%%) reference=configured",
                tag, payload.size, errors, lastBer!!, lastBer!! * 100.0))
        } else {
            lastBitErrors = -1
            lastBitsCompared = 0
            lastBer = null
            log("RX_BER tag=$tag available=false reason=" +
                if (ref.isEmpty()) "no_reference" else "size_mismatch ref=${ref.size} got=${payload.size}")
        }
        onDecoded?.invoke(payload)
    }

    /** Snapshot for the persistent session log; all fields are receiver-side measurements. */
    fun metricsSnapshot(): RxLinkMetrics {
        val attempts = decodeAttempts
        val failures = decodeFailures
        val rowNs = if (skewNs > 0L && currentHeight > 0) {
            skewNs.toDouble() / currentHeight
        } else 0.0
        return RxLinkMetrics(
            fps = fpsEst,
            threshold = threshold,
            contrastPct = contrast,
            lumaLo = lumaLo,
            lumaHi = lumaHi,
            lumaSwing = lumaSwing,
            noiseSigma = noiseSigma,
            snrDbEst = snrDbEst,
            softBits = lastSoftBits,
            erasures = lastErasures,
            erasureRate = if (lastSoftBits > 0) lastErasures.toDouble() / lastSoftBits else 0.0,
            decodeAttempts = attempts,
            decodeFailures = failures,
            decodedFrames = decodedCount.toLong(),
            perAttempt = if (attempts > 0L) failures.toDouble() / attempts else null,
            ber = lastBer,
            bitErrors = lastBitErrors,
            bitsCompared = lastBitsCompared,
            skewMs = skewNs / 1_000_000.0,
            rowNs = rowNs,
            lockScore = lockedScore,
            lastFailure = lastDecodeFailure
        )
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
