package com.uflash.probe

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface

/**
 * Normal (non-constrained-high-speed) Camera2 session probe for 60fps recording path.
 * Uses a MediaCodec input surface + TEMPLATE_RECORD + requested FPS range.
 * Does NOT alter existing RS decode path.
 */
class Normal60Probe(private val ctx: Context, private val log: (String) -> Unit) {
    private val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    @Volatile private var camera: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    @Volatile private var codec: MediaCodec? = null
    @Volatile var frames = 0L
    @Volatile var lastFps = 0.0
    private var fpsWindowStart = 0L
    private var fpsWindowFrames = 0L

    fun start(requestedFps: Int = 60, width: Int = 1920, height: Int = 1080) {
        stop()
        frames = 0; lastFps = 0.0; fpsWindowStart = System.nanoTime(); fpsWindowFrames = 0
        thread = HandlerThread("n60-probe").also { it.start() }
        handler = Handler(thread!!.looper)
        val id = cm.cameraIdList.firstOrNull { camId ->
            val c = cm.getCameraCharacteristics(camId)
            c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: run { log("N60_PROBE no back camera"); return }
        val chars = cm.getCameraCharacteristics(id)
        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        val hasRequested = fpsRanges.any { it.lower == requestedFps && it.upper == requestedFps }
        log("N60_PROBE camera=$id requested=${requestedFps}fps ${width}x${height} hasExactRange=$hasRequested")
        log("N60_PROBE aeRanges=${fpsRanges.filter { it.upper >= 60 || (it.lower == requestedFps && it.upper == requestedFps) }.take(12)}")
        val range = Range(requestedFps, requestedFps)
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            format.setInteger(MediaFormat.KEY_BIT_RATE, 10_000_000)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, requestedFps)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec!!.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec!!.createInputSurface()
            codec!!.start()
            log("N60_PROBE MediaCodec started")

            if (ctx.checkSelfPermission(android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                log("N60_PROBE missing CAMERA permission"); stop(); return
            }
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    camera = cam
                    try {
                        val builder = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(surface)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                        }
                        val cb = object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                session = s
                                try {
                                    s.setRepeatingRequest(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                                        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                                            val now = System.nanoTime()
                                            frames++; fpsWindowFrames++
                                            val dt = now - fpsWindowStart
                                            if (dt >= 1_000_000_000L) {
                                                lastFps = fpsWindowFrames * 1_000_000_000.0 / dt
                                                val fd = result.get(TotalCaptureResult.SENSOR_FRAME_DURATION) ?: -1L
                                                val ae = result.get(TotalCaptureResult.CONTROL_AE_TARGET_FPS_RANGE)
                                                log("N60_PROBE fps=${"%.1f".format(lastFps)} totalFrames=$frames req=$range actualAe=$ae frameDurNs=$fd")
                                                fpsWindowStart = now; fpsWindowFrames = 0
                                            }
                                            drainCodec()
                                        }
                                    }, handler)
                                    log("N60_PROBE repeating request started")
                                } catch (e: Exception) {
                                    log("N60_PROBE request failed: ${e.javaClass.simpleName}: ${e.message}")
                                }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) { log("N60_PROBE configure failed") }
                        }
                        @Suppress("DEPRECATION")
                        cam.createCaptureSession(listOf(surface), cb, handler)
                    } catch (e: Exception) {
                        log("N60_PROBE session setup failed: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
                override fun onDisconnected(cam: CameraDevice) { log("N60_PROBE camera disconnected"); cam.close() }
                override fun onError(cam: CameraDevice, error: Int) { log("N60_PROBE camera error=$error"); cam.close() }
            }, handler)
        } catch (e: Exception) {
            log("N60_PROBE start failed: ${e.javaClass.simpleName}: ${e.message}")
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
        try { session?.close() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        session = null; camera = null; codec = null
        thread?.quitSafely(); thread = null; handler = null
        log("N60_PROBE stopped totalFrames=$frames")
    }
}
