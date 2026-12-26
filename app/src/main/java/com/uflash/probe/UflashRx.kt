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
        /**
         * Experimental gap-aware variant: 2 data slots per 33.33ms camera-frame cycle, then an
         * idle gap (no data). Logical slot k maps to cycle=floor(k/2), pos=k%2:
         *   t = cycle * framePeriodNs + pos * bitPeriodNs
         * This keeps data inside the 20.57ms readout window when TX/RX frame phase aligns.
         */
        const val MOD_ROLLING_GAP2 = "RS-GAP2"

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
    @Volatile private var rsWarmLo = 0.0   // calibrated OFF warm-fraction (paper OOK low level)
    @Volatile private var rsWarmHi = 0.0   // calibrated ON warm-fraction (paper OOK high level)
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
        val t: Long, var luma: Int, var warm: Int = 0, var rows: Int = 1,
        var r: Int = -1, var g: Int = -1, var b: Int = -1
    )
    private val rowSamples = ArrayList<RowSample>()
    @Volatile private var lockedT = -1L
    @Volatile private var lockedScore = 0
    private var prevSoft: IntArray? = null
    private var prevSoftT0: Long = -1L
    private var stripRow = -1.0
    @Volatile private var decodeBusy = false
    private val lumaWindow = ArrayDeque<Int>()
    private var ambientOffset = 0.0
    @Volatile var lastAmbientLux: Double = 0.0
    private var motionReject = 0

    @Volatile private var highSpeedActive = false
    private var hsFrames = 0
    private var rollingFrames = 0
    private var previewW = 0
    private var previewH = 0
    private val hsTimestamps = ArrayDeque<Long>()
    @Volatile private var rllCodec: RllCodec = Rll4b5bCodec

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            when (e.sensor.type) {
                Sensor.TYPE_GYROSCOPE -> {
                    val w = abs(e.values[0].toDouble()) + abs(e.values[1].toDouble()) + abs(e.values[2].toDouble())
                    if (w > 2.5) motionReject++ // rad/s: drop the next frame via flag
                }
                Sensor.TYPE_LIGHT -> {
                    val lux = e.values[0].toDouble()
                    lastAmbientLux = lux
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
        targetSize: Size? = null,
        rll: RllCodec = Rll4b5bCodec,
        onDecodedFn: (List<Int>) -> Unit
    ) {
        stop()
        active = true
        puncturing = punct
        modulation = modulationArg
        rllCodec = rll
        rollingShutter = modulationArg == MOD_ROLLING || modulationArg == MOD_ROLLING_GAP2
        referenceBits = referencePayload.toList()
        expectedBits = if (rollingShutter) {
            if (referenceBits.isNotEmpty()) referenceBits.size else expectedPayloadBits
        } else -1
        onDecoded = onDecodedFn
        bitPeriodNs = bitPeriodMs * 1_000_000L
        // Stable RS-OOK path: align 1-symbol-per-frame to actual camera frame period to avoid drift.
        if (modulation == MOD_ROLLING && bitPeriodMs in 30L..34L && fps > 0) {
            bitPeriodNs = 1_000_000_000L / fps.toLong()
            log("RS-OOK frame-aligned slot: ${bitPeriodNs / 1_000_000.0}ms (from ${fps}fps)")
        }
        subPeriodNs = maxOf(1L, bitPeriodMs) * 1_000_000L
        epochNs = -1L
        softBuf.clear(); rowSamples.clear(); lumaWindow.clear()
        prevSoft = null; prevSoftT0 = -1L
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
            size = if (targetSize != null && all.any { it.width == targetSize.width && it.height == targetSize.height }) {
                targetSize
            } else {
                // 4K YUV reports a 20.6 ms skew too but only streams at ~15 fps on this HAL, so it
                // worsens the duty cycle. 1280x720 is the largest size that actually runs at 30 fps.
                pool.minByOrNull { abs(it.width * it.height - 1280 * 720).toDouble() }!!
            }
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
            "exp=${expNs / 1000}us ISO=$isoV bit=${bitPeriodMs}ms mod=$modulation " +
            "rll=${rllCodec.params.name} ambientLux=${"%.1f".format(lastAmbientLux)} focus=${focusV}d " +
            "omega=$omega burst(alpha=${burstCfg.alpha},beta=${burstCfg.beta},win=${burstCfg.window},unrel=${burstCfg.unreliableAbs},en=${burstCfg.enabled}) ppmDispNs=${ppmDispersionNs.joinToString(",")}")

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
        val y = rowProfile(java.nio.ByteBuffer.wrap(data), w, 1, w, h)
        analyzeProfile(RgbProfile(y, y, y, y), ts, h, handler)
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

    private data class RgbProfile(val y: FloatArray, val r: FloatArray, val g: FloatArray, val b: FloatArray)

    private fun analyze(img: Image, h: Handler) {
        val prof = rgbRowProfile(img)
        analyzeProfile(prof, img.timestamp, img.height, h)
    }

    /** Shared rolling-shutter analyser for YUV frames and GL/RGBA high-speed frames. */
    private fun analyzeProfile(rgb: RgbProfile, ts: Long, height: Int, h: Handler) {
        val prof = rgb.y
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
        if (hi >= 35.0 && frameSwing >= 20.0) {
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
            addRollingSamples(rgb, ts, height)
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
     * GAP2 mode: store fine-grained row-chunk samples (not uniform slot bins) so logical GAP2
     * slot windows can be queried at arbitrary phases. Each chunk is ~2ms worth of rows.
     */
    private fun addRollingSamplesGap2(rgb: RgbProfile, height: Int, rowNs: Double, frameStart: Long) {
        val prof = rgb.y
        val floor = prof.minOrNull() ?: 0f
        val peak = prof.maxOrNull() ?: 0f
        val span = peak - floor
        val warmCut = floor + 0.15 * span
        val chunkMs = 2.0
        val rowsPerChunk = maxOf(4, (chunkMs * 1_000_000.0 / rowNs).toInt())
        var r0 = 0
        var added = 0
        val frameFracs = ArrayList<Double>()
        while (r0 < height) {
            val r1 = minOf(height, r0 + rowsPerChunk)
            var best = prof[r0]
            var warm = 0
            var rSum = 0L; var gSum = 0L; var bSum = 0L
            var r = r0
            while (r < r1) {
                if (prof[r] > best) best = prof[r]
                if (prof[r] >= warmCut) warm++
                rSum += rgb.r[r].toInt(); gSum += rgb.g[r].toInt(); bSum += rgb.b[r].toInt()
                r++
            }
            val centerRow = (r0 + r1) / 2.0
            val t = frameStart + (centerRow * rowNs).toLong()
            val nRows = (r1 - r0).coerceAtLeast(1)
            frameFracs.add(warm.toDouble() / nRows)
            rowSamples.add(RowSample(t, best.toInt(), warm, nRows,
                (rSum / nRows).toInt(), (gSum / nRows).toInt(), (bSum / nRows).toInt()))
            added++
            r0 = r1
        }
        updateRsWarmCalib(frameFracs, peak, span)
        if (++rollingFrames % 30 == 0) {
            diagnostic("RS frame n=$rollingFrames skew=${skewNs / 1e6}ms " +
                "rowNs=${rowNs}ns chunks=$added total=${rowSamples.size} " +
                "lo=${floor.toInt()} hi=${peak.toInt()} " +
                "thr=${threshold.toInt()} swing=${swing.toInt()} " +
                "snr=${"%.1f".format(snrDbEst)}dB noise=${"%.1f".format(noiseSigma)}")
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
    private fun addRollingSamples(rgb: RgbProfile, ts: Long, height: Int) {
        val prof = rgb.y
        val rowNs = if (skewNs > 0) skewNs.toDouble() / height else fpsNs.toDouble() / height
        if (rowNs <= 0.0 || bitPeriodNs <= 0L || height <= 0) return
        if (epochNs < 0) epochNs = ts
        val frameStart = ts - epochNs
        if (isGap2()) {
            addRollingSamplesGap2(rgb, height, rowNs, frameStart)
            return
        }
        val frameEnd = frameStart + (height * rowNs).toLong()
        val bp = bitPeriodNs

        val firstSlot = Math.floorDiv(frameStart, bp)
        val lastSlot = Math.floorDiv(frameEnd + bp - 1L, bp)
        val floor = prof.minOrNull() ?: 0f
        val peak = prof.maxOrNull() ?: 0f
        val span = peak - floor
        val warmCut = floor + 0.15 * span
        fun merge(dst: RowSample, src: RowSample) {
            val totalRows = (dst.rows + src.rows).coerceAtLeast(1)
            if (dst.r >= 0 && src.r >= 0) {
                dst.r = ((dst.r * dst.rows + src.r * src.rows) / totalRows)
                dst.g = ((dst.g * dst.rows + src.g * src.rows) / totalRows)
                dst.b = ((dst.b * dst.rows + src.b * src.rows) / totalRows)
            } else if (src.r >= 0) { dst.r = src.r; dst.g = src.g; dst.b = src.b }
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
            var rSum = 0L; var gSum = 0L; var bSum = 0L
            var r = r0
            while (r < r1) {
                if (prof[r] > best) best = prof[r]
                if (prof[r] >= warmCut) warm++
                rSum += rgb.r[r].toInt(); gSum += rgb.g[r].toInt(); bSum += rgb.b[r].toInt()
                r++
            }
            val nRows = (r1 - r0).coerceAtLeast(1)
            val smp = RowSample(slotStart + bp / 2L, best.toInt(), warm, nRows,
                (rSum / nRows).toInt(), (gSum / nRows).toInt(), (bSum / nRows).toInt())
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
        updateRsWarmCalib(frameSamples.map { it.warm.toDouble() / it.rows.coerceAtLeast(1) }, peak, span)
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

    // Paper Eq.18-21: sliding-window adaptive threshold tau = mu + omega*sigma.
    // omega is configurable (paper picks optimal omega from Gaussian model; not published).
    @Volatile var omega: Double = 0.5
    // Dispersion-aware PPM inferred/calibrated per-slot timing offsets (ns). Paper gives method, not values.
    @Volatile var ppmDispersionNs: LongArray = longArrayOf(0L, 0L, 0L, 0L)
    @Volatile var channelWeights: DoubleArray = doubleArrayOf(0.299, 0.587, 0.114) // R,G,B
    // Burst-aware Viterbi (published weight form w1=1+alpha*p_b, w2=1+beta*L_b; application inferred).
    @Volatile var burstCfg: BurstMetricConfig = BurstMetricConfig()

    data class SlidingThreshold(val mu: Double, val sigma: Double, val tau: Double)

    fun slidingThreshold(values: DoubleArray, window: Int = 15, omegaLocal: Double = omega): DoubleArray {
        val n = values.size
        val out = DoubleArray(n)
        val w = window.coerceAtLeast(3).let { if (it % 2 == 0) it + 1 else it }
        val half = w / 2
        for (i in 0 until n) {
            var sum = 0.0; var sumSq = 0.0; var count = 0
            val lo = maxOf(0, i - half); val hi = minOf(n - 1, i + half)
            for (j in lo..hi) { sum += values[j]; sumSq += values[j] * values[j]; count++ }
            val mu = sum / maxOf(1, count)
            val sigma = kotlin.math.sqrt(maxOf(0.0, sumSq / maxOf(1, count) - mu * mu))
            out[i] = mu + omegaLocal * sigma
        }
        return out
    }

    fun softFromChannels(r: Int, g: Int, b: Int, thr: Double, sw: Double): Int {
        val y = channelWeights[0] * r + channelWeights[1] * g + channelWeights[2] * b
        return softFromLuma(y.toInt(), thr, sw)
    }

    /** Paper-style local adaptive threshold for OOK sample stream: tau = mu + omega*sigma. */
    private fun localThr(samples: List<RowSample>, idx: Int, fallbackThr: Double): Double {
        val w = 15
        val half = w / 2
        val from = maxOf(0, idx - half)
        val to = minOf(samples.size - 1, idx + half)
        if (to - from < 4) return fallbackThr
        var sum = 0.0
        var n = 0
        for (i in from..to) { sum += samples[i].luma.toDouble(); n++ }
        val mu = sum / n
        var variance = 0.0
        for (i in from..to) { val d = samples[i].luma.toDouble() - mu; variance += d * d }
        val sigma = kotlin.math.sqrt(variance / n)
        val tau = mu + omega * sigma
        return when {
            swing <= 0.0 -> fallbackThr
            tau < lumaLo - swing -> fallbackThr
            tau > lumaHi + swing -> fallbackThr
            else -> tau
        }
    }

    private fun softFromLuma(luma: Int, thr: Double, sw: Double): Int {
        if (sw <= 0.0) return 0
        val v = ((luma - thr) / (sw / 2.0) * 110.0).toInt()
        return max(-127, min(127, v))
    }

    private fun isGap2() = modulation == MOD_ROLLING_GAP2
    private fun framePeriodNs(): Long = if (fpsNs > 0L) fpsNs else 33_333_333L
    /** Logical slot -> physical start time. GAP2 packs 2 data slots per camera frame period. */
    private fun slotStartNs(t0: Long, k: Int, bp: Long): Long {
        if (!isGap2()) return t0 + k.toLong() * bp
        val cycle = k / 2
        val pos = k % 2
        return t0 + cycle.toLong() * framePeriodNs() + pos.toLong() * bp
    }
    private fun slotEndNs(t0: Long, k: Int, bp: Long): Long = slotStartNs(t0, k, bp) + bp
    /** Physical span covering `count` logical slots. */
    private fun logicalSpanNs(count: Int, bp: Long): Long {
        if (count <= 0) return 0L
        if (!isGap2()) return count.toLong() * bp
        val last = count - 1
        return (last / 2).toLong() * framePeriodNs() + (last % 2).toLong() * bp + bp
    }
    private fun maxLogicalBits(t0: Long, lastT: Long, bp: Long): Int {
        if (lastT <= t0) return 0
        if (!isGap2()) return ((lastT - t0) / bp).toInt() + 1
        val span = lastT - t0
        val cycles = (span / framePeriodNs()).toInt()
        return ((cycles + 2) * 2).coerceAtLeast(0)
    }

    /**
     * Paper Eq.18-21 style balanced OOK soft decision: tau is the midpoint of the calibrated
     * ON/OFF warm-fraction levels and swing is their separation, so HIGH/LOW are symmetric
     * (+/-110) and a constant-ON false lock cannot outscore a true alternating preamble.
     * Levels are estimated from LED-present rolling-shutter frames (inferred calibration).
     */
    private fun updateRsWarmCalib(fracs: List<Double>, peak: Float, frameSwing: Float) {
        if (peak < 35.0f || frameSwing < 20.0f || fracs.size < 8) return
        val sorted = fracs.sorted()
        val lo = sorted[(sorted.size * 0.10).toInt()].coerceIn(0.0, 1.0)
        val hi = sorted[(sorted.size * 0.90).toInt()].coerceIn(0.0, 1.0)
        if (hi - lo < 0.12) return
        rsWarmLo = 0.9 * rsWarmLo + 0.1 * lo
        rsWarmHi = 0.9 * rsWarmHi + 0.1 * hi
    }

    private fun softOfRsSample(smp: RowSample, localTau255: Double? = null): Int {
        if (smp.rows <= 0) return 0
        val frac = smp.warm.toDouble() / smp.rows
        if (frac > 0.10 && frac < 0.25) return 0
        if (localTau255 != null) return softFromLuma((255.0 * frac).toInt(), localTau255, 255.0)
        val tau: Double
        val sw: Double
        if (rsWarmHi - rsWarmLo >= 0.12) {
            tau = 0.5 * (rsWarmLo + rsWarmHi) * 255.0 + ambientOffset
            sw = (rsWarmHi - rsWarmLo) * 255.0
        } else {
            tau = 0.12 * 255.0 + ambientOffset
            sw = 255.0
        }
        return softFromLuma((255.0 * frac).toInt(), tau, sw)
    }

    private fun localRsTau255(samples: List<RowSample>, idx: Int): Double {
        val w = 15
        val half = w / 2
        val from = maxOf(0, idx - half)
        val to = minOf(samples.size - 1, idx + half)
        if (to - from < 4) return 0.12 * 255.0 + ambientOffset
        var sum = 0.0
        var n = 0
        for (i in from..to) {
            val s = samples[i]
            if (s.rows <= 0) continue
            sum += (s.warm.toDouble() / s.rows) * 255.0
            n++
        }
        if (n < 4) return 0.12 * 255.0 + ambientOffset
        val mu = sum / n
        var v = 0.0
        for (i in from..to) {
            val s = samples[i]
            if (s.rows <= 0) continue
            val x = (s.warm.toDouble() / s.rows) * 255.0
            val d = x - mu
            v += d * d
        }
        val sigma = kotlin.math.sqrt(v / n)
        // Inferred application of paper tau=mu+omega*sigma to RS warm-fraction signal.
        return (mu + omega * sigma).coerceIn(5.0, 200.0)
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
        // Aggregate all samples that fall within the slot window (GAP2 uses fine row chunks).
        var sum = 0.0
        var weight = 0.0
        var i = lo
        val edge = minOf(periodNs / 10, 3_000_000L)
        while (i < samples.size && samples[i].t < end) {
            val smp = samples[i]
            val v = if (rollingShutter) {
                // Adaptive threshold (paper tau=mu+omega*sigma) applied to RS warm-fraction signal.
                // RS uses warm-fraction/luma stripe count; RGB weighting is applied in non-RS and PPM paths.
                softOfRsSample(smp, localRsTau255(samples, i))
            } else {
                val localTau = localThr(samples, i, thr)
                if (smp.r >= 0) softFromChannels(smp.r, smp.g, smp.b, localTau, sw)
                else softFromLuma(smp.luma, localTau, sw)
            }
            val dist = minOf(smp.t - start, end - smp.t)
            val w = if (dist < edge) dist.toDouble() / edge else 1.0
            sum += v * w
            weight += w
            i++
        }
        if (weight <= 0.0) return 0
        return max(-127, min(127, (sum / weight).toInt()))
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
        val needNs = if (!isGap2()) markerBits.toLong() * bp
            else logicalSpanNs(markerBits, bp)
        val lastT = samples.last().t
        val firstT = samples.first().t

        fun logicalIndex(dt: Long): Int {
            if (dt < 0) return -1
            if (!isGap2()) return (dt / bp).toInt()
            val fp = framePeriodNs()
            val cycle = (dt / fp).toInt()
            val pos = dt % fp
            return when {
                pos < bp -> cycle * 2
                pos < 2 * bp -> cycle * 2 + 1
                else -> -1 // idle gap
            }
        }

        fun expectedAt(t: Long): Int {
            if (t < 0) return 0
            val k = logicalIndex(t)
            if (k < 0) return 0
            // The alternating preamble alone is too short at 6 ms/slot: sparse rolling-shutter
            // samples create several equally good peaks. The following 8 HIGH START bits are
            // also known, so include them and ignore only the unknown payload.
            return when {
                k < UflashFrame.PREAMBLE_BITS -> {
                    if (isGap2()) (if (UflashFrame.PREAMBLE_GAP2[k] == 1) 1 else -1)
                    else (if (k % 2 == 0) 1 else -1)
                }
                k < UflashFrame.PREAMBLE_BITS + UflashFrame.START_BITS -> 1
                else -> 0
            }
        }

        fun slotValue(t0: Long, k: Int): Int =
            softForSlot(samples, slotStartNs(t0, k, bp), slotEndNs(t0, k, bp), thr, sw)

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
            // Zero-mean the known marker template: PREAMBLE_GAP2 has 20 ones / 4 zeros and the
            // OOK preamble+START has 16 ones / 8 zeros, so a raw +1/-1 correlation rewards a
            // constant-ON false lock. Subtracting the template mean removes that DC bias.
            val ones = (0 until markerBits).count { k ->
                k >= UflashFrame.PREAMBLE_BITS ||
                    (if (isGap2()) UflashFrame.PREAMBLE_GAP2[k] == 1 else k % 2 == 0)
            }
            val meanWant = (2.0 * ones - markerBits) / markerBits
            var score = 0.0
            while (i < samples.size && samples[i].t < stop) {
                val smp = samples[i]
                val v = if (rollingShutter) {
                    softOfRsSample(smp, localRsTau255(samples, i))
                } else {
                    val localTau = localThr(samples, i, thr)
                    if (smp.r >= 0) softFromChannels(smp.r, smp.g, smp.b, localTau, sw)
                    else softFromLuma(smp.luma, localTau, sw)
                }
                score += (expectedAt(smp.t - t0) - meanWant) * v
                i++
            }
            return score.toInt()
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
            // Keep old GAP2 threshold to preserve known-good behavior; RS-OOK may score lower.
            val minScore = when {
                isGap2() -> 600
                rollingShutter -> 250
                else -> 600
            }
            if (bestScore < minScore) return
            var chosenT = bestT
            var chosenScore = bestScore
            if (isGap2()) {
                // No-sync phase selection: TX rotates phase across repeats. Accept only a phase
                // where BOTH slots match the known GAP2 preamble and START is visible.
                fun phaseQuality(t0: Long): Int {
                    var q = 0
                    for (k in 0 until UflashFrame.PREAMBLE_BITS) {
                        val want = if (UflashFrame.PREAMBLE_GAP2[k] == 1) 1 else -1
                        q += if (want > 0) slotValue(t0, k) else -slotValue(t0, k)
                    }
                    for (k in UflashFrame.PREAMBLE_BITS until UflashFrame.PREAMBLE_BITS + UflashFrame.START_BITS) q += slotValue(t0, k)
                    return q
                }
                fun pos1Alive(t0: Long): Int {
                    var on = 0
                    for (k in listOf(3, 7, 11, 15, 17, 19, 21, 23)) if (slotValue(t0, k) > 20) on++
                    return on
                }
                val bestQ = phaseQuality(bestT); val bestP1 = pos1Alive(bestT)
                diagnostic("GAP2 phase bestQ=$bestQ pos1Alive=$bestP1/8 at bestT")
                var altT = bestT; var altScore = bestScore; var altQ = bestQ; var altP1 = bestP1
                fun consider(t0: Long, sc: Int) {
                    val p1 = pos1Alive(t0); val q = phaseQuality(t0)
                    val better = (p1 > altP1 + 1) || (p1 == altP1 && q > altQ + 40) ||
                        (kotlin.math.abs(p1 - altP1) <= 1 && kotlin.math.abs(q - altQ) <= 40 && sc > altScore)
                    if (better) { altT = t0; altScore = sc; altQ = q; altP1 = p1 }
                }
                for (cand in peaks.take(20)) consider(cand.second, cand.first)
                var tt = maxOf(firstT, bestT - 3 * bp)
                val endScan = minOf(lastT - needNs, bestT + 3 * bp)
                while (tt <= endScan) { consider(tt, scoreAt(tt)); tt += 250_000L }
                diagnostic("GAP2 phase chosen t=$altT score=$altScore q=$altQ pos1Alive=$altP1/8")
                if (altP1 < 4) { diagnostic("GAP2 phase rejected: pos1 not visible (wrong frame phase)"); return }
                chosenT = altT; chosenScore = altScore
            }
            lockedT = chosenT
            lockedScore = chosenScore
            diagnostic("preamble lock t=$chosenT score=$chosenScore")
        }

        var t0 = lockedT
        if (t0 < firstT || t0 > lastT) {
            lockedT = -1L
            lockedScore = 0
            return
        }
        if (lastT < t0 + needNs) return

        val maxBits = minOf(2500, maxLogicalBits(t0, lastT, bp))
        if (maxBits < 40) return
        val soft = ArrayList<Int>(maxBits)
        for (k in 0 until maxBits) soft.add(slotValue(t0, k))
        // Repeat-combine (white-paper path): average soft observations from consecutive failed
        // attempts at the same lock phase to improve SNR/erasure recovery for repeated frames.
        val prev = prevSoft
        if (prev != null && prev.size == soft.size && kotlin.math.abs(t0 - prevSoftT0) <= bp / 2) {
            for (i in soft.indices) {
                val a = prev[i]
                val b = soft[i]
                soft[i] = when {
                    a == 0 -> b
                    b == 0 -> a
                    else -> ((a + b) / 2).coerceIn(-127, 127)
                }
            }
            diagnostic("soft-combined with previous attempt (same phase)")
        }
        softBuf = soft
        val erasures = soft.count { it == 0 }
        lastSoftBits = soft.size
        lastErasures = erasures
        diagnostic("tryDecode span=${(lastT - firstT) / 1_000_000}ms " +
            "lockAt=${(t0 - firstT) / 1_000_000}ms maxBits=$maxBits erasures=$erasures")
        if (decodeAttempts < 2) {
            val preview = soft.take(48).joinToString(",")
            diagnostic("soft preview[0..47]=[$preview]")
        }

        // Variable-length experiment: read LEN from the frame instead of assuming 980 bits.
        // START comes from the preamble lock: the first START bit is often edge-attenuated
        // below the marker threshold, so searching for an 8-high run picks bit 17 and shifts
        // the whole frame. STOP is searched normally (no erasures at 35 ms).
        val knownStop = if (rollingShutter && expectedBits > 0 && rllCodec.fixedLength) {
            val convLen = ConvCodec(puncturing).encodedLength(expectedBits)
            val bodyLen = UflashFrame.LEN_BITS + convLen + UflashFrame.CRC_BITS
            val paddedBodyLen = ((bodyLen + 3) / 4) * 4
            UflashFrame.PREAMBLE_BITS + UflashFrame.START_BITS + rllCodec.encodedLen(paddedBodyLen)
        } else -1
        decodeAttempts++
        var parsed = UflashLink.parseFrameSoft(
            soft, puncturing, expectedBits, UflashFrame.PREAMBLE_BITS, knownStop, rollingShutter, rllCodec, burstCfg)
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
                    rollingShutter, rllCodec, burstCfg)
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
                        rollingShutter, rllCodec, burstCfg)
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
                prevSoft = null
                prevSoftT0 = -1L
                epochNs = frameTs
                lockedT = -1L
                lockedScore = 0
            }
            log("RX decoded frame #$decodedCount (${payload.size} bits, lock=$score)")
        } else {
            decodeFailures++
            lastDecodeFailure = UflashLink.lastFailure
            diagnostic("parse fail: $lastDecodeFailure")
            // Repeated-packet mode: if we are stuck on one bad lock or buffer is saturated,
            // reset so the next repeated frame can be acquired independently.
            val erasureRate = if (softBuf.isNotEmpty()) lastErasures.toDouble() / softBuf.size else 1.0
            val shouldReset = softBuf.size >= 2500 ||
                (decodeAttempts >= 2 && erasureRate > 0.40) ||
                (decodeAttempts >= 3 && erasureRate > 0.15) ||
                (decodeAttempts >= 8) // wrong phase / bad lock: let next repeated TX phase try
            if (!shouldReset) {
                // Keep soft evidence for repeat-combining on next attempt.
                prevSoft = softBuf.toIntArray()
                prevSoftT0 = t0
            }
            if (shouldReset) {
                diagnostic("RX reset after failed decode (attempts=$decodeAttempts erasureRate=${"%.3f".format(erasureRate)} softBits=${softBuf.size})")
                decodeAttempts = 0L
                cameraHandler.post {
                    rowSamples.clear()
                    softBuf.clear()
                    prevSoft = null
                    prevSoftT0 = -1L
                    epochNs = frameTs
                    lockedT = -1L
                    lockedScore = 0
                }
            }
        }
    }

    /**
     * 4-PPM receiver. TX groups two frame bits into one of four sub-slots, so frame bits are
     * recovered by soft-comparing the four sub-slot observations of each symbol. In this
     * experiment each sub-slot is one full bit period so a 30 fps camera observes every slot.
     * The OOK path above is untouched.
     */
    /**
     * Inferred dispersion estimator (paper Sec 4.5/4.6 concept; numeric estimator not published).
     * Compares per-channel bright-sample timing centroids over preamble window to estimate
     * relative arrival delay (R,G,B) in ns. Green is reference (0). Falls back to zeros.
     */
    private fun estimatePpmDispersion(samples: List<RowSample>, t0: Long, endT: Long) {
        val rs = ArrayList<Long>(); val gs = ArrayList<Long>(); val bs = ArrayList<Long>()
        for (s in samples) {
            if (s.t < t0 || s.t > endT || s.r < 0) continue
            val m = (s.r + s.g + s.b) / 3.0
            if (s.r > m + 2.0) rs.add(s.t)
            if (s.g > m + 2.0) gs.add(s.t)
            if (s.b > m + 2.0) bs.add(s.t)
        }
        if (rs.size < 10 || gs.size < 10 || bs.size < 10) {
            diagnostic("PPM dispersion estimate skipped (insufficient RGB samples r=${rs.size} g=${gs.size} b=${bs.size}); keeping ${ppmDispersionNs.joinToString(",")}")
            return
        }
        fun med(v: List<Long>): Long { val a = v.sorted(); return a[a.size / 2] }
        val mg = med(gs)
        val maxOff = maxOf(1L, subPeriodNs)
        val dr = (med(rs) - mg).coerceIn(-maxOff, maxOff)
        val db = (med(bs) - mg).coerceIn(-maxOff, maxOff)
        ppmDispersionNs = longArrayOf(dr, 0L, db)
        diagnostic("PPM dispersion estimated (inferred): R=${dr}ns G=0ns B=${db}ns from preamble")
    }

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
                val smp = samples[i]
                val rel = smp.t - t0
                val k = (rel / symNs).toInt()
                val s = ((rel % symNs) / subNs).toInt()
                val v = if (smp.r >= 0) softFromChannels(smp.r, smp.g, smp.b, thr, sw) else softFromLuma(smp.luma, thr, sw)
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
            estimatePpmDispersion(samples, bestT, bestT + needNs)
            diagnostic("PPM preamble lock t=$bestT score=$bestScore dispNs=${ppmDispersionNs.joinToString(",")} (inferred)")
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
                // Dispersion-aware boundary adjustment (paper Eq.17): boundaries can be shifted by
                // estimated per-channel arrival delays. Inferred/default zero for air/white LED.
                val adjusted = Ppm4.adjustScoresByDispersion(score, ppmDispersionNs, subNs)
                // Soft demap (paper 4-PPM): 2 bits/symbol.
                val bits2 = Ppm4.softDemap(adjusted)
                for (v in bits2) { if (v == 0) erasures++; out.add(v) }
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
            UflashLink.parseFrameSoft(soft, puncturing, -1, UflashFrame.PREAMBLE_BITS, -1, rll = rllCodec, burstCfg = burstCfg)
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
                        altSoft, puncturing, -1, UflashFrame.PREAMBLE_BITS, -1, rll = rllCodec, burstCfg = burstCfg)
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
     * Per-row Y/R/G/B profile from YUV_420_888 over the brightest column ROI.
     * RGB is used for dispersion-aware soft combining (paper Sec 4.5/4.6). If UV planes are
     * unavailable, R/G/B fall back to Y (luma-only path).
     */
    private fun rgbRowProfile(img: Image): RgbProfile {
        val yPlane = img.planes[0]
        val w = img.width
        val h = img.height
        val yBuf = yPlane.buffer
        val yRs = yPlane.rowStride
        val yPs = yPlane.pixelStride

        // ROI selection from Y (same as rowProfile).
        val colSum = LongArray(w)
        var r = 0
        while (r < h) {
            val base = r * yRs
            for (x in 0 until w) colSum[x] += (yBuf.get(base + x * yPs).toInt() and 0xFF).toLong()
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

        val outY = FloatArray(h)
        val outR = FloatArray(h)
        val outG = FloatArray(h)
        val outB = FloatArray(h)

        val hasUv = img.planes.size >= 3
        val uPlane = if (hasUv) img.planes[1] else null
        val vPlane = if (hasUv) img.planes[2] else null
        val uBuf = uPlane?.buffer; val vBuf = vPlane?.buffer
        val uRs = uPlane?.rowStride ?: 0; val vRs = vPlane?.rowStride ?: 0
        val uPs = uPlane?.pixelStride ?: 1; val vPs = vPlane?.pixelStride ?: 1
        // Chroma subsampling assumption for YUV420: 2x2. Clamp to bounds.
        val chromaH = if (hasUv) (h + 1) / 2 else 0
        val chromaW = if (hasUv) (w + 1) / 2 else 0

        for (yRow in 0 until h) {
            val yBase = yRow * yRs + bestX * yPs
            var sy = 0; var sr = 0; var sg = 0; var sb = 0
            val cRow = minOf(chromaH - 1, yRow / 2).coerceAtLeast(0)
            val uvBaseRowU = cRow * uRs
            val uvBaseRowV = cRow * vRs
            for (x in 0 until win) {
                val yy = yBuf.get(yBase + x * yPs).toInt() and 0xFF
                sy += yy
                if (hasUv && uBuf != null && vBuf != null && chromaW > 0) {
                    val cCol = minOf(chromaW - 1, (bestX + x) / 2).coerceAtLeast(0)
                    val uu = (uBuf.get(uvBaseRowU + cCol * uPs).toInt() and 0xFF) - 128
                    val vv = (vBuf.get(uvBaseRowV + cCol * vPs).toInt() and 0xFF) - 128
                    // Integer BT.601 YUV->RGB approximation.
                    var rr = yy + ((1436 * vv) shr 10)
                    var gg = yy - ((352 * uu + 731 * vv) shr 10)
                    var bb = yy + ((1815 * uu) shr 10)
                    if (rr < 0) rr = 0 else if (rr > 255) rr = 255
                    if (gg < 0) gg = 0 else if (gg > 255) gg = 255
                    if (bb < 0) bb = 0 else if (bb > 255) bb = 255
                    sr += rr; sg += gg; sb += bb
                } else {
                    sr += yy; sg += yy; sb += yy
                }
            }
            val inv = 1f / win
            outY[yRow] = sy * inv
            outR[yRow] = sr * inv
            outG[yRow] = sg * inv
            outB[yRow] = sb * inv
        }
        return RgbProfile(outY, outR, outG, outB)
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
