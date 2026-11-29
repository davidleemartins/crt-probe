package io.github.davidleemartins.crtprobe

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import java.io.File
import java.io.FileDescriptor
import java.util.concurrent.Executor

/** Manual settings applied to every request. */
data class ManualSettings(
    val exposureNs: Long,
    val frameDurationNs: Long,
    val iso: Int,
    val focusDiopters: Float,
    val awbLock: Boolean,
    /**
     * Frame durations to cycle through, one per frame (a repeating burst).
     * Empty or a single value means every frame uses [frameDurationNs].
     * Used by calibration to average two camera step sizes to an exact target.
     */
    val frameDurationPatternNs: List<Long> = emptyList(),
)

/**
 * Wraps one Camera2 device and a single capture session with two outputs:
 * the on-screen preview and a persistent MediaRecorder input surface.
 *
 * Keeping the recorder surface in the session from the start means recording
 * only adds a target to the repeating request; the session (and therefore the
 * sensor timing) is not torn down and rebuilt when recording starts.
 *
 * All camera callbacks run on a dedicated background thread ([handler]).
 */
class ProbeCamera(private val context: Context, private val listener: Listener) {

    interface Listener {
        fun onCameraReady(characteristics: CameraCharacteristics)
        fun onCameraError(message: String)
        /** Called on the camera thread for every completed frame. */
        fun onFrame(frame: FrameRecord, intervalNs: Long)
    }

    val cameraId = "0"
    val streamSize = Size(1920, 1080)

    private val manager = context.getSystemService(CameraManager::class.java)
    val characteristics: CameraCharacteristics = manager.getCameraCharacteristics(cameraId)

    private var thread: HandlerThread? = null
    var handler: Handler? = null
        private set
    private var executor: Executor? = null

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var previewTexture: SurfaceTexture? = null
    private var recorderSurface: Surface? = null
    private var recorder: MediaRecorder? = null

    @Volatile var settings: ManualSettings? = null
        private set
    @Volatile var isRecording = false
        private set
    @Volatile var lastFrameNumber: Long = -1
        private set
    @Volatile var captureFailures = 0
        private set
    private var lastTimestamp = 0L

    private val opticalStabOffAvailable =
        characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF) == true
    private val videoStabOffAvailable =
        characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            ?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF) == true

    val sensorOrientation: Int = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            val frame = FrameRecord(
                frameNumber = result.frameNumber,
                timestampNs = ts,
                exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                frameDurationNs = result.get(CaptureResult.SENSOR_FRAME_DURATION),
                sensitivity = result.get(CaptureResult.SENSOR_SENSITIVITY),
                rollingShutterSkewNs = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
                tag = request.tag as? String,
            )
            val interval = if (lastTimestamp != 0L) ts - lastTimestamp else 0L
            lastTimestamp = ts
            lastFrameNumber = result.frameNumber
            listener.onFrame(frame, interval)
        }

        override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            captureFailures++
        }
    }

    /** Open the camera and start a preview into [texture]. */
    @SuppressLint("MissingPermission") // The activity checks the permission first.
    fun open(texture: SurfaceTexture) {
        if (thread != null) return
        val t = HandlerThread("camera").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        executor = Executor { h.post(it) }

        previewTexture = texture
        texture.setDefaultBufferSize(streamSize.width, streamSize.height)
        previewSurface = Surface(texture)

        try {
            recorderSurface = createConfiguredRecorderSurface()
        } catch (e: Exception) {
            listener.onCameraError("Could not create the recorder surface: ${e.message}")
            return
        }

        try {
            manager.openCamera(cameraId, executor!!, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    createSession(d)
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    device = null
                    listener.onCameraError("Camera disconnected (another app may have taken it).")
                }

                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    device = null
                    listener.onCameraError("Camera device error: ${deviceErrorName(error)}")
                }
            })
        } catch (e: CameraAccessException) {
            listener.onCameraError("Cannot open camera $cameraId: ${e.message}")
        } catch (e: SecurityException) {
            listener.onCameraError("Camera permission missing.")
        }
    }

    /**
     * A persistent input surface has no size or format until an encoder has
     * been configured with it once. Configure (prepare) a throwaway recorder,
     * then release it; the surface keeps its configuration and can be handed
     * to the camera session and to later recorders.
     */
    private fun createConfiguredRecorderSurface(): Surface {
        val surface = MediaCodec.createPersistentInputSurface()
        val dummy = newRecorder()
        val tmp = File(context.cacheDir, "recorder-setup.mp4")
        try {
            configureRecorder(dummy, surface, orientationHint = 0)
            dummy.setOutputFile(tmp.absolutePath)
            dummy.prepare()
        } finally {
            dummy.release()
            tmp.delete()
        }
        return surface
    }

    private fun newRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()

    private fun configureRecorder(r: MediaRecorder, surface: Surface, orientationHint: Int) {
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        r.setVideoSize(streamSize.width, streamSize.height)
        // Container frame-rate hint only. Real frame timing comes from the
        // camera buffer timestamps, so 30.075 fps material is stored as-is.
        r.setVideoFrameRate(30)
        r.setVideoEncodingBitRate(20_000_000)
        r.setOrientationHint(orientationHint)
        r.setInputSurface(surface)
    }

    /**
     * Create the normal (regular) session. [onReady] is used when coming back
     * from the high-speed test; otherwise the listener is told the camera is ready.
     */
    /**
     * TextureView resets its buffer size to the view's pixel size whenever the
     * view is resized (keyboard, system bars). The camera needs exactly
     * [streamSize] (high-speed mode only accepts a few sizes), so set it again
     * before every session is created.
     */
    fun pinPreviewBufferSize() {
        previewTexture?.setDefaultBufferSize(streamSize.width, streamSize.height)
    }

    private fun createSession(d: CameraDevice, onReady: (() -> Unit)? = null) {
        pinPreviewBufferSize()
        val outputs = listOf(OutputConfiguration(previewSurface!!), OutputConfiguration(recorderSurface!!))
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR, outputs, executor!!,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    if (onReady != null) {
                        setRepeating()
                        onReady()
                    } else {
                        listener.onCameraReady(characteristics)
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    listener.onCameraError("Capture session configuration failed (preview + recorder at ${streamSize.width}x${streamSize.height}).")
                }
            })
        try {
            d.createCaptureSession(config)
        } catch (e: Exception) {
            listener.onCameraError("createCaptureSession failed: ${e.message}")
        }
    }

    /** Apply new manual settings to the repeating request. Safe to call from any thread. */
    fun apply(newSettings: ManualSettings) {
        settings = newSettings
        post { setRepeating() }
    }

    private fun setRepeating() {
        val s = session ?: return
        val pattern = settings?.frameDurationPatternNs.orEmpty()
        try {
            if (pattern.size <= 1) {
                val req = buildRequest(isRecording, pattern.firstOrNull(), tag = null) ?: return
                s.setRepeatingRequest(req, captureCallback, handler)
            } else {
                // The camera cycles through this list forever, one request per frame.
                val burst = pattern.map { buildRequest(isRecording, it, tag = null) ?: return }
                s.setRepeatingBurst(burst, captureCallback, handler)
            }
        } catch (e: Exception) {
            listener.onCameraError("setRepeating failed: ${e.message}")
        }
    }

    /**
     * Build one manual request.
     * AE and AF are off; AWB may run (CONTROL_MODE_AUTO) but can be locked.
     * Stabilization is turned off because it can crop/warp and, on some
     * devices, change timing.
     */
    private fun buildRequest(includeRecorder: Boolean, frameDurationNs: Long?, tag: String?): CaptureRequest? {
        val d = device ?: return null
        val s = settings ?: return null
        return try {
            d.createCaptureRequest(CameraDevice.TEMPLATE_MANUAL).apply {
                addTarget(previewSurface!!)
                if (includeRecorder) addTarget(recorderSurface!!)
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_MANUAL)
                set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
                set(CaptureRequest.CONTROL_AWB_LOCK, s.awbLock)
                if (videoStabOffAvailable) {
                    set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                }
                if (opticalStabOffAvailable) {
                    set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                }
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, s.exposureNs)
                set(CaptureRequest.SENSOR_FRAME_DURATION, frameDurationNs ?: s.frameDurationNs)
                set(CaptureRequest.SENSOR_SENSITIVITY, s.iso)
                set(CaptureRequest.LENS_FOCUS_DISTANCE, s.focusDiopters)
                if (tag != null) setTag(tag)
            }.build()
        } catch (e: Exception) {
            listener.onCameraError("Building request failed: ${e.message}")
            null
        }
    }

    /**
     * Submit ONE extra frame whose duration is longer by [extraNs], tagged so it
     * can be found in the results. The repeating request continues afterwards.
     * Must be called on the camera thread. Returns the last completed frame
     * number at the moment of submission (for latency reporting), or -1.
     */
    fun submitNudge(extraNs: Long): Long {
        val s = session ?: return -1
        val base = settings ?: return -1
        val req = buildRequest(isRecording, base.frameDurationNs + extraNs, Timing.NUDGE_TAG) ?: return -1
        return try {
            val at = lastFrameNumber
            s.capture(req, captureCallback, handler)
            at
        } catch (e: Exception) {
            listener.onCameraError("Nudge capture failed: ${e.message}")
            -1
        }
    }

    /** Start recording into [fd]. Must be called on the camera thread. */
    fun startRecording(fd: FileDescriptor, orientationHint: Int): Boolean {
        if (isRecording) return false
        val r = newRecorder()
        return try {
            configureRecorder(r, recorderSurface!!, orientationHint)
            r.setOutputFile(fd)
            r.prepare()
            r.start()
            recorder = r
            isRecording = true
            setRepeating()
            true
        } catch (e: Exception) {
            r.release()
            listener.onCameraError("Could not start recording: ${e.message}")
            false
        }
    }

    /**
     * Stop recording. The recorder target is removed from the repeating request
     * first, then the recorder is stopped a moment later so frames already in
     * flight can drain. [done] runs on the camera thread.
     */
    fun stopRecording(done: (Boolean) -> Unit) {
        val r = recorder
        if (!isRecording || r == null) {
            done(false); return
        }
        isRecording = false
        setRepeating()
        handler?.postDelayed({
            val ok = try {
                r.stop(); true
            } catch (e: RuntimeException) {
                listener.onCameraError("Recorder stop failed (no frames reached the encoder?): ${e.message}")
                false
            } finally {
                r.release()
                recorder = null
            }
            done(ok)
        }, 300)
    }

    // ---- High-speed (120/240 fps) experiment ----

    data class HighSpeedCase(
        val label: String,
        val fpsRange: Range<Int>,
        val manual: Boolean,
        val exposureNs: Long,
        val frameDurationNs: Long,
        val iso: Int,
        /** Manual focus in diopters; null leaves autofocus on. */
        val focusDiopters: Float? = null,
    )

    data class HighSpeedResult(val case: HighSpeedCase, val frames: List<FrameRecord>, val error: String?)

    /**
     * Temporarily switch to a constrained high-speed session (preview only, at
     * [streamSize]) and run each case: a repeating burst built with
     * createHighSpeedRequestList, with or without manual exposure / frame
     * duration. Frame timestamps show whether the camera honored the manual
     * timing. Afterwards the normal session is rebuilt.
     *
     * Android documents that high-speed sessions support only a subset of
     * controls; this measures what this phone actually does.
     * Must be called on the camera thread. [onDone] runs on the camera thread.
     */
    fun runHighSpeedTests(
        cases: List<HighSpeedCase>,
        skip: Int,
        count: Int,
        onProgress: (String) -> Unit,
        onDone: (List<HighSpeedResult>, String?) -> Unit,
    ) {
        val d = device ?: return onDone(emptyList(), "camera not open")
        if (isRecording) return onDone(emptyList(), "stop recording first")
        val results = ArrayList<HighSpeedResult>()
        val regular = session
        session = null // apply() must not touch the session while the experiment runs
        try { regular?.close() } catch (_: Exception) {}

        fun restore(error: String?) {
            createSession(d) { onDone(results, error) }
        }

        pinPreviewBufferSize()
        val outputs = listOf(OutputConfiguration(previewSurface!!))
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_HIGH_SPEED, outputs, executor!!,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    val hs = s as? CameraConstrainedHighSpeedCaptureSession
                    if (hs == null) {
                        s.close(); restore("session is not a high-speed session"); return
                    }
                    runCase(hs, cases, 0, skip, count, results, onProgress) {
                        try { hs.close() } catch (_: Exception) {}
                        restore(null)
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    restore("high-speed session configuration failed at ${streamSize.width}x${streamSize.height}")
                }
            })
        try {
            d.createCaptureSession(config)
        } catch (e: Exception) {
            restore("could not create high-speed session: ${e.message}")
        }
    }

    private fun runCase(
        hs: CameraConstrainedHighSpeedCaptureSession,
        cases: List<HighSpeedCase>,
        index: Int,
        skip: Int,
        count: Int,
        results: MutableList<HighSpeedResult>,
        onProgress: (String) -> Unit,
        finished: () -> Unit,
    ) {
        if (index >= cases.size) { finished(); return }
        val c = cases[index]
        val next = { handler?.postDelayed({ runCase(hs, cases, index + 1, skip, count, results, onProgress, finished) }, 300) }
        onProgress("High-speed case ${index + 1}/${cases.size}: ${c.label}…")

        val frames = ArrayList<FrameRecord>()
        var seen = 0
        var done = false
        val cb = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                if (done) return
                val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                if (++seen <= skip) return
                frames += FrameRecord(
                    result.frameNumber, ts,
                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                    result.get(CaptureResult.SENSOR_FRAME_DURATION),
                    result.get(CaptureResult.SENSOR_SENSITIVITY),
                    result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
                    null,
                )
                if (frames.size >= count) {
                    done = true
                    try { hs.stopRepeating() } catch (_: Exception) {}
                    results += HighSpeedResult(c, ArrayList(frames), null)
                    next()
                }
            }
        }
        try {
            val builder = device!!.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(previewSurface!!)
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, c.fpsRange)
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                if (c.manual) {
                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, c.exposureNs)
                    set(CaptureRequest.SENSOR_FRAME_DURATION, c.frameDurationNs)
                    set(CaptureRequest.SENSOR_SENSITIVITY, c.iso)
                }
                c.focusDiopters?.let {
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.LENS_FOCUS_DISTANCE, it)
                }
            }
            val list = hs.createHighSpeedRequestList(builder.build())
            hs.setRepeatingBurst(list, cb, handler)
        } catch (e: Exception) {
            results += HighSpeedResult(c, emptyList(), "${e.javaClass.simpleName}: ${e.message}")
            next()
            return
        }
        // Watchdog: a case that produces no frames must not hang the test.
        handler?.postDelayed({
            if (!done) {
                done = true
                try { hs.stopRepeating() } catch (_: Exception) {}
                results += HighSpeedResult(c, ArrayList(frames), "timed out after ${frames.size} frames")
                next()
            }
        }, 30_000)
    }

    // ---- Live high-speed session (band calibration) ----
    //
    // One high-speed session with preview + recorder kept open while the
    // activity measures the band on screen and adjusts the timing. Every request
    // targets both surfaces, so a recorder must be running whenever frames are
    // requested (the calibration itself is recorded, which also documents it).

    private var hsSession: CameraConstrainedHighSpeedCaptureSession? = null
    private var hsRecorder: MediaRecorder? = null
    private val hsFrames = ArrayList<FrameRecord>()
    @Volatile var hsFrameCount = 0
        private set

    private val hsCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            hsFrameCount++
            if (hsFrames.size < 20_000) {
                hsFrames += FrameRecord(
                    result.frameNumber, ts,
                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                    result.get(CaptureResult.SENSOR_FRAME_DURATION),
                    result.get(CaptureResult.SENSOR_SENSITIVITY),
                    result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
                    request.tag as? String,
                )
            }
        }
    }

    /** Frame reports collected since [openHighSpeed] (copy; call on the camera thread). */
    fun hsFramesSnapshot(): List<FrameRecord> = ArrayList(hsFrames)

    /** Must be called on the camera thread. Callbacks run on the camera thread. */
    fun openHighSpeed(onReady: () -> Unit, onError: (String) -> Unit) {
        val d = device ?: return onError("camera not open")
        if (isRecording) return onError("stop recording first")
        hsFrames.clear(); hsFrameCount = 0
        val regular = session
        session = null
        try { regular?.close() } catch (_: Exception) {}
        pinPreviewBufferSize()
        val outputs = listOf(OutputConfiguration(previewSurface!!), OutputConfiguration(recorderSurface!!))
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_HIGH_SPEED, outputs, executor!!,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    val hs = s as? CameraConstrainedHighSpeedCaptureSession
                    if (hs == null) {
                        s.close(); createSession(d) { onError("not a high-speed session") }; return
                    }
                    hsSession = hs
                    onReady()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    createSession(d) { onError("high-speed session configuration failed") }
                }
            })
        try {
            d.createCaptureSession(config)
        } catch (e: Exception) {
            createSession(d) { onError("could not create high-speed session: ${e.message}") }
        }
    }

    /** Start a high-frame-rate recorder on the persistent surface. Returns an error or null. */
    fun hsStartRecorder(fd: FileDescriptor, fps: Int, bitrate: Int, orientationHint: Int): String? {
        if (hsRecorder != null) return "recorder already running"
        val r = newRecorder()
        return try {
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            r.setVideoSize(streamSize.width, streamSize.height)
            r.setVideoFrameRate(fps)
            r.setCaptureRate(fps.toDouble())
            r.setVideoEncodingBitRate(bitrate)
            r.setOrientationHint(orientationHint)
            r.setInputSurface(recorderSurface!!)
            r.setOutputFile(fd)
            r.prepare()
            r.start()
            hsRecorder = r
            null
        } catch (e: Exception) {
            r.release()
            "recorder setup failed: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    private fun hsRequests(c: HighSpeedCase, awbLock: Boolean, extraNs: Long, tag: String?): List<CaptureRequest> {
        val hs = hsSession ?: error("no high-speed session")
        val b = device!!.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(previewSurface!!)
            addTarget(recorderSurface!!)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, c.fpsRange)
            set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            set(CaptureRequest.CONTROL_AWB_LOCK, awbLock)
            set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, c.exposureNs)
            set(CaptureRequest.SENSOR_FRAME_DURATION, c.frameDurationNs + extraNs)
            set(CaptureRequest.SENSOR_SENSITIVITY, c.iso)
            c.focusDiopters?.let {
                set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                set(CaptureRequest.LENS_FOCUS_DISTANCE, it)
            }
            if (tag != null) setTag(tag)
        }
        return hs.createHighSpeedRequestList(b.build())
    }

    /** Replace the repeating burst. Returns an error or null. Camera thread. */
    fun hsRepeat(c: HighSpeedCase, awbLock: Boolean): String? = hsRepeatPattern(c, listOf(c.frameDurationNs), awbLock)

    /**
     * Repeating burst that cycles through [frameDurationsNs], one high-speed
     * batch (2 frames at 120 fps) per entry. Used to mix two of the camera's
     * frame-duration steps so the average lands between them.
     */
    fun hsRepeatPattern(c: HighSpeedCase, frameDurationsNs: List<Long>, awbLock: Boolean): String? = try {
        val list = frameDurationsNs.flatMap { hsRequests(c.copy(frameDurationNs = it), awbLock, 0, null) }
        hsSession!!.setRepeatingBurst(list, hsCallback, handler); null
    } catch (e: Exception) { "setRepeatingBurst failed: ${e.javaClass.simpleName}: ${e.message}" }

    /**
     * Send ONE extra burst (one batch of frames) with longer frames, then the
     * repeating burst continues. Returns an error or null. Camera thread.
     */
    fun hsNudge(c: HighSpeedCase, awbLock: Boolean, extraNs: Long): String? = try {
        hsSession!!.captureBurst(hsRequests(c, awbLock, extraNs, Timing.NUDGE_TAG), hsCallback, handler); null
    } catch (e: Exception) { "captureBurst failed: ${e.javaClass.simpleName}: ${e.message}" }

    /** Stop requesting frames, let them drain, stop the recorder. [done] on camera thread. */
    fun hsStopRecorder(done: (Boolean) -> Unit) {
        try { hsSession?.stopRepeating() } catch (_: Exception) {}
        handler?.postDelayed({
            val r = hsRecorder
            hsRecorder = null
            val ok = if (r == null) false else try { r.stop(); true } catch (e: RuntimeException) { false } finally { r.release() }
            done(ok)
        }, 400)
    }

    /** Leave high-speed mode and rebuild the normal session. [done] on camera thread. */
    fun closeHighSpeed(done: (String?) -> Unit) {
        val d = device
        try { hsSession?.stopRepeating() } catch (_: Exception) {}
        hsRecorder?.let { r -> try { r.stop() } catch (_: Exception) {}; r.release() }
        hsRecorder = null
        try { hsSession?.close() } catch (_: Exception) {}
        hsSession = null
        if (d == null) done("camera closed") else createSession(d) { done(null) }
    }

    // ---- High-speed RECORDING experiment ----

    data class HighSpeedRecording(
        val case: HighSpeedCase,
        /** Every capture result while recording (preview + video requests). */
        val frames: List<FrameRecord>,
        val video: ResultsStore.VideoTarget?,
        val recorded: Boolean,
        val error: String?,
    )

    /**
     * Like [runHighSpeedTests], but the session includes the recorder surface
     * and each case is recorded for [recordMs]. The video stream receives every
     * sensor frame, so the capture-result timestamps and the saved file show
     * the camera's true frame rate (the preview-only test saw only every 2nd
     * or 4th frame).
     *
     * [openVideo] / [closeVideo] create and finish the output file for a case.
     * Must be called on the camera thread; [onDone] runs on the camera thread.
     */
    fun runHighSpeedRecordingTests(
        cases: List<HighSpeedCase>,
        recordMs: Long,
        skip: Int,
        orientationHint: Int,
        openVideo: (HighSpeedCase) -> ResultsStore.VideoTarget?,
        closeVideo: (ResultsStore.VideoTarget, Boolean) -> Unit,
        onProgress: (String) -> Unit,
        onDone: (List<HighSpeedRecording>, String?) -> Unit,
    ) {
        val d = device ?: return onDone(emptyList(), "camera not open")
        if (isRecording) return onDone(emptyList(), "stop recording first")
        val results = ArrayList<HighSpeedRecording>()
        val regular = session
        session = null
        try { regular?.close() } catch (_: Exception) {}

        fun restore(error: String?) {
            createSession(d) { onDone(results, error) }
        }

        pinPreviewBufferSize()
        val outputs = listOf(OutputConfiguration(previewSurface!!), OutputConfiguration(recorderSurface!!))
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_HIGH_SPEED, outputs, executor!!,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    val hs = s as? CameraConstrainedHighSpeedCaptureSession
                    if (hs == null) {
                        s.close(); restore("session is not a high-speed session"); return
                    }
                    recordCase(hs, cases, 0, recordMs, skip, orientationHint, openVideo, closeVideo, results, onProgress) {
                        try { hs.close() } catch (_: Exception) {}
                        restore(null)
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    restore("high-speed session (preview + recorder) configuration failed at ${streamSize.width}x${streamSize.height}")
                }
            })
        try {
            d.createCaptureSession(config)
        } catch (e: Exception) {
            restore("could not create high-speed session: ${e.message}")
        }
    }

    private fun recordCase(
        hs: CameraConstrainedHighSpeedCaptureSession,
        cases: List<HighSpeedCase>,
        index: Int,
        recordMs: Long,
        skip: Int,
        orientationHint: Int,
        openVideo: (HighSpeedCase) -> ResultsStore.VideoTarget?,
        closeVideo: (ResultsStore.VideoTarget, Boolean) -> Unit,
        results: MutableList<HighSpeedRecording>,
        onProgress: (String) -> Unit,
        finished: () -> Unit,
    ) {
        if (index >= cases.size) { finished(); return }
        val c = cases[index]
        val next = {
            handler?.postDelayed({
                recordCase(hs, cases, index + 1, recordMs, skip, orientationHint, openVideo, closeVideo, results, onProgress, finished)
            }, 500)
        }
        onProgress("High-speed recording ${index + 1}/${cases.size}: ${c.label} (${recordMs / 1000} s)…")

        val video = try { openVideo(c) } catch (e: Exception) { null }
        if (video == null) {
            results += HighSpeedRecording(c, emptyList(), null, false, "could not create the video file")
            next(); return
        }

        // The encoder must be told the high rate, or it may drop frames.
        val r = newRecorder()
        try {
            val fps = c.fpsRange.upper
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            r.setVideoSize(streamSize.width, streamSize.height)
            r.setVideoFrameRate(fps)
            r.setCaptureRate(fps.toDouble())
            r.setVideoEncodingBitRate(50_000_000)
            r.setOrientationHint(orientationHint)
            r.setInputSurface(recorderSurface!!)
            r.setOutputFile(video.pfd.fileDescriptor)
            r.prepare()
            r.start()
        } catch (e: Exception) {
            r.release()
            closeVideo(video, false)
            results += HighSpeedRecording(c, emptyList(), null, false, "recorder setup failed: ${e.javaClass.simpleName}: ${e.message}")
            next(); return
        }

        val frames = ArrayList<FrameRecord>()
        var seen = 0
        val cb = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                if (++seen <= skip) return
                frames += FrameRecord(
                    result.frameNumber, ts,
                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                    result.get(CaptureResult.SENSOR_FRAME_DURATION),
                    result.get(CaptureResult.SENSOR_SENSITIVITY),
                    result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
                    null,
                )
            }
        }

        var error: String? = null
        try {
            val builder = device!!.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(previewSurface!!)
                addTarget(recorderSurface!!)
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, c.fpsRange)
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                if (c.manual) {
                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, c.exposureNs)
                    set(CaptureRequest.SENSOR_FRAME_DURATION, c.frameDurationNs)
                    set(CaptureRequest.SENSOR_SENSITIVITY, c.iso)
                }
                c.focusDiopters?.let {
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.LENS_FOCUS_DISTANCE, it)
                }
            }
            hs.setRepeatingBurst(hs.createHighSpeedRequestList(builder.build()), cb, handler)
        } catch (e: Exception) {
            error = "${e.javaClass.simpleName}: ${e.message}"
        }

        handler?.postDelayed({
            try { hs.stopRepeating() } catch (_: Exception) {}
            // Let in-flight frames reach the encoder, then stop it.
            handler?.postDelayed({
                val ok = try { r.stop(); true } catch (e: RuntimeException) {
                    if (error == null) error = "recorder stop failed (no frames reached the encoder?)"
                    false
                } finally { r.release() }
                closeVideo(video, ok)
                results += HighSpeedRecording(c, ArrayList(frames), if (ok) video else null, ok, error)
                next()
            }, 400)
        }, if (error != null) 100L else recordMs)
    }

    fun post(block: () -> Unit) {
        handler?.post(block)
    }

    fun postDelayed(delayMs: Long, block: () -> Unit) {
        handler?.postDelayed(block, delayMs)
    }

    fun close() {
        val h = handler ?: return
        val t = thread
        h.post {
            try { recorder?.let { if (isRecording) it.stop() } } catch (_: Exception) {}
            hsRecorder?.let { r -> try { r.stop() } catch (_: Exception) {}; r.release() }
            hsRecorder = null
            try { hsSession?.close() } catch (_: Exception) {}
            hsSession = null
            recorder?.release(); recorder = null; isRecording = false
            try { session?.close() } catch (_: Exception) {}
            session = null
            device?.close(); device = null
            previewSurface?.release(); previewSurface = null
            previewTexture = null
            recorderSurface?.release(); recorderSurface = null
            lastTimestamp = 0L
            t?.quitSafely()
        }
        thread = null
        handler = null
        executor = null
    }

    private fun deviceErrorName(e: Int) = when (e) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "camera in use"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "too many cameras open"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "camera disabled by policy"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "fatal device error"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "camera service error"
        else -> "code $e"
    }
}
