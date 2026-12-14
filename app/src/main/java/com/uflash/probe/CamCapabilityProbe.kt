package com.uflash.probe

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.media.CamcorderProfile
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface

object CamCapabilityProbe {
    fun dump(ctx: Context, cameraId: String, log: (String) -> Unit) {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val c = cm.getCameraCharacteristics(cameraId)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val hsSizes = map?.highSpeedVideoSizes?.toList().orEmpty()
        val hsRanges = map?.highSpeedVideoFpsRanges?.toList().orEmpty()
        log("CAP camera=$cameraId facing=${c.get(CameraCharacteristics.LENS_FACING)} flash=${c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)}")
        log("CAP hsSizes=$hsSizes")
        log("CAP hsFpsRanges=$hsRanges")
        val camInt = cameraId.toIntOrNull() ?: 0
        val qualities = listOf(
            "LOW" to CamcorderProfile.QUALITY_LOW,
            "480P" to CamcorderProfile.QUALITY_480P,
            "720P" to CamcorderProfile.QUALITY_720P,
            "1080P" to CamcorderProfile.QUALITY_1080P,
            "2160P" to CamcorderProfile.QUALITY_2160P,
            "HIGH" to CamcorderProfile.QUALITY_HIGH,
            "HIGH_SPEED_LOW" to CamcorderProfile.QUALITY_HIGH_SPEED_LOW,
            "HIGH_SPEED_480P" to CamcorderProfile.QUALITY_HIGH_SPEED_480P,
            "HIGH_SPEED_720P" to CamcorderProfile.QUALITY_HIGH_SPEED_720P,
            "HIGH_SPEED_1080P" to CamcorderProfile.QUALITY_HIGH_SPEED_1080P,
            "HIGH_SPEED_2160P" to CamcorderProfile.QUALITY_HIGH_SPEED_2160P,
            "HIGH_SPEED_HIGH" to CamcorderProfile.QUALITY_HIGH_SPEED_HIGH,
        )
        for ((name, q) in qualities) {
            val has = CamcorderProfile.hasProfile(camInt, q)
            if (!has) { log("CAP camcorder $name: no"); continue }
            try {
                val p = CamcorderProfile.get(camInt, q)
                log("CAP camcorder $name: ${p.videoFrameWidth}x${p.videoFrameHeight}@${p.videoFrameRate}fps codec=${p.videoCodec} bitRate=${p.videoBitRate}")
            } catch (e: Exception) {
                log("CAP camcorder $name: hasProfile but get failed ${e.message}")
            }
        }

        val sizes = listOf(Size(640,480), Size(720,480), Size(1280,720), Size(1440,1080), Size(1920,1080), Size(3840,2160))
        for (sz in sizes) {
            val yuv = durNs(map, ImageFormat.YUV_420_888, sz)
            val priv = durNs(map, ImageFormat.PRIVATE, sz)
            val st = durClassNs(map, SurfaceTexture::class.java, sz)
            val mr = durClassNs(map, MediaRecorder::class.java, sz)
            log("CAP size=${sz.width}x${sz.height} yuvMinNs=$yuv privMinNs=$priv surfaceTextureMinNs=$st mediaRecorderMinNs=$mr")
        }
    }

    private fun durNs(map: android.hardware.camera2.params.StreamConfigurationMap?, fmt: Int, sz: Size): Long {
        if (map == null) return -1
        return try {
            val ok = map.getOutputSizes(fmt)?.any { it.width == sz.width && it.height == sz.height } == true
            if (!ok) -2 else map.getOutputMinFrameDuration(fmt, sz)
        } catch (_: Exception) { -3 }
    }
    private fun durClassNs(map: android.hardware.camera2.params.StreamConfigurationMap?, cls: Class<*>, sz: Size): Long {
        if (map == null) return -1
        return try {
            val ok = map.getOutputSizes(cls)?.any { it.width == sz.width && it.height == sz.height } == true
            if (!ok) -2 else map.getOutputMinFrameDuration(cls, sz)
        } catch (_: Exception) { -3 }
    }

    /**
     * Measures SENSOR_ROLLING_SHUTTER_SKEW for candidate sizes by opening a normal YUV session
     * and reading one capture result. Logs skew and readout coverage at 30fps.
     */
    fun probeSkews(ctx: Context, cameraId: String, sizes: List<Size>, log: (String) -> Unit, onDone: () -> Unit) {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val thread = HandlerThread("skew-probe").also { it.start() }
        val h = Handler(thread.looper)
        val q = ArrayDeque(sizes)
        fun next() {
            val sz = q.removeFirstOrNull() ?: run {
                log("SKEW_PROBE done")
                thread.quitSafely()
                onDone()
                return
            }
            probeOne(cm, cameraId, sz, h, log) { h.post { next() } }
        }
        h.post { next() }
    }

    private fun probeOne(cm: CameraManager, cameraId: String, sz: Size, h: Handler, log: (String) -> Unit, done: () -> Unit) {
        try {
            val map = cm.getCameraCharacteristics(cameraId).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val yuvOk = map.getOutputSizes(ImageFormat.YUV_420_888)?.any { it.width == sz.width && it.height == sz.height } == true
            if (!yuvOk) { log("SKEW_PROBE ${sz.width}x${sz.height} not supported for YUV"); done(); return }
            val minDur = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, sz)
            val reader = ImageReader.newInstance(sz.width, sz.height, ImageFormat.YUV_420_888, 2)
            cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(dev: CameraDevice) {
                    try {
                        val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(reader.surface)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                            set(CaptureRequest.SENSOR_EXPOSURE_TIME, 300_000L)
                            set(CaptureRequest.SENSOR_SENSITIVITY, 400)
                            set(CaptureRequest.SENSOR_FRAME_DURATION, 33_333_333L)
                        }
                        var got = false
                        reader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, h)
                        val cb = object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                try {
                                    s.setRepeatingRequest(req.build(), object : CameraCaptureSession.CaptureCallback() {
                                        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                                            if (got) return
                                            val skew = result.get(TotalCaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: -1L
                                            val exp = result.get(TotalCaptureResult.SENSOR_EXPOSURE_TIME) ?: -1L
                                            val fd = result.get(TotalCaptureResult.SENSOR_FRAME_DURATION) ?: -1L
                                            val skewMs = skew / 1_000_000.0
                                            val coverage = if (fd > 0) skew.toDouble() / fd.toDouble() * 100.0 else skew.toDouble() / 33_333_333.0 * 100.0
                                            log("SKEW_PROBE ${sz.width}x${sz.height} minDurNs=$minDur skewNs=$skew skewMs=${"%.3f".format(skewMs)} frameDurNs=$fd expNs=$exp readoutCoverage=${"%.2f".format(coverage)}%")
                                            got = true
                                            try { session.close() } catch (_: Exception) {}
                                            try { dev.close() } catch (_: Exception) {}
                                            try { reader.close() } catch (_: Exception) {}
                                            done()
                                        }
                                    }, h)
                                } catch (e: Exception) {
                                    log("SKEW_PROBE ${sz.width}x${sz.height} request failed: ${e.message}")
                                    try { dev.close() } catch (_: Exception) {}; try { reader.close() } catch (_: Exception) {}; done()
                                }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                log("SKEW_PROBE ${sz.width}x${sz.height} configure failed")
                                try { dev.close() } catch (_: Exception) {}; try { reader.close() } catch (_: Exception) {}; done()
                            }
                        }
                        @Suppress("DEPRECATION")
                        dev.createCaptureSession(listOf(reader.surface), cb, h)
                    } catch (e: Exception) {
                        log("SKEW_PROBE ${sz.width}x${sz.height} open/setup failed: ${e.message}")
                        try { dev.close() } catch (_: Exception) {}; try { reader.close() } catch (_: Exception) {}; done()
                    }
                }
                override fun onDisconnected(dev: CameraDevice) { log("SKEW_PROBE ${sz.width}x${sz.height} disconnected"); try { dev.close() } catch (_: Exception) {}; try { reader.close() } catch (_: Exception) {}; done() }
                override fun onError(dev: CameraDevice, error: Int) {
                    log("SKEW_PROBE ${sz.width}x${sz.height} camera error=$error")
                    try { dev.close() } catch (_: Exception) {}; try { reader.close() } catch (_: Exception) {}; done()
                }
            }, h)
        } catch (e: Exception) {
            log("SKEW_PROBE ${sz.width}x${sz.height} failed: ${e.message}")
            done()
        }
    }
}
