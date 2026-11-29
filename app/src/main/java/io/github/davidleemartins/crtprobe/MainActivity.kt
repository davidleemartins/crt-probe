package io.github.davidleemartins.crtprobe

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.camera2.CameraCharacteristics
import android.os.Bundle
import android.text.InputType
import android.util.Range
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Single screen: preview on the left, controls and results on the right.
 * The UI is built in code to keep the project free of extra libraries.
 */
class MainActivity : Activity(), ProbeCamera.Listener {

    private val presets = listOf(50.00, 59.94, 60.00, 60.15, 70.09, 75.00, 85.00)

    private lateinit var texture: AspectTextureView
    private lateinit var live: TextView
    private lateinit var refreshField: EditText
    private lateinit var kField: EditText
    private lateinit var periodsField: EditText
    private lateinit var nudgeField: EditText
    private lateinit var planText: TextView
    private lateinit var isoLabel: TextView
    private lateinit var isoBar: SeekBar
    private lateinit var focusLabel: TextView
    private lateinit var focusBar: SeekBar
    private lateinit var awbLock: CheckBox
    private lateinit var output: TextView
    private lateinit var outputScroll: ScrollView
    private val actionButtons = mutableListOf<View>()

    private var camera: ProbeCamera? = null
    private lateinit var store: ResultsStore

    private var characteristicsText = ""
    private val summary = StringBuilder()
    private var exposureRange = Range(1_000L, 1_000_000_000L)
    private var isoRange = Range(100, 3200)
    private var minFocusDiopters = 0f
    private var sessionMinFrameDurationNs = 0L
    private var currentPlan: TimingPlan? = null
    private var busy = false
    private var activeVideo: ResultsStore.VideoTarget? = null

    // ---- Frame collection (accessed only on the camera thread) ----

    /**
     * Collects frames for one test. The first [skip] frames are ignored so new
     * settings have time to take effect (requests are pipelined a few frames
     * deep). [onEach] gets the number of frames collected so far.
     */
    private class Collector(
        val skip: Int,
        val count: Int,
        val onEach: ((Int) -> Unit)? = null,
        val onDone: (List<FrameRecord>) -> Unit,
    ) {
        var seen = 0
        val frames = ArrayList<FrameRecord>()
        var finished = false

        /** Returns true when this collector is finished. */
        fun accept(f: FrameRecord): Boolean {
            if (finished) return true
            seen++
            if (seen <= skip) return false
            frames += f
            onEach?.invoke(frames.size)
            if (frames.size >= count) {
                finished = true
                onDone(frames)
                return true
            }
            return false
        }
    }

    private var collector: Collector? = null
    private var liveCounter = 0

    private val appVersion: String by lazy {
        try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" } catch (e: Exception) { "?" }
    }

    // ---- Lifecycle ----

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ResultsStore(this)
        setContentView(buildUi())
        appendOutput("crt-probe ${appVersion}  session ${store.sessionName}\n" +
            "Results: Download/crt-probe/${store.sessionName}/ and\n" +
            "Android/data/$packageName/files/results/${store.sessionName}/\n")
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCameraIfReady()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onPause() {
        stopEverything()
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCameraIfReady()
            else appendOutput("Camera permission denied. The app can't do anything without it.")
        }
    }

    private fun startCameraIfReady() {
        if (camera != null || !texture.isAvailable) return
        try {
            val cam = ProbeCamera(this, this)
            camera = cam
            cam.open(texture.surfaceTexture!!)
        } catch (e: Exception) {
            camera = null
            appendOutput("ERROR opening camera: ${e.message}")
        }
    }

    private fun stopEverything() {
        val cam = camera ?: return
        cam.post { collector = null }
        activeVideo?.let {
            store.finishVideo(it, keep = false)
            appendOutput("Recording aborted (app paused).")
        }
        activeVideo = null
        cam.close()
        camera = null
        setBusy(false)
    }

    // ---- ProbeCamera.Listener (camera thread) ----

    override fun onCameraReady(characteristics: CameraCharacteristics) {
        runOnUiThread { onCameraReadyUi(characteristics) }
    }

    override fun onCameraError(message: String) {
        runOnUiThread {
            appendOutput("ERROR: $message")
            setBusy(false)
        }
    }

    override fun onFrame(frame: FrameRecord, intervalNs: Long) {
        val c = collector
        if (c != null && c.accept(frame) && collector === c) collector = null
        if (++liveCounter % 8 == 0) {
            val text = "exp ${frame.exposureNs?.let { fmtUs(it.toDouble()) } ?: "?"} µs   " +
                "frame ${frame.frameDurationNs?.let { fmtUs(it.toDouble()) } ?: "?"} µs   " +
                "Δt ${fmtUs(intervalNs.toDouble())} µs   " +
                (if (intervalNs > 0) "%.3f fps   ".format(1e9 / intervalNs) else "") +
                "ISO ${frame.sensitivity ?: "?"}" +
                (if (camera?.isRecording == true) "   ● REC" else "")
            runOnUiThread { live.text = text }
        }
    }

    // ---- Camera ready ----

    private fun onCameraReadyUi(c: CameraCharacteristics) {
        val cam = camera ?: return
        characteristicsText = CameraReport.describe(cam.cameraId, c)
        exposureRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: exposureRange
        isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: isoRange
        minFocusDiopters = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        sessionMinFrameDurationNs = CameraReport.sessionMinFrameDurationNs(c, cam.streamSize)

        appendOutput(characteristicsText)
        appendOutput("Session min frame duration (preview + recorder at " +
            "${cam.streamSize.width}x${cam.streamSize.height}): ${fmtUs(sessionMinFrameDurationNs.toDouble())} µs\n")
        saveText("characteristics.txt", characteristicsText +
            "\nSession min frame duration: ${fmtUs(sessionMinFrameDurationNs.toDouble())} µs\n")

        // Default ISO 400 and focus 1 m (1 diopter), clamped to what the camera supports.
        isoBar.progress = isoToProgress(400.coerceIn(isoRange.lower, isoRange.upper))
        if (minFocusDiopters > 0f) {
            focusBar.isEnabled = true
            focusBar.progress = ((1f / minFocusDiopters).coerceIn(0f, 1f) * 1000).roundToInt()
        } else {
            focusBar.isEnabled = false
        }
        updateLabels()
        applyFromFields()
    }

    // ---- Settings ----

    private fun readPlan(refreshOverride: Double? = null, ignoreKOverride: Boolean = false): TimingPlan? {
        val hz = refreshOverride ?: refreshField.text.toString().trim().toDoubleOrNull()
        if (hz == null || hz < 20 || hz > 300) {
            appendOutput("Enter a refresh rate between 20 and 300 Hz.")
            return null
        }
        val kText = kField.text.toString().trim()
        val k = if (ignoreKOverride || kText.isEmpty()) null else kText.toIntOrNull()?.takeIf { it >= 1 }
        if (!ignoreKOverride && kText.isNotEmpty() && k == null) {
            appendOutput("k must be a whole number of 1 or more (leave blank for automatic).")
            return null
        }
        val periods = periodsField.text.toString().trim().toIntOrNull()?.takeIf { it >= 1 } ?: 1
        return try {
            Timing.plan(hz, sessionMinFrameDurationNs, exposureRange.lower, exposureRange.upper, k, periods)
        } catch (e: IllegalArgumentException) {
            appendOutput("Invalid settings: ${e.message}")
            null
        }
    }

    private fun applyPlan(plan: TimingPlan) {
        val cam = camera ?: return
        currentPlan = plan
        cam.apply(ManualSettings(
            exposureNs = plan.exposureNs,
            frameDurationNs = plan.frameDurationNs,
            iso = progressToIso(isoBar.progress),
            focusDiopters = progressToFocus(focusBar.progress),
            awbLock = awbLock.isChecked,
        ))
        planText.text = buildString {
            append("${"%.3f".format(plan.refreshHz)} Hz → k=${plan.k}, frame ${fmtUs(plan.frameDurationNs.toDouble())} µs ")
            append("(${"%.3f".format(plan.targetFps)} fps), exposure ${fmtUs(plan.exposureNs.toDouble())} µs")
            plan.notes.forEach { append("\n• $it") }
        }
    }

    private fun applyFromFields(): TimingPlan? = readPlan()?.also { applyPlan(it) }

    /** Re-send the current timing with new ISO / focus / AWB values. */
    private fun reapply() {
        currentPlan?.let { applyPlan(it) }
    }

    // ---- Tests ----

    private fun runSingleTest() {
        val plan = applyFromFields() ?: return
        setBusy(true)
        val label = "%.3fHz-k%d".format(plan.refreshHz, plan.k)
        appendOutput("Running 300-frame test at ${"%.3f".format(plan.refreshHz)} Hz…")
        collect(skip = 20, count = 300) { frames ->
            val stats = Timing.summarize(label, plan, frames)
            runOnUiThread {
                appendOutput(stats.report())
                saveRun(label, stats.report(), frames)
                setBusy(false)
            }
        }
    }

    private fun runAllPresets() {
        if (readPlan() == null) return
        setBusy(true)
        appendOutput("Running all presets (${presets.size} x 300 frames). Keep the phone still…")
        val results = ArrayList<RunStats>()

        fun runIndex(i: Int) {
            if (i >= presets.size) {
                val table = buildString {
                    appendLine("== All presets ==")
                    appendLine(RunStats.TABLE_HEADER)
                    results.forEach { appendLine(it.tableRow()) }
                    appendLine("k override was ignored; automatic k used for every preset.")
                }
                appendOutput(table)
                summary.appendLine(table)
                writeSummary()
                setBusy(false)
                return
            }
            val plan = readPlan(refreshOverride = presets[i], ignoreKOverride = true)
            if (plan == null) { setBusy(false); return }
            applyPlan(plan)
            val label = "preset-%.2fHz-k%d".format(plan.refreshHz, plan.k)
            appendOutput("Preset ${i + 1}/${presets.size}: ${"%.2f".format(plan.refreshHz)} Hz…")
            collect(skip = 20, count = 300) { frames ->
                val stats = Timing.summarize(label, plan, frames)
                runOnUiThread {
                    results += stats
                    appendOutput(stats.report())
                    saveRun(label, stats.report(), frames)
                    runIndex(i + 1)
                }
            }
        }
        runIndex(0)
    }

    private fun runNudge() {
        val plan = applyFromFields() ?: return
        val extraUs = nudgeField.text.toString().trim().toLongOrNull()
        if (extraUs == null || extraUs == 0L || kotlin.math.abs(extraUs) > 20_000) {
            appendOutput("Enter a nudge between -20000 and 20000 µs (not 0).")
            return
        }
        val extraNs = extraUs * 1000
        if (plan.frameDurationNs + extraNs < sessionMinFrameDurationNs) {
            appendOutput("Warning: nudged frame is shorter than the camera minimum; it will probably be clamped.")
        }
        setBusy(true)
        appendOutput("Phase nudge ${"%+d".format(extraUs)} µs…")
        var submittedAt = -1L
        collect(skip = 20, count = 45, onEach = { n ->
            if (n == 15) submittedAt = camera?.submitNudge(extraNs) ?: -1
        }) { frames ->
            val result = Timing.analyzeNudge(frames, extraNs, submittedAt)
            runOnUiThread {
                appendOutput(result.report())
                saveRun("nudge-${"%+d".format(extraUs)}us", result.report(), frames)
                setBusy(false)
            }
        }
    }

    private fun runRecording() {
        val cam = camera ?: return
        val plan = applyFromFields() ?: return
        val label = "%.3fHz-k%d".format(plan.refreshHz, plan.k)
        val target = try { store.createVideo(label) } catch (e: Exception) { null }
        if (target == null) {
            appendOutput("ERROR: could not create a video file in Movies/crt-probe.")
            return
        }
        activeVideo = target
        setBusy(true)
        val hint = orientationHint(cam)
        appendOutput("Recording 10 s to Movies/crt-probe/${target.displayName}…")
        cam.post {
            if (!cam.startRecording(target.pfd.fileDescriptor, hint)) {
                runOnUiThread {
                    store.finishVideo(target, keep = false)
                    activeVideo = null
                    setBusy(false)
                }
                return@post
            }
            val c = Collector(skip = 10, count = Int.MAX_VALUE) { }
            collector = c
            cam.postDelayed(10_000) {
                if (collector === c) collector = null
                cam.stopRecording { ok ->
                    val frames = ArrayList(c.frames)
                    val stats = Timing.summarize("recording-$label", plan, frames)
                    runOnUiThread {
                        if (activeVideo === target) {
                            store.finishVideo(target, keep = ok)
                            activeVideo = null
                        }
                        appendOutput((if (ok) "Saved Movies/crt-probe/${target.displayName}\n" else "Recording failed.\n") +
                            "Frame timing during recording:\n" + stats.report())
                        saveRun("recording-$label", stats.report(), frames)
                        setBusy(false)
                    }
                }
            }
        }
    }

    /**
     * Start a collector on the camera thread, with a watchdog so a stalled
     * camera produces an error instead of a stuck UI.
     */
    private fun collect(skip: Int, count: Int, onEach: ((Int) -> Unit)? = null, onDone: (List<FrameRecord>) -> Unit) {
        val cam = camera ?: run { setBusy(false); return }
        val c = Collector(skip, count, onEach, onDone)
        cam.post { collector = c }
        // At 20 fps, 320 frames take 16 s; allow generous slack.
        cam.postDelayed(((skip + count) * 100L).coerceAtLeast(10_000)) {
            if (!c.finished && collector === c) {
                collector = null
                runOnUiThread {
                    appendOutput("ERROR: timed out waiting for frames (${c.frames.size}/$count collected, " +
                        "${cam.captureFailures} capture failures).")
                    setBusy(false)
                }
            }
        }
    }

    // ---- Output ----

    private fun saveRun(label: String, report: String, frames: List<FrameRecord>) {
        summary.appendLine(report)
        saveText("frames-$label.csv", store.framesCsv(frames), "text/csv")
        writeSummary()
    }

    private fun writeSummary() {
        saveText("summary.txt", fullSummary())
    }

    private fun fullSummary(): String = buildString {
        appendLine("crt-probe ${appVersion} results, session ${store.sessionName}")
        appendLine()
        append(characteristicsText)
        appendLine("Session min frame duration: ${fmtUs(sessionMinFrameDurationNs.toDouble())} µs")
        appendLine()
        append(summary)
    }

    private fun saveText(name: String, content: String, mime: String = "text/plain") {
        store.writeText(name, content, mime)?.let { appendOutput("Save warning ($name): $it") }
    }

    private fun shareSummary() {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "crt-probe results ${store.sessionName}")
            putExtra(Intent.EXTRA_TEXT, fullSummary())
        }
        startActivity(Intent.createChooser(send, "Share summary"))
    }

    private fun appendOutput(text: String) {
        output.append(if (text.endsWith("\n")) text else "$text\n")
        outputScroll.post { outputScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun setBusy(b: Boolean) {
        busy = b
        actionButtons.forEach { it.isEnabled = !b }
    }

    // ---- Slider mapping ----

    /** ISO slider is logarithmic: 0..1000 maps to min..max ISO. */
    private fun progressToIso(p: Int): Int {
        val lo = isoRange.lower.toDouble().coerceAtLeast(1.0)
        val hi = isoRange.upper.toDouble().coerceAtLeast(lo)
        return (lo * (hi / lo).pow(p / 1000.0)).roundToInt().coerceIn(isoRange.lower, isoRange.upper)
    }

    private fun isoToProgress(iso: Int): Int {
        val lo = isoRange.lower.toDouble().coerceAtLeast(1.0)
        val hi = isoRange.upper.toDouble().coerceAtLeast(lo)
        if (hi == lo) return 0
        return (ln(iso / lo) / ln(hi / lo) * 1000).roundToInt().coerceIn(0, 1000)
    }

    /** Focus slider: 0 = infinity, 1000 = closest focus. Units are diopters (1 / metres). */
    private fun progressToFocus(p: Int): Float = minFocusDiopters * p / 1000f

    private fun updateLabels() {
        isoLabel.text = "ISO ${progressToIso(isoBar.progress)}"
        val d = progressToFocus(focusBar.progress)
        focusLabel.text = when {
            minFocusDiopters <= 0f -> "Focus: fixed"
            d <= 0f -> "Focus ∞"
            else -> "Focus %.2f m".format(1f / d)
        }
    }

    // ---- Orientation ----

    /** Rotation the recorder must store so the video plays upright. */
    private fun orientationHint(cam: ProbeCamera): Int {
        val degrees = (display?.rotation ?: Surface.ROTATION_90) * 90
        return (cam.sensorOrientation - degrees + 360) % 360
    }

    /** Rotate/scale the preview for landscape (same approach as Google's Camera2Basic sample). */
    private fun configureTransform(viewW: Int, viewH: Int) {
        if (viewW == 0 || viewH == 0) return
        val bw = 1920f
        val bh = 1080f
        val rotation = display?.rotation ?: Surface.ROTATION_90
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewW.toFloat(), viewH.toFloat())
        val bufferRect = RectF(0f, 0f, bh, bw)
        val cx = viewRect.centerX()
        val cy = viewRect.centerY()
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = max(viewH / bh, viewW / bw)
            matrix.postScale(scale, scale, cx, cy)
            matrix.postRotate(90f * (rotation - 2), cx, cy)
        } else if (rotation == Surface.ROTATION_180) {
            matrix.postRotate(180f, cx, cy)
        }
        texture.setTransform(matrix)
    }

    // ---- UI construction ----

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).roundToInt()

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(Color.LTGRAY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
    }

    private fun field(initial: String, hint: String, type: Int, widthDp: Int) = EditText(this).apply {
        setText(initial)
        this.hint = hint
        inputType = type
        setTextColor(Color.WHITE)
        setHintTextColor(Color.GRAY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        isSingleLine = true
        layoutParams = LinearLayout.LayoutParams(dp(widthDp), ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun button(text: String, action: Boolean = true, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        minHeight = 0
        minimumHeight = 0
        setPadding(dp(8), dp(4), dp(8), dp(4))
        setOnClickListener { onClick() }
        if (action) actionButtons += this
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        views.forEach { addView(it) }
    }

    private fun buildUi(): View {
        val decimal = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        val integer = InputType.TYPE_CLASS_NUMBER
        val signed = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED

        // Left: preview with a live readout on top.
        texture = AspectTextureView(this).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    configureTransform(w, h)
                    if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        startCameraIfReady()
                    }
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = configureTransform(w, h)
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        live = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(6), dp(3), dp(6), dp(3))
            text = "waiting for camera…"
        }
        val previewPane = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(texture, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            addView(live, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        }

        // Right: controls.
        refreshField = field("60.00", "Hz", decimal, 80)
        kField = field("", "auto", integer, 50)
        periodsField = field("1", "1", integer, 40)
        nudgeField = field("500", "µs", signed, 70)

        val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        presets.forEach { hz ->
            presetRow.addView(button("%.2f".format(hz), action = false) {
                refreshField.setText("%.2f".format(hz))
                applyFromFields()
            })
        }

        planText = label("").apply { setTextColor(Color.WHITE) }

        isoLabel = label("ISO")
        isoBar = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(sliderListener())
        }
        focusLabel = label("Focus")
        focusBar = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(sliderListener())
        }
        awbLock = CheckBox(this).apply {
            text = "Lock white balance"
            setTextColor(Color.LTGRAY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnCheckedChangeListener { _, _ -> reapply() }
        }

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            addView(row(label("Refresh "), refreshField, label("  k "), kField, label("  exp periods "), periodsField))
            addView(HorizontalScrollView(this@MainActivity).apply { addView(presetRow) })
            addView(planText)
            addView(isoLabel); addView(isoBar)
            addView(focusLabel); addView(focusBar)
            addView(awbLock)
            addView(row(
                button("Apply") { applyFromFields() },
                button("Run test (300)") { runSingleTest() },
                button("Run all presets") { runAllPresets() },
            ))
            addView(row(
                label("Nudge "), nudgeField, label(" µs "),
                button("Phase nudge") { runNudge() },
                button("Record 10 s") { runRecording() },
            ))
            addView(row(
                button("Share summary", action = false) { shareSummary() },
                button("Camera info", action = false) { appendOutput(characteristicsText) },
                button("Clear", action = false) { output.text = "" },
            ))
        }
        val controlsScroll = ScrollView(this).apply { addView(controls) }

        output = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(0xFFB8F0C8.toInt())
            setTextIsSelectable(true)
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        outputScroll = ScrollView(this).apply {
            setBackgroundColor(0xFF101010.toInt())
            addView(output)
        }

        val rightPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF1E1E1E.toInt())
            addView(controlsScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.1f))
            addView(outputScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.BLACK)
            addView(previewPane, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.35f))
            addView(rightPane, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
    }

    private fun sliderListener() = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
            updateLabels()
            if (fromUser) reapply()
        }
        override fun onStartTrackingTouch(sb: SeekBar) {}
        override fun onStopTrackingTouch(sb: SeekBar) {}
    }

    companion object {
        private const val REQ_CAMERA = 1
    }
}
