package io.github.davidleemartins.crtprobe

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.media.MediaRecorder
import android.os.Build
import android.util.Size

/** Builds the plain-text characteristics dump for one camera. */
object CameraReport {

    val sizesOfInterest = listOf(Size(3840, 2160), Size(1920, 1080))

    fun describe(cameraId: String, c: CameraCharacteristics): String = buildString {
        appendLine("== Camera $cameraId characteristics ==")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLine("Facing: ${facingName(c.get(CameraCharacteristics.LENS_FACING))}")
        appendLine("Hardware level: ${hardwareLevelName(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL))}")
        appendLine("Capabilities:")
        c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.forEach {
            appendLine("  ${capabilityName(it)}")
        }
        appendLine("Sync max latency: ${syncLatencyName(c.get(CameraCharacteristics.SYNC_MAX_LATENCY))}")

        val exp = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        appendLine("Exposure time range: " +
            (exp?.let { "${fmtUs(it.lower.toDouble())} µs .. ${fmtUs(it.upper.toDouble())} µs" } ?: "n/a"))
        val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        appendLine("Sensitivity (ISO) range: ${iso?.let { "${it.lower} .. ${it.upper}" } ?: "n/a"}")
        appendLine("Max analog sensitivity: ${c.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY) ?: "n/a"}")
        val maxFd = c.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)
        appendLine("Max frame duration: ${maxFd?.let { "${fmtUs(it.toDouble())} µs" } ?: "n/a"}")
        appendLine("Timestamp source: ${timestampSourceName(c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE))}")
        appendLine("Sensor orientation: ${c.get(CameraCharacteristics.SENSOR_ORIENTATION)}°")
        appendLine("Min focus distance: ${c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: "n/a"} diopters")
        appendLine("OIS modes: ${c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.joinToString() ?: "n/a"}")
        appendLine("Video stabilization modes: ${c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.joinToString() ?: "n/a"}")
        appendLine("AE target FPS ranges: ${c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.joinToString() ?: "n/a"}")

        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        if (map == null) {
            appendLine("No stream configuration map!")
        } else {
            appendLine("Stream min frame duration / stall duration (µs):")
            for (size in sizesOfInterest) {
                appendLine("  ${size.width}x${size.height}:")
                appendLine("    PRIVATE       ${durFormat(map.outputSizesSafe(ImageFormat.PRIVATE), size) { map.getOutputMinFrameDuration(ImageFormat.PRIVATE, it) to map.getOutputStallDuration(ImageFormat.PRIVATE, it) }}")
                appendLine("    YUV_420_888   ${durFormat(map.outputSizesSafe(ImageFormat.YUV_420_888), size) { map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, it) to map.getOutputStallDuration(ImageFormat.YUV_420_888, it) }}")
                appendLine("    SurfaceTexture ${durFormat(map.getOutputSizes(SurfaceTexture::class.java), size) { map.getOutputMinFrameDuration(SurfaceTexture::class.java, it) to map.getOutputStallDuration(SurfaceTexture::class.java, it) }}")
                appendLine("    MediaRecorder ${durFormat(map.getOutputSizes(MediaRecorder::class.java), size) { map.getOutputMinFrameDuration(MediaRecorder::class.java, it) to map.getOutputStallDuration(MediaRecorder::class.java, it) }}")
            }
            val hs = try { map.highSpeedVideoSizes } catch (e: Exception) { emptyArray() }
            if (hs.isNullOrEmpty()) {
                appendLine("High-speed video sizes: none")
            } else {
                appendLine("High-speed video sizes / fps ranges:")
                for (s in hs) {
                    val ranges = try { map.getHighSpeedVideoFpsRangesFor(s).joinToString() } catch (e: Exception) { "?" }
                    appendLine("  ${s.width}x${s.height}: $ranges")
                }
            }
        }
    }

    /**
     * Minimum frame duration for the session we actually run: a SurfaceTexture
     * preview plus a MediaRecorder surface, both at [size]. The camera can't go
     * faster than the slowest stream in the session.
     */
    fun sessionMinFrameDurationNs(c: CameraCharacteristics, size: Size): Long {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return 0
        val a = try { map.getOutputMinFrameDuration(SurfaceTexture::class.java, size) } catch (e: Exception) { 0L }
        val b = try { map.getOutputMinFrameDuration(MediaRecorder::class.java, size) } catch (e: Exception) { 0L }
        return maxOf(a, b)
    }

    private fun android.hardware.camera2.params.StreamConfigurationMap.outputSizesSafe(format: Int): Array<Size>? =
        try { getOutputSizes(format) } catch (e: Exception) { null }

    private inline fun durFormat(sizes: Array<Size>?, size: Size, get: (Size) -> Pair<Long, Long>): String {
        if (sizes == null || sizes.none { it == size }) return "not supported"
        return try {
            val (minFd, stall) = get(size)
            val fps = if (minFd > 0) " (max %.2f fps)".format(1e9 / minFd) else ""
            "min ${fmtUs(minFd.toDouble())}$fps, stall ${fmtUs(stall.toDouble())}"
        } catch (e: Exception) {
            "error: ${e.message}"
        }
    }

    fun facingName(v: Int?) = when (v) {
        CameraMetadata.LENS_FACING_BACK -> "BACK"
        CameraMetadata.LENS_FACING_FRONT -> "FRONT"
        CameraMetadata.LENS_FACING_EXTERNAL -> "EXTERNAL"
        else -> "unknown ($v)"
    }

    fun hardwareLevelName(v: Int?) = when (v) {
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "unknown ($v)"
    }

    fun syncLatencyName(v: Int?) = when (v) {
        CameraMetadata.SYNC_MAX_LATENCY_PER_FRAME_CONTROL -> "PER_FRAME_CONTROL (settings apply on the next frame)"
        CameraMetadata.SYNC_MAX_LATENCY_UNKNOWN -> "UNKNOWN"
        null -> "n/a"
        else -> "$v frames"
    }

    fun timestampSourceName(v: Int?) = when (v) {
        CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "REALTIME"
        CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "UNKNOWN"
        else -> "n/a ($v)"
    }

    fun capabilityName(v: Int) = when (v) {
        0 -> "BACKWARD_COMPATIBLE"
        1 -> "MANUAL_SENSOR"
        2 -> "MANUAL_POST_PROCESSING"
        3 -> "RAW"
        4 -> "PRIVATE_REPROCESSING"
        5 -> "READ_SENSOR_SETTINGS"
        6 -> "BURST_CAPTURE"
        7 -> "YUV_REPROCESSING"
        8 -> "DEPTH_OUTPUT"
        9 -> "CONSTRAINED_HIGH_SPEED_VIDEO"
        10 -> "MOTION_TRACKING"
        11 -> "LOGICAL_MULTI_CAMERA"
        12 -> "MONOCHROME"
        13 -> "SECURE_IMAGE_DATA"
        14 -> "SYSTEM_CAMERA"
        15 -> "OFFLINE_PROCESSING"
        16 -> "ULTRA_HIGH_RESOLUTION_SENSOR"
        17 -> "REMOSAIC_REPROCESSING"
        18 -> "DYNAMIC_RANGE_TEN_BIT"
        19 -> "STREAM_USE_CASE"
        20 -> "COLOR_SPACE_PROFILES"
        else -> "UNKNOWN_$v"
    }
}
