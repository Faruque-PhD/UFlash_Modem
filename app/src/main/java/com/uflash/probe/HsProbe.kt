package com.uflash.probe

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface

/**
 * Experimental constrained-high-speed capture probe.
 * Does NOT alter the existing RS-OOK/codec decode path. It only checks whether this device
 * can open a high-speed session and deliver 120/240 fps callbacks to a MediaCodec input surface.
 */
class HsProbe(private val ctx: Context, private val log: (String) -> Unit) {
    private val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    @Volatile private var camera: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var running = false
    @Volatile var frames = 0L
    @Volatile var lastFps = 0.0
    private var fpsWindowStart = 0L
    private var fpsWindowFrames = 0L

    fun start(requestedFps: Int = 120) {
        stop()
        running = true
        frames = 0; lastFps = 0.0; fpsWindowStart = System.nanoTime(); fpsWindowFrames = 0
        thread = HandlerThread("hs-probe").also { it.start() }
        handler = Handler(thread!!.looper)
        val id = cm.cameraIdList.firstOrNull { camId ->
            val c = cm.getCameraCharacteristics(camId)
            c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: run { log("HS_PROBE no back camera"); return }
        val chars = cm.getCameraCharacteristics(id)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val hsSizes = map?.highSpeedVideoSizes?.toList().orEmpty()
        val fpsRanges = map?.highSpeedVideoFpsRanges?.toList().orEmpty()
        log("HS_PROBE camera=$id hsSizes=${hsSizes.take(8)} fpsRanges=${fpsRanges.take(8)}")
        val size = hsSizes.firstOrNull { it.width == 1280 && it.height == 720 }
            ?: hsSizes.firstOrNull() ?: Size(1280, 720)
        val range = fpsRanges.firstOrNull { it.upper == requestedFps && it.lower == requestedFps }
            ?: fpsRanges.firstOrNull { it.upper == requestedFps }
            ?: fpsRanges.maxByOrNull { it.upper }
            ?: Range(requestedFps, requestedFps)
        log("HS_PROBE selected size=${size.width}x${size.height} fpsRange=$range requested=$requestedFps")

        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            format.setInteger(MediaFormat.KEY_BIT_RATE, 10_000_000)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, range.upper)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec!!.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec!!.createInputSurface()
            codec!!.start()
            log("HS_PROBE MediaCodec started")

            if (ctx.checkSelfPermission(android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                log("HS_PROBE missing CAMERA permission")
                stop(); return
            }
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    camera = cam
                    try {
                        val builder = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(surface)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                        }
                        val out = OutputConfiguration(surface)
                        val sessionConfig = SessionConfiguration(
                            SessionConfiguration.SESSION_HIGH_SPEED,
                            listOf(out),
                            { r -> handler?.post(r) ?: r.run() },
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(s: CameraCaptureSession) {
                                    session = s
                                    try {
                                        val hs = s as? android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
                                        if (hs == null) {
                                            log("HS_PROBE session not constrained-high-speed: ${s.javaClass.name}")
                                            return
                                        }
                                        val burst = hs.createHighSpeedRequestList(builder.build())
                                        hs.setRepeatingBurst(burst, object : CameraCaptureSession.CaptureCallback() {
                                            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: android.hardware.camera2.TotalCaptureResult) {
                                                val now = System.nanoTime()
                                                frames++; fpsWindowFrames++
                                                val dt = now - fpsWindowStart
                                                if (dt >= 1_000_000_000L) {
                                                    lastFps = fpsWindowFrames * 1_000_000_000.0 / dt
                                                    log("HS_PROBE fps=${"%.1f".format(lastFps)} totalFrames=$frames range=$range size=${size.width}x${size.height}")
                                                    fpsWindowStart = now; fpsWindowFrames = 0
                                                }
                                                drainCodec()
                                            }
                                        }, handler)
                                        log("HS_PROBE repeating burst started")
                                    } catch (e: Exception) {
                                        log("HS_PROBE burst failed: ${e.javaClass.simpleName}: ${e.message}")
                                    }
                                }
                                override fun onConfigureFailed(s: CameraCaptureSession) {
                                    log("HS_PROBE configure failed")
                                }
                            }
                        )
                        cam.createCaptureSession(sessionConfig)
                    } catch (e: Exception) {
                        log("HS_PROBE session setup failed: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
                override fun onDisconnected(cam: CameraDevice) { log("HS_PROBE camera disconnected"); cam.close() }
                override fun onError(cam: CameraDevice, error: Int) { log("HS_PROBE camera error=$error"); cam.close() }
            }, handler)
        } catch (e: Exception) {
            log("HS_PROBE start failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun drainCodec() {
        val c = codec ?: return
        try {
            val info = MediaCodec.BufferInfo()
            while (true) {
                val idx = c.dequeueOutputBuffer(info, 0)
                if (idx < 0) break
                c.releaseOutputBuffer(idx, false)
            }
        } catch (_: Exception) {}
    }

    fun stop() {
        running = false
        try { session?.close() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        session = null; camera = null; codec = null
        thread?.quitSafely(); thread = null; handler = null
        log("HS_PROBE stopped totalFrames=$frames")
    }
}
