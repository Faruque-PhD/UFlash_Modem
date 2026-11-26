package com.uflash.probe

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build

/** Dumps everything about the camera/flash stack that matters for rolling-shutter OCC. */
object CapabilityReport {

    private val capNames = mapOf(
        0 to "BACKWARD_COMPATIBLE", 1 to "MANUAL_SENSOR", 2 to "MANUAL_POST_PROCESSING",
        3 to "RAW", 4 to "PRIVATE_REPROCESSING", 5 to "READ_SENSOR_SETTINGS",
        6 to "BURST_CAPTURE", 7 to "YUV_REPROCESSING", 8 to "DEPTH_OUTPUT",
        9 to "CONSTRAINED_HIGH_SPEED_VIDEO", 10 to "MOTION_TRACKING",
        11 to "LOGICAL_MULTI_CAMERA", 12 to "MONOCHROME", 13 to "SECURE_IMAGE_DATA",
        14 to "SYSTEM_CAMERA", 15 to "OFFLINE_PROCESSING"
    )
    private val levelNames = mapOf(0 to "LIMITED", 1 to "FULL", 2 to "LEGACY", 3 to "LEVEL_3", 4 to "EXTERNAL")

    fun build(ctx: Context): String {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val sb = StringBuilder()
        fun l(s: String) { sb.appendLine(s) }

        l("DEVICE ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        if (Build.VERSION.SDK_INT >= 31) l("SOC ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
        l("Camera ids: ${cm.cameraIdList.joinToString()}")

        for (id in cm.cameraIdList) {
            val c = cm.getCameraCharacteristics(id)
            l("")
            l("--- camera $id ---")
            val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                else -> "EXTERNAL"
            }
            l("facing=$facing  hwLevel=${levelNames[c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)]}")
            l("capabilities=" + (c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.joinToString { capNames[it] ?: it.toString() }))
            if (Build.VERSION.SDK_INT >= 28 && c.physicalCameraIds.isNotEmpty())
                l("physicalIds=${c.physicalCameraIds}")
            l("focalLengths(mm)=${c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString()}")
            l("pixelArray=${c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)} active=${c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)}")
            l("sensorOrientation=${c.get(CameraCharacteristics.SENSOR_ORIENTATION)}  timestampSource=${c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)} (1=REALTIME)")

            val flash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)
            l("flashAvailable=$flash")
            if (flash == true && Build.VERSION.SDK_INT >= 33) {
                l("flashStrength max=${c.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL)} default=${c.get(CameraCharacteristics.FLASH_INFO_STRENGTH_DEFAULT_LEVEL)}")
            }

            l("exposureTime(ns) range=${c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)}")
            l("ISO range=${c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)}")
            l("maxFrameDuration(ns)=${c.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)}")
            l("AE fps ranges=${c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.joinToString()}")
            l("SYNC_MAX_LATENCY=${c.get(CameraCharacteristics.SYNC_MAX_LATENCY)} (0 = per-frame control, -1 = unknown)")
            l("pipelineMaxDepth=${c.get(CameraCharacteristics.REQUEST_PIPELINE_MAX_DEPTH)}")

            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map != null) {
                val sizes = map.getOutputSizes(ImageFormat.YUV_420_888)
                    ?.sortedByDescending { it.width * it.height } ?: emptyList()
                l("YUV_420_888 sizes (max fps from min frame duration):")
                for (s in sizes.take(12)) {
                    val dur = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, s)
                    val fps = if (dur > 0) 1e9 / dur else 0.0
                    l("   ${s.width}x${s.height}  ~%.0f fps".format(fps))
                }
                val hs = try { map.highSpeedVideoSizes } catch (e: Exception) { null }
                if (hs == null || hs.isEmpty()) {
                    l("highSpeed (constrained) sizes: NONE exposed to Camera2")
                } else {
                    l("highSpeed (constrained) sizes exposed to Camera2:")
                    for (s in hs) l("   ${s.width}x${s.height} fps ranges: ${map.getHighSpeedVideoFpsRangesFor(s).joinToString()}")
                }
            }
        }
        return sb.toString()
    }
}
