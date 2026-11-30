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
import android.view.WindowInsets
import android.view.WindowInsetsController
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
import kotlin.math.roundToLong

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
        enterImmersive()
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

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive()
    }

    /**
     * Hide the status and navigation bars (swipe from an edge to show them
     * briefly). Since Android 15 apps draw behind the system bars by default,
     * which is what made the clock overlap the readout.
     */
    private fun enterImmersive() {
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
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
            stepNext = null
            if (busy) finishRun()
        }
    }

    override fun onFrame(frame: FrameRecord, intervalNs: Long) {
        val c = collector
        if (c != null && c.accept(frame) && collector === c) collector = null
        if (++liveCounter % 8 == 0) {
            val text = (if (camera?.isRecording == true) "● REC   " else "") +
                (if (intervalNs > 0) "%.3f fps".format(1e9 / intervalNs) else "-- fps") +
                "   Δt ${fmtUs(intervalNs.toDouble())} µs\n" +
                "exp ${frame.exposureNs?.let { fmtUs(it.toDouble()) } ?: "?"} µs   " +
                "frame ${frame.frameDurationNs?.let { fmtUs(it.toDouble()) } ?: "?"} µs   " +
                "ISO ${frame.sensitivity ?: "?"}"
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
        currentPlan = plan
        val cal = calibrations[calKey(plan)]
        applyRaw(plan, cal?.pattern ?: listOf(plan.frameDurationNs))
        planText.text = buildString {
            append("${"%.3f".format(plan.refreshHz)} Hz → k=${plan.k}, frame ${fmtUs(plan.frameDurationNs.toDouble())} µs ")
            append("(${"%.3f".format(plan.targetFps)} fps), exposure ${fmtUs(plan.exposureNs.toDouble())} µs")
            if (cal != null) {
                append("\n✓ Calibrated: ${describePattern(cal.pattern)}, measured ")
                append("${fmtUs(cal.measuredMeanNs)} µs (${"%+.1f".format((cal.measuredMeanNs - cal.targetNs) / cal.targetNs * 1e6)} ppm)")
            }
            plan.notes.forEach { append("\n• $it") }
        }
    }

    /** Send exposure from [plan] with an explicit frame-duration request or pattern. */
    private fun applyRaw(plan: TimingPlan, pattern: List<Long>) {
        val cam = camera ?: return
        cam.apply(ManualSettings(
            exposureNs = plan.exposureNs,
            frameDurationNs = pattern.first(),
            iso = progressToIso(isoBar.progress),
            focusDiopters = progressToFocus(focusBar.progress),
            awbLock = awbLock.isChecked,
            frameDurationPatternNs = if (pattern.size > 1) pattern else emptyList(),
        ))
    }

    // ---- Calibration ----

    private data class Calibration(val pattern: List<Long>, val measuredMeanNs: Double, val targetNs: Double)

    /** Calibrations made this session, keyed by refresh rate, k and exposure. */
    private val calibrations = HashMap<String, Calibration>()

    private fun calKey(p: TimingPlan) = "%.4f|%d|%d".format(p.refreshHz, p.k, p.exposureNs)

    private fun describePattern(pattern: List<Long>): String {
        val counts = pattern.groupingBy { it }.eachCount().toSortedMap()
        return counts.entries.joinToString(" + ") { (fd, n) ->
            if (counts.size == 1) "${fmtUs(fd.toDouble())} µs every frame" else "$n× ${fmtUs(fd.toDouble())} µs"
        } + if (counts.size > 1) " per ${pattern.size} frames" else ""
    }

    /** Apply one request, skip 12 frames, then measure the median interval of 60 frames. */
    private fun measureRequest(plan: TimingPlan, requestNs: Long, done: (Double) -> Unit) {
        applyRaw(plan, listOf(requestNs))
        collect(skip = 12, count = 60) { frames ->
            val m = Timing.medianInterval(frames)
            runOnUiThread { if (busy) done(m) }
        }
    }

    /**
     * Find frame-duration requests that make the camera's REAL interval
     * (measured from frame timestamps) equal k x refresh period.
     *
     * 1. Scale the request by target / measured, up to 4 rounds.
     * 2. The camera rounds requests to its own step size, so usually no single
     *    request is exact. Find the two closest requests on either side of the
     *    target (step search, then bisection).
     * 3. Mix them in a repeating 20-frame pattern so the average is exact.
     * 4. Verify with 300 frames and remember the result for this refresh rate.
     *
     * Accuracy is relative to the phone's own clock, which is typically
     * within tens of ppm; the final check against a real CRT is the band.
     */
    private fun runCalibration(next: (() -> Unit)? = null) {
        stepNext = next
        val plan = readPlan() ?: return endStep()
        val kOverridden = kField.text.toString().isNotBlank()
        val minReq = if (kOverridden) 1L else sessionMinFrameDurationNs
        val target = plan.k * plan.periodNs
        val key = calKey(plan)
        calibrations.remove(key)
        currentPlan = plan
        setBusy(true)

        val log = StringBuilder()
        fun say(s: String) { log.appendLine(s); appendOutput(s) }
        say("== Calibrating ${"%.3f".format(plan.refreshHz)} Hz, k=${plan.k} ==")
        say("Target interval ${fmtUs(target)} µs (${"%.4f".format(1e9 / target)} fps)")

        val points = ArrayList<Pair<Long, Double>>()
        var searchStep = 2_000L
        var searchCount = 0
        var refineCount = 0

        fun fail(msg: String) {
            say("Calibration stopped: $msg")
            summary.appendLine(log)
            writeSummary()
            applyPlan(plan)
            endStep()
        }

        fun verify(pattern: List<Long>, expected: Double) {
            say("Pattern: ${describePattern(pattern)} (expected mean ${fmtUs(expected)} µs). Verifying with 300 frames…")
            applyRaw(plan, pattern)
            collect(skip = 20, count = 300) { frames ->
                val stats = Timing.summarize("calibrated-%.3fHz-k%d".format(plan.refreshHz, plan.k), plan, frames)
                runOnUiThread {
                    if (!busy) return@runOnUiThread
                    calibrations[key] = Calibration(pattern, stats.intervalSpanMeanNs, target)
                    say(stats.report())
                    say("Calibration saved for this refresh rate. Apply, Run test, Phase nudge and Record now use it.")
                    summary.appendLine(log)
                    saveText("frames-calibrated-%.3fHz-k%d.csv".format(plan.refreshHz, plan.k), store.framesCsv(frames), "text/csv")
                    writeSummary()
                    applyPlan(plan)
                    endStep()
                }
            }
        }

        fun record(req: Long, m: Double) {
            points += req to m
            say("  request ${fmtUs(req.toDouble())} µs → interval ${fmtUs(m)} µs (${fmtSignedUs(m - target)} µs)")
        }

        fun bracket() {
            // Closest measured interval on each side of the target. Ties (several
            // requests giving the same interval) pick the request nearest the other
            // side, so the bisection keeps narrowing instead of re-measuring.
            val below = points.filter { it.second <= target }
                .maxWithOrNull(compareBy<Pair<Long, Double>> { it.second }.thenBy { it.first })
            val above = points.filter { it.second >= target }
                .minWithOrNull(compareBy<Pair<Long, Double>> { it.second }.thenByDescending { it.first })
            if (below != null && above != null) {
                val lo = minOf(below.first, above.first)
                val hi = maxOf(below.first, above.first)
                val mid = (lo + hi) / 2
                if (refineCount < 6 && hi - lo > 200 && below.second != above.second &&
                    points.none { it.first == mid }) {
                    refineCount++
                    measureRequest(plan, mid) { m ->
                        if (m.isNaN()) fail("no frames measured") else { record(mid, m); bracket() }
                    }
                    return
                }
                val d = Timing.ditherPattern(below.first, below.second, above.first, above.second, target)
                verify(d.pattern, d.expectedMeanNs)
                return
            }
            // Only one side found so far: step from the closest point toward the target.
            if (++searchCount > 10) { fail("could not find requests on both sides of the target."); return }
            val best = points.minByOrNull { kotlin.math.abs(it.second - target) }!!
            val dir = if (best.second < target) 1 else -1
            var probe = best.first + dir * searchStep
            searchStep *= 2
            if (probe < minReq) {
                if (best.first <= minReq) {
                    fail("the target is faster than this camera's shortest frame " +
                        "(${fmtUs(best.second)} µs at its minimum request). Use a larger k, or set k under Advanced to test below the minimum.")
                    return
                }
                probe = minReq
            }
            measureRequest(plan, probe) { m ->
                if (m.isNaN()) fail("no frames measured") else { record(probe, m); bracket() }
            }
        }

        fun iterate(req: Long, round: Int) {
            measureRequest(plan, req) { m ->
                if (m.isNaN()) { fail("no frames measured"); return@measureRequest }
                record(req, m)
                if (kotlin.math.abs(m - target) <= 300.0) { verify(listOf(req), m); return@measureRequest }
                if (round >= 3) { bracket(); return@measureRequest }
                val next = Timing.scaledRequest(req, m, target).coerceAtLeast(minReq)
                if (points.any { it.first == next }) bracket() else iterate(next, round + 1)
            }
        }

        iterate(plan.frameDurationNs.coerceAtLeast(minReq), 0)
    }

    private fun applyFromFields(): TimingPlan? = readPlan()?.also { applyPlan(it) }

    /** Re-send the current timing with new ISO / focus / AWB values. */
    private fun reapply() {
        currentPlan?.let { applyPlan(it) }
    }

    // ---- Tests ----

    private fun runSingleTest(next: (() -> Unit)? = null) {
        stepNext = next
        val plan = applyFromFields() ?: return endStep()
        setBusy(true)
        val label = "%.3fHz-k%d".format(plan.refreshHz, plan.k)
        appendOutput("Running 300-frame test at ${"%.3f".format(plan.refreshHz)} Hz…")
        collect(skip = 20, count = 300) { frames ->
            val stats = Timing.summarize(label, plan, frames)
            runOnUiThread {
                appendOutput(stats.report())
                saveRun(label, stats.report(), frames)
                endStep()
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
                finishRun()
                return
            }
            val plan = readPlan(refreshOverride = presets[i], ignoreKOverride = true)
            if (plan == null) { finishRun(); return }
            applyPlan(plan)
            showProgress("Preset ${i + 1} of ${presets.size}: ${"%.2f".format(plan.refreshHz)} Hz",
                i.toDouble() / presets.size, (i + 1).toDouble() / presets.size, 12_000)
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

    private fun runNudge(next: (() -> Unit)? = null) {
        stepNext = next
        val plan = applyFromFields() ?: return endStep()
        val extraUs = nudgeField.text.toString().trim().toLongOrNull()
        if (extraUs == null || extraUs == 0L || kotlin.math.abs(extraUs) > 20_000) {
            appendOutput("Enter a nudge between -20000 and 20000 µs (not 0).")
            return endStep()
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
                endStep()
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
        showProgress("Recording 10 s", 0.0, 1.0, 11_000)
        cam.post {
            if (!cam.startRecording(target.pfd.fileDescriptor, hint)) {
                runOnUiThread {
                    store.finishVideo(target, keep = false)
                    activeVideo = null
                    finishRun()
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
                        finishRun()
                    }
                }
            }
        }
    }

    // ---- Step chaining and the debug suite ----

    /** What to run when the current test finishes (null = nothing, re-enable buttons). */
    private var stepNext: (() -> Unit)? = null

    private fun endStep() {
        val n = stepNext
        stepNext = null
        if (n != null) n() else finishRun()
    }

    /**
     * Debug testing: the current diagnostic step.
     * High-speed band calibration at the entered refresh rate (default 60.10),
     * including the nudge test and two locked recordings. About 40 seconds.
     */
    private fun runDebugSuite() {
        val hz = refreshField.text.toString().trim().toDoubleOrNull()
        if (hz == null || hz < 40 || hz > 120) refreshField.setText("60.10")
        kField.setText("")
        setBusy(true)
        appendOutput("==== Debug testing: calibrate, then hide the sliver during one continuous recording (about 50 s). Keep the phone still. ====")
        summary.appendLine("==== Debug testing started ====")
        runHsBandSuite(hideMode = true, next = {
            appendOutput("==== Debug testing finished. Pull Download/crt-probe/${store.sessionName}/ and Movies/crt-probe/ ====")
            summary.appendLine("==== Debug testing finished ====")
            writeSummary()
            finishRun()
        })
    }

    // ---- High-speed band calibration (uses the CRT itself as the reference) ----

    /**
     * Brightness profile of the preview across the band. The band edges are
     * horizontal lines on the CRT; if the preview bitmap happens to come back
     * rotated, they show up as vertical lines instead, so both directions are
     * measured and the stronger one is used (and kept for the whole run).
     */
    private fun previewProfile(bmp: android.graphics.Bitmap, axis: Int): Pair<FloatArray, Double> {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        fun lum(c: Int) = 0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)
        return if (axis == 0) {
            // Rows, averaged over the middle 30% of columns.
            val x0 = (w * 0.35).toInt(); val x1 = (w * 0.65).toInt()
            val prof = FloatArray(h) { y -> var s = 0f; var n = 0; var x = x0; while (x < x1) { s += lum(px[y * w + x]); n++; x += 2 }; s / n }
            prof to (prof.maxOrNull()!! - prof.minOrNull()!!).toDouble()
        } else {
            val y0 = (h * 0.35).toInt(); val y1 = (h * 0.65).toInt()
            val prof = FloatArray(w) { x -> var s = 0f; var n = 0; var y = y0; while (y < y1) { s += lum(px[y * w + x]); n++; y += 2 }; s / n }
            prof to (prof.maxOrNull()!! - prof.minOrNull()!!).toDouble()
        }
    }

    /**
     * High-speed band calibration (Debug testing). Uses the CRT itself as the
     * timing reference instead of the phone's clock.
     *  1. Fixed 120 fps high-speed mode, one frame per refresh, exposure half a
     *     refresh so the band edges are sharp. The whole calibration is recorded.
     *  2. Sweep: run deliberately off-speed for 2 s so the band sweeps the whole
     *     screen. Rows that were lit at some point are the screen; the band is then
     *     only searched for inside it, so the static screen border can't be taken
     *     for the band (the bug in 0.8.x).
     *  3. Two-point: drift at f0 and f0 + 20 µs gives the sensitivity and the
     *     zero-drift frame duration. Stops if the band doesn't respond.
     *  4. The camera only offers frame durations in steps (~10 µs on the Fairphone 6):
     *     find settings on both sides of zero drift and mix them in a repeating
     *     20-batch pattern so the average drift is zero.
     *  5. Park: nudge the band's edge to 30% down the screen and hold it for 5 s,
     *     correcting with small nudges.
     *  6. Record 8 s at the sync exposure with the mixed pattern.
     */
    private fun runHsBandSuite(next: (() -> Unit)? = null, hideMode: Boolean = false) {
        stepNext = next
        val cam = camera ?: return endStep()
        val hz = refreshField.text.toString().trim().toDoubleOrNull()
        if (hz == null || hz < 40 || hz > 120) {
            appendOutput("Enter the CRT refresh rate (40-120 Hz) first.")
            return endStep()
        }
        val t = 1e9 / hz
        fun ns(x: Double) = x.roundToLong()
        val iso = progressToIso(isoBar.progress)
        val focus = if (minFocusDiopters > 0f) progressToFocus(focusBar.progress) else null
        fun case(fd: Long, exp: Long) = ProbeCamera.HighSpeedCase("", Range(120, 120), true, exp, fd, iso, focus)
        val half = ns(t / 2)
        val nearFull = ns(t - 300_000)
        val f0 = ns(t)
        val delta = 20_000L
        val hint = orientationHint(cam)
        val ui = android.os.Handler(mainLooper)
        val log = StringBuilder()
        fun say(s: String) { log.appendLine(s); appendOutput(s) }
        fun after(ms: Long, block: () -> Unit) = ui.postDelayed({ if (busy && camera === cam) block() }, ms)
        fun now() = android.os.SystemClock.uptimeMillis()
        var calibVideo: ResultsStore.VideoTarget? = null
        var axis = 0
        var region: IntRange? = null
        var stopped = false
        var pattern: List<Long> = listOf(f0)
        val results = StringBuilder()
        var recStart = 0L
        fun clipTime() = if (recStart > 0) "%5.1f s".format((now() - recStart) / 1000.0) else "  ?  "

        setBusy(true)
        say("== High-speed band calibration at ${"%.3f".format(hz)} Hz (T = ${fmtUs(t)} µs) ==")
        say("Aim at a bright full-screen picture (e.g. a white screen) with the whole CRT screen in view.")
        showProgress("Switching to high-speed mode…", 0.0, 0.05, 1500)

        fun finishReport() {
            if (results.isNotEmpty()) say("Summary:\n$results")
            summary.appendLine(log)
            writeSummary()
            currentPlan?.let { applyPlan(it) }
            endStep()
        }

        fun fail(msg: String) {
            if (stopped) return
            stopped = true
            say("Stopped: $msg")
            cam.post {
                cam.closeHighSpeed { _ ->
                    runOnUiThread {
                        calibVideo?.let { store.finishVideo(it, keep = true) }
                        finishReport()
                    }
                }
            }
        }

        /** Grab the preview every 50 ms for [durationMs]. */
        fun collectBitmaps(durationMs: Long, each: (android.graphics.Bitmap) -> Unit, done: () -> Unit) {
            val start = now()
            val tick = object : Runnable {
                override fun run() {
                    if (!busy || camera !== cam || stopped) return
                    val bmp = texture.getBitmap(640, 360)
                    if (bmp != null) { each(bmp); bmp.recycle() }
                    if (now() - start >= durationMs) done() else ui.postDelayed(this, 50)
                }
            }
            ui.post(tick)
        }

        fun sample(durationMs: Long, done: (List<BandTracker.Sample>) -> Unit) {
            val out = ArrayList<BandTracker.Sample>()
            val start = now()
            var prevF = Double.NaN
            var prevR = Double.NaN
            collectBitmaps(durationMs, { bmp ->
                val e = BandTracker.findEdges(previewProfile(bmp, axis).first, prevF, prevR,
                    region = region, span = 6, smoothRadius = 3)
                prevF = e.falling; prevR = e.rising
                out += BandTracker.Sample(now() - start, e)
            }) { done(out) }
        }

        fun measure(label: String, durationMs: Long, done: (BandTracker.Slope) -> Unit) {
            sample(durationMs) { samples ->
                val s = BandTracker.slope(samples)
                if (s == null) {
                    fail("couldn't follow the band during \"$label\" (${samples.count { it.edges.falling.isFinite() || it.edges.rising.isFinite() }}" +
                        "/${samples.size} samples had an edge).")
                } else {
                    say("  $label: drift %+.2f px/s (%s edge, %d samples, row %.0f)".format(s.pxPerSec, s.edge, s.points, s.meanRow))
                    done(s)
                }
            }
        }

        var currentExp = half
        fun applyPattern(fds: List<Long>, exp: Long, then: () -> Unit) {
            pattern = fds
            currentExp = exp
            cam.post {
                val err = cam.hsRepeatPattern(case(fds[0], exp), fds, awbLock = true)
                runOnUiThread { if (err != null) fail(err) else then() }
            }
        }

        fun setTiming(fd: Long, exp: Long, then: () -> Unit) = applyPattern(listOf(fd), exp, then)

        /** Position of the band edge (rising preferred) from a short sample, or null. */
        fun edgePosition(samples: List<BandTracker.Sample>): Pair<String, Double>? {
            val r = samples.map { it.edges.rising }.filter { it.isFinite() }
            val f = samples.map { it.edges.falling }.filter { it.isFinite() }
            return when {
                r.size >= 4 && r.size >= f.size -> "rising" to r.average()
                f.size >= 4 -> "falling" to f.average()
                else -> null
            }
        }

        fun nudge(perFrameNs: Long, then: (String?) -> Unit) {
            cam.post {
                // Same exposure as the running frames, so the nudged frames look identical.
                val err = cam.hsNudge(case(pattern[0], currentExp), awbLock = true, extraNs = perFrameNs)
                runOnUiThread { then(err) }
            }
        }

        fun recordSync(then: () -> Unit) {
            val v = try { store.createVideo("hs-locked-sync-%.3fHz-exp%dus".format(hz, nearFull / 1000)) } catch (e: Exception) { null }
            if (v == null) { fail("could not create a video file"); return }
            say("Recording 8 s with the mixed pattern at the sync exposure (${fmtUs(nearFull.toDouble())} µs)…")
            showProgress("Recording 8 s sync clip…", 0.80, 0.98, 8500)
            cam.post {
                val err = cam.hsStartRecorder(v.pfd.fileDescriptor, 120, 20_000_000, hint)
                    ?: cam.hsRepeatPattern(case(pattern[0], nearFull), pattern, awbLock = true)
                runOnUiThread {
                    if (err != null) { store.finishVideo(v, keep = false); fail(err) } else after(8000) {
                        cam.post {
                            cam.hsStopRecorder { ok ->
                                runOnUiThread {
                                    store.finishVideo(v, keep = ok)
                                    say(if (ok) "  saved Movies/crt-probe/${v.displayName}" else "  recording failed")
                                    then()
                                }
                            }
                        }
                    }
                }
            }
        }

        fun finishAll() {
            showProgress("Saving results…", 0.98, 1.0, 800)
            cam.post {
                val frames = cam.hsFramesSnapshot()
                cam.closeHighSpeed { err ->
                    runOnUiThread {
                        if (err != null) say("Note: $err")
                        if (frames.isNotEmpty()) saveText("frames-hs-band-calibration.csv", store.framesCsv(frames), "text/csv")
                        say("High-speed band calibration finished.")
                        finishReport()
                    }
                }
            }
        }

        fun stopCalibClip() {
            showProgress("Saving calibration clip…", 0.78, 0.80, 600)
            cam.post {
                cam.hsStopRecorder { ok ->
                    runOnUiThread {
                        calibVideo?.let {
                            store.finishVideo(it, keep = ok)
                            if (ok) say("  saved Movies/crt-probe/${it.displayName}")
                        }
                        calibVideo = null
                        recordSync { finishAll() }
                    }
                }
            }
        }

        /** Keep the edge at [target] for [durationMs], nudging when it strays more than 4 px. */
        fun hold(g: Double, target: Double, durationMs: Long, then: () -> Unit) {
            showProgress("Holding the band in place (5 s)…", 0.66, 0.78, durationMs + 600)
            val start = now()
            var maxErr = 0.0
            var corrections = 0
            fun loop() {
                if (now() - start >= durationMs) {
                    say("  held for ${durationMs / 1000} s: largest error %.1f px, %d correction(s)".format(maxErr, corrections))
                    results.appendLine("  Parking: held within %.1f px for %d s with %d correction(s)".format(maxErr, durationMs / 1000, corrections))
                    then(); return
                }
                sample(500) { s ->
                    val p = edgePosition(s)
                    if (p == null) { say("  hold: lost the band edge"); then(); return@sample }
                    val err = p.second - target
                    maxErr = kotlin.math.max(maxErr, kotlin.math.abs(err))
                    if (kotlin.math.abs(err) > 4.0) {
                        corrections++
                        val shiftUs = BandTracker.parkShiftUs(p.second, target, g, t / 1000.0)
                        nudge((shiftUs * 1000 / 2).roundToLong()) { e ->
                            if (e != null) { say("  nudge failed: $e"); then() } else after(500) { loop() }
                        }
                    } else after(300) { loop() }
                }
            }
            loop()
        }

        /** Nudge the band edge to 30% down the screen. */
        fun park(g: Double, then: () -> Unit) {
            val reg = region!!
            val target = reg.first + 0.3 * (reg.last - reg.first)
            showProgress("Parking the band…", 0.58, 0.66, 4000)
            var tries = 0
            fun step() {
                sample(600) { s ->
                    val p = edgePosition(s)
                    if (p == null) {
                        say("  park: lost the band edge")
                        results.appendLine("  Parking: lost the band edge")
                        then(); return@sample
                    }
                    val err = p.second - target
                    say("  park: ${p.first} edge at %.1f, target %.1f (error %+.1f px)".format(p.second, target, err))
                    if (kotlin.math.abs(err) <= 3.0 || tries >= 4) {
                        results.appendLine("  Parking: reached %+.1f px from target after %d nudge(s)".format(err, tries))
                        hold(g, target, 5000, then)
                    } else {
                        tries++
                        val shiftUs = BandTracker.parkShiftUs(p.second, target, g, t / 1000.0)
                        // A nudge stretches (or shortens) both frames of one 2-frame batch.
                        val perFrame = (shiftUs * 1000 / 2).roundToLong()
                        say("  nudge: %+.0f µs per frame for one batch".format(perFrame / 1000.0))
                        nudge(perFrame) { e -> if (e != null) { say("  nudge failed: $e"); then() } else after(600) { step() } }
                    }
                }
            }
            step()
        }

        // ---- Hide test: keep the sliver in the part of the band's cycle that never
        // shows on screen, without stopping the camera or the recording. ----

        /** Look for the sliver every 50 ms; NaN entries mean "not visible". */
        fun dipSample(durationMs: Long, done: (List<Double>) -> Unit) {
            val out = ArrayList<Double>()
            collectBitmaps(durationMs, { bmp ->
                out += BandTracker.findDip(previewProfile(bmp, axis).first, region!!)
            }) { done(out) }
        }

        fun finishHideTest() {
            showProgress("Saving the recording…", 0.96, 0.98, 800)
            cam.post {
                cam.hsStopRecorder { ok ->
                    runOnUiThread {
                        calibVideo?.let {
                            store.finishVideo(it, keep = ok)
                            if (ok) say("  saved Movies/crt-probe/${it.displayName}")
                        }
                        calibVideo = null
                        finishAll()
                    }
                }
            }
        }

        /**
         * Hold the hidden sliver "blind" for [durationMs]: the sliver can't be seen
         * while it's hidden, so every 5 s apply the correction the measured drift
         * calls for. At 8 s and 12 s send deliberate test nudges (+1 ms then -1 ms
         * per frame) to check that nudges don't show. Check every second that no
         * line is visible on screen.
         */
        fun holdBlind(g: Double, drift: Double, durationMs: Long) {
            showProgress("Holding the sliver hidden (${durationMs / 1000} s)…", 0.70, 0.96, durationMs)
            val start = now()
            var checks = 0
            var visible = 0
            var corrections = 0
            val visibleAt = ArrayList<String>()
            var lastK = 0
            fun loop() {
                val k = ((now() - start) / 1000).toInt()
                if (now() - start >= durationMs) {
                    say("  hold finished: sliver visible in $visible of $checks checks" +
                        (if (visibleAt.isNotEmpty()) " (clip times ${visibleAt.joinToString()})" else "") +
                        "; $corrections drift correction(s)")
                    results.appendLine("  Hidden hold: ${durationMs / 1000} s, sliver visible in $visible of $checks checks, $corrections correction(s), 2 test nudges of +500 µs")
                    finishHideTest(); return
                }
                if (k != lastK) {
                    lastK = k
                    var extraPerFrameUs = 0.0
                    if (k % 5 == 0) {
                        // Feed-forward: undo the drift of the last 5 s. At the sync exposure
                        // frames can only be lengthened (a shorter frame than the exposure is
                        // stretched by the camera), so corrections that would need shorter
                        // frames are skipped; the hidden zone is wide enough for this test.
                        val shiftUs = (-drift * 5.0) / g
                        if (shiftUs > 0) {
                            extraPerFrameUs += shiftUs / 2
                            corrections++
                            say("  ${clipTime()}  drift correction %+.1f µs per frame".format(shiftUs / 2))
                        } else say("  ${clipTime()}  drift correction skipped (would need shorter frames)")
                    }
                    if (k == 8 || k == 12) { extraPerFrameUs += 500.0; say("  ${clipTime()}  test nudge +500 µs per frame") }
                    if (extraPerFrameUs != 0.0) nudge((extraPerFrameUs * 1000).roundToLong()) { e -> if (e != null) say("  nudge failed: $e") }
                }
                dipSample(300) { d ->
                    checks++
                    if (d.count { it.isFinite() } >= 2) { visible++; visibleAt += clipTime().trim() }
                    after(450) { loop() }
                }
            }
            loop()
        }

        fun hideTest(g: Double, drift: Double) {
            val reg = region!!
            val periodPx = kotlin.math.abs(g) * t / 1000.0
            val screenPx = (reg.last - reg.first).toDouble()
            val hiddenPx = periodPx - screenPx
            say("Hide test: switching to the sync exposure (${fmtUs(nearFull.toDouble())} µs) without stopping the camera…")
            say("  band cycle about %.0f px, screen %.0f px → hidden zone about %.0f px".format(periodPx, screenPx, hiddenPx))
            results.appendLine("  Hidden zone: about %.0f px of a %.0f px band cycle (screen %.0f px)".format(hiddenPx, periodPx, screenPx))
            if (hiddenPx < 30) say("  warning: the hidden zone is very narrow")
            // Aim for the middle of the hidden zone (past the bottom of the screen).
            val target = reg.last + hiddenPx / 2
            showProgress("Finding the sliver…", 0.58, 0.64, 1600)
            fun hideFrom(pos: Double, attempt: Int) {
                var shiftUs = BandTracker.parkShiftUs(pos, target, g, t / 1000.0)
                // Only lengthen frames (see holdBlind); going "the long way round" a full
                // refresh period ends at the same place.
                if (shiftUs < 0) shiftUs += t / 1000.0
                say("  ${clipTime()}  sliver at %.0f; nudging %+.0f µs per frame to hide it".format(pos, shiftUs / 2))
                showProgress("Hiding the sliver…", 0.64, 0.70, 1400)
                nudge((shiftUs * 1000 / 2).roundToLong()) { e ->
                    if (e != null) { fail("nudge failed: $e"); return@nudge }
                    after(600) {
                        dipSample(600) { d ->
                            val seen = d.filter { it.isFinite() }
                            when {
                                seen.size <= 1 -> {
                                    say("  ${clipTime()}  sliver hidden")
                                    results.appendLine("  Hiding: hidden after ${attempt + 1} nudge(s)")
                                    holdBlind(g, drift, 20_000)
                                }
                                attempt < 3 -> { say("  still visible at %.0f; trying again".format(seen.average())); hideFrom(seen.average(), attempt + 1) }
                                else -> fail("couldn't hide the sliver after 4 nudges")
                            }
                        }
                    }
                }
            }
            applyPattern(pattern, nearFull) {
                after(700) {
                    dipSample(800) { d ->
                        val seen = d.filter { it.isFinite() }
                        if (seen.size < 4) {
                            say("  ${clipTime()}  no sliver visible at the start (it may already be hidden)")
                            results.appendLine("  Hiding: sliver was not visible at the start")
                            holdBlind(g, drift, 20_000)
                        } else hideFrom(seen.average(), 0)
                    }
                }
            }
        }

        /** Mix two camera steps so the average drift is zero, then verify. */
        fun mix(g: Double, fStar: Double) {
            val offsets = listOf(6_000L, 12_000L, 24_000L)
            fun verify(fds: List<Long>) {
                showProgress("Checking the mixed timing…", 0.50, 0.58, 3600)
                applyPattern(fds, half) {
                    after(500) {
                        measure("final timing", 3000) { s ->
                            val cycle = if (s.pxPerSec != 0.0 && region != null)
                                (region!!.last - region!!.first) / kotlin.math.abs(s.pxPerSec) else Double.POSITIVE_INFINITY
                            val desc = if (fds.toSet().size > 1)
                                "${fds.count { it == fds.maxOrNull() }}/${fds.size} batches at ${fmtUs(fds.maxOrNull()!!.toDouble())} µs, rest at ${fmtUs(fds.minOrNull()!!.toDouble())} µs"
                            else "${fmtUs(fds[0].toDouble())} µs every frame"
                            results.appendLine("  Timing: $desc")
                            results.appendLine("  Remaining drift: %+.2f px/s (band would cross the screen about every %s)".format(s.pxPerSec, fmtSeconds(cycle)))
                            say("  remaining drift %+.2f px/s → about %s per trip across the screen".format(s.pxPerSec, fmtSeconds(cycle)))
                            if (hideMode) hideTest(g, s.pxPerSec) else park(g) { stopCalibClip() }
                        }
                    }
                }
            }
            fun attempt(i: Int) {
                if (i >= offsets.size) { fail("couldn't find camera settings on both sides of zero drift"); return }
                val fA = (fStar - offsets[i]).roundToLong()
                val fB = (fStar + offsets[i]).roundToLong()
                showProgress("Finding the camera's timing steps…", 0.38 + i * 0.04, 0.42 + i * 0.04, 5200)
                setTiming(fA, half) {
                    after(400) {
                        measure("frame ${fmtUs(fA.toDouble())} µs", 2000) { sA ->
                            if (kotlin.math.abs(sA.pxPerSec) < 0.8) {
                                say("  already within 0.8 px/s; no mixing needed")
                                verify(listOf(fA))
                            } else setTiming(fB, half) {
                                after(400) {
                                    measure("frame ${fmtUs(fB.toDouble())} µs", 2000) { sB ->
                                        when {
                                            kotlin.math.abs(sB.pxPerSec) < 0.8 -> verify(listOf(fB))
                                            sA.pxPerSec * sB.pxPerSec > 0 -> { say("  both settings drift the same way; widening"); attempt(i + 1) }
                                            else -> {
                                                val x = BandTracker.ditherFraction(sA.pxPerSec, sB.pxPerSec)
                                                val n = 20
                                                val countB = (x * n).roundToInt()
                                                val fds = BandTracker.spread(countB, n).map { if (it) fB else fA }
                                                val expected = sA.pxPerSec * (n - countB) / n + sB.pxPerSec * countB / n
                                                say("  mixing: $countB of $n batches at ${fmtUs(fB.toDouble())} µs, the rest at ${fmtUs(fA.toDouble())} µs (expected %+.2f px/s)".format(expected))
                                                verify(fds)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            attempt(0)
        }

        fun twoPoint() {
            showProgress("Measuring band drift (1 of 2)…", 0.18, 0.28, 3000)
            setTiming(f0, half) {
                after(400) {
                    measure("frame ${fmtUs(f0.toDouble())} µs", 2500) { s0 ->
                        showProgress("Measuring band drift (2 of 2)…", 0.28, 0.38, 3000)
                        setTiming(f0 + delta, half) {
                            after(400) {
                                measure("frame ${fmtUs((f0 + delta).toDouble())} µs", 2500) { s1 ->
                                    val ds = s1.pxPerSec - s0.pxPerSec
                                    if (kotlin.math.abs(ds) < 8.0) {
                                        fail("the band didn't respond to a 20 µs timing change (%+.1f → %+.1f px/s). Check that the whole CRT screen is in view and bright.".format(s0.pxPerSec, s1.pxPerSec))
                                    } else {
                                        val g = BandTracker.pxPerMicrosecond(s0.pxPerSec, s1.pxPerSec, delta, hz)
                                        val fStar = BandTracker.zeroDriftFrameDuration(f0, s0.pxPerSec, delta, s1.pxPerSec)
                                        if (!fStar.isFinite() || kotlin.math.abs(fStar - f0) > 300_000) {
                                            fail("zero-drift timing came out implausible (${fmtUs(fStar)} µs)")
                                        } else {
                                            say("  sensitivity %.4f px per µs; zero drift at %s µs (%.4f fps by the phone's clock)".format(g, fmtUs(fStar), 1e9 / fStar))
                                            results.appendLine("  Zero drift at ${fmtUs(fStar)} µs per frame (%.4f fps by the phone's clock; entered %.3f Hz)".format(1e9 / fStar, hz))
                                            results.appendLine("  Sensitivity: %.4f px per µs of phase".format(g))
                                            mix(g, fStar)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        /** Run off-speed for 2 s so the band sweeps the screen; the lit rows are the screen. */
        fun sweep() {
            showProgress("Finding the CRT screen…", 0.10, 0.18, 2400)
            setTiming(f0 + 100_000, half) {
                after(300) {
                    var maxR: FloatArray? = null; var minR: FloatArray? = null
                    var maxC: FloatArray? = null; var minC: FloatArray? = null
                    fun upd(acc: FloatArray?, p: FloatArray, hi: Boolean): FloatArray =
                        if (acc == null) p.copyOf() else FloatArray(p.size) { i -> if (hi) kotlin.math.max(acc[i], p[i]) else kotlin.math.min(acc[i], p[i]) }
                    collectBitmaps(2000, { bmp ->
                        val r = previewProfile(bmp, 0).first
                        val c = previewProfile(bmp, 1).first
                        maxR = upd(maxR, r, true); minR = upd(minR, r, false)
                        maxC = upd(maxC, c, true); minC = upd(minC, c, false)
                    }) {
                        val mr = maxR; val nr = minR; val mc = maxC; val nc = minC
                        if (mr == null || nr == null || mc == null || nc == null) { fail("no preview frames"); return@collectBitmaps }
                        // The band runs along rows normally; pick the direction that changed the most.
                        val vR = mr.indices.map { (mr[it] - nr[it]).toDouble() }.average()
                        val vC = mc.indices.map { (mc[it] - nc[it]).toDouble() }.average()
                        axis = if (vR >= vC) 0 else 1
                        val maxP = if (axis == 0) mr else mc
                        region = BandTracker.screenRegion(maxP)
                        if (region == null) {
                            fail("couldn't find the CRT screen during the sweep. The screen should be bright and fill a good part of the preview.")
                        } else {
                            say("  screen found: ${if (axis == 0) "rows" else "columns"} ${region!!.first}-${region!!.last} of ${maxP.size}")
                            twoPoint()
                        }
                    }
                }
            }
        }

        // Start: open the high-speed session and record the whole calibration.
        cam.post {
            collector = null
            cam.openHighSpeed(onReady = {
                runOnUiThread {
                    val v = try { store.createVideo((if (hideMode) "hs-hide-test-%.3fHz" else "hs-calibration-%.3fHz").format(hz)) } catch (e: Exception) { null }
                    if (v == null) { fail("could not create a video file"); return@runOnUiThread }
                    calibVideo = v
                    showProgress("Settling white balance…", 0.05, 0.10, 1800)
                    cam.post {
                        val err = cam.hsStartRecorder(v.pfd.fileDescriptor, 120, if (hideMode) 8_000_000 else 12_000_000, hint)
                            ?: cam.hsRepeat(case(f0, half), awbLock = false)
                        runOnUiThread {
                            if (err != null) { fail(err); return@runOnUiThread }
                            recStart = now()
                            after(1200) { setTiming(f0, half) { after(500) { sweep() } } }
                        }
                    }
                }
            }, onError = { msg -> runOnUiThread { say("Stopped: $msg"); finishReport() } })
        }
    }

    // ---- High-speed experiment ----

    /**
     * Does the camera's 120/240 fps mode accept manual timing? Runs five cases
     * built from the entered refresh rate R (period T) and reports what the
     * frame timestamps show.
     */
    private fun runHighSpeedTest(next: (() -> Unit)? = null) {
        stepNext = next
        val cam = camera ?: return endStep()
        val hz = refreshField.text.toString().trim().toDoubleOrNull()
        if (hz == null || hz < 20 || hz > 300) {
            appendOutput("Enter a refresh rate between 20 and 300 Hz first.")
            return endStep()
        }
        val t = 1e9 / hz
        val iso = progressToIso(isoBar.progress)
        fun r(lo: Int, hi: Int) = Range(lo, hi)
        fun ns(x: Double) = x.roundToLong()
        val cases = listOf(
            ProbeCamera.HighSpeedCase("auto exposure, fixed 120 fps", r(120, 120), false, 0, 0, iso),
            ProbeCamera.HighSpeedCase("manual, frame T/2 (%.3f fps) in [120,120]".format(2 * hz), r(120, 120), true, ns(t / 2), ns(t / 2), iso),
            ProbeCamera.HighSpeedCase("manual, frame T (%.3f fps) in [60,120]".format(hz), r(60, 120), true, ns(t / 2), ns(t), iso),
            ProbeCamera.HighSpeedCase("manual, frame 2T (%.3f fps) in [30,120]".format(hz / 2), r(30, 120), true, ns(t), ns(2 * t), iso),
            ProbeCamera.HighSpeedCase("manual, frame T/4 (%.3f fps) in [240,240]".format(4 * hz), r(240, 240), true, ns(t / 4), ns(t / 4), iso),
        )
        setBusy(true)
        appendOutput("== High-speed test at ${"%.3f".format(hz)} Hz (T = ${fmtUs(t)} µs) ==\n" +
            "Switching the camera to its high-speed mode; the preview may freeze or flicker.")
        cam.post {
            collector = null
            cam.runHighSpeedTests(cases, skip = 30, count = 240,
                onProgress = { msg -> runOnUiThread { appendOutput(msg) } },
                onDone = { results, error ->
                    val report = highSpeedReport(hz, results, error)
                    runOnUiThread {
                        appendOutput(report)
                        summary.appendLine(report)
                        results.forEachIndexed { i, res ->
                            if (res.frames.isNotEmpty()) {
                                saveText("frames-highspeed-case${i + 1}.csv", store.framesCsv(res.frames), "text/csv")
                            }
                        }
                        writeSummary()
                        currentPlan?.let { applyPlan(it) }
                        endStep()
                    }
                })
        }
    }

    private fun highSpeedReport(hz: Double, results: List<ProbeCamera.HighSpeedResult>, error: String?): String = buildString {
        appendLine("== High-speed results (${"%.3f".format(hz)} Hz) ==")
        if (error != null) appendLine("Error: $error")
        results.forEachIndexed { i, res ->
            val c = res.case
            appendLine("Case ${i + 1}: ${c.label}")
            if (res.error != null) appendLine("  error: ${res.error}")
            if (res.frames.size < 2) { appendLine("  no usable frames"); return@forEachIndexed }
            val sorted = res.frames.sortedBy { it.frameNumber }
            val intervals = (1 until sorted.size)
                .filter { sorted[it].frameNumber - sorted[it - 1].frameNumber == 1L }
                .map { (sorted[it].timestampNs - sorted[it - 1].timestampNs).toDouble() }
            val median = Timing.medianInterval(res.frames)
            val span = (sorted.last().timestampNs - sorted.first().timestampNs).toDouble() /
                (sorted.last().frameNumber - sorted.first().frameNumber)
            val mean = intervals.average()
            val std = kotlin.math.sqrt(intervals.sumOf { (it - mean) * (it - mean) } / intervals.size)
            val expMean = res.frames.mapNotNull { it.exposureNs }.average()
            val fdMean = res.frames.mapNotNull { it.frameDurationNs }.average()
            if (c.manual) {
                appendLine("  requested: frame ${fmtUs(c.frameDurationNs.toDouble())} µs, exposure ${fmtUs(c.exposureNs.toDouble())} µs")
            }
            appendLine("  reported:  frame ${fmtUs(fdMean)} µs, exposure ${fmtUs(expMean)} µs")
            appendLine("  measured:  median ${fmtUs(median)} µs, span mean ${fmtUs(span)} µs (%.3f fps), std ${fmtUs(std)} µs".format(1e9 / span))
            val batch = kotlin.math.max(1, (median / fdMean).roundToInt())
            if (batch > 1) appendLine("  note:      one frame report per $batch frames → ${fmtUs(span / batch)} µs per frame (%.3f fps)".format(batch * 1e9 / span))
            appendLine("             min ${fmtUs(intervals.minOrNull() ?: Double.NaN)}  max ${fmtUs(intervals.maxOrNull() ?: Double.NaN)} µs, ${res.frames.size} frames")
            if (c.manual) {
                // 0.5% tolerance covers the ~0.07% clock offset and the camera's rounding.
                val perFrame = span / kotlin.math.max(1, (median / fdMean).roundToInt())
                val fdOk = kotlin.math.abs(perFrame - c.frameDurationNs) / c.frameDurationNs < 0.005
                val expOk = kotlin.math.abs(expMean - c.exposureNs) / c.exposureNs < 0.01
                appendLine("  verdict:   frame timing ${if (fdOk) "FOLLOWED the request" else "did NOT follow the request"}; " +
                    "exposure ${if (expOk) "followed" else "did NOT follow"}")
            }
        }
        appendLine("The preview only receives some frames in this mode; use the recording test for the full picture.")
    }

    /**
     * High-speed RECORDING test: records each case for 5 s with the video
     * stream included, then reports (a) the capture-result timestamps, which
     * now include every sensor frame, and (b) the frame timestamps read back
     * from the saved MP4. Together they show whether the sensor really runs at
     * the requested rate in high-speed mode.
     */
    private fun runHighSpeedRecordingTest(next: (() -> Unit)? = null) {
        stepNext = next
        val cam = camera ?: return endStep()
        val hz = refreshField.text.toString().trim().toDoubleOrNull()
        if (hz == null || hz < 20 || hz > 300) {
            appendOutput("Enter a refresh rate between 20 and 300 Hz first.")
            return endStep()
        }
        val t = 1e9 / hz
        val iso = progressToIso(isoBar.progress)
        fun ns(x: Double) = x.roundToLong()
        // Only the fixed 120 fps mode delivered every frame in earlier tests; the
        // 60-120 and 30-120 modes wrote every other frame empty (green).
        // The camera needs ~235 µs between exposures, so "full" exposure is T - 300 µs.
        val nearFull = ns(t - 300_000)
        val cases = listOf(
            ProbeCamera.HighSpeedCase("%.3f fps, half-period exposure (band visible) in [120,120]".format(hz),
                Range(120, 120), true, ns(t / 2), ns(t), iso),
            ProbeCamera.HighSpeedCase("%.3f fps, exposure T-300µs (sync setting) in [120,120]".format(hz),
                Range(120, 120), true, nearFull, ns(t), iso),
            ProbeCamera.HighSpeedCase("%.3f fps (k=2), exposure T-300µs in [120,120]".format(hz / 2),
                Range(120, 120), true, nearFull, ns(2 * t), iso),
        )
        setBusy(true)
        appendOutput("== High-speed recording test at ${"%.3f".format(hz)} Hz (T = ${fmtUs(t)} µs) ==\n" +
            "Recording ${cases.size} clips of 5 s to Movies/crt-probe/ (fixed 120 fps mode). The preview may stutter.")
        val hint = orientationHint(cam)
        cam.post {
            collector = null
            cam.runHighSpeedRecordingTests(cases, recordMs = 5_000, skip = 30, orientationHint = hint,
                openVideo = { c ->
                    val fps = if (c.manual) "%.3ffps".format(1e9 / c.frameDurationNs) else "auto120"
                    val exp = if (c.manual) "-exp%dus".format(c.exposureNs / 1000) else ""
                    store.createVideo("hs-case${cases.indexOf(c) + 1}-$fps$exp")
                },
                closeVideo = { v, ok -> store.finishVideo(v, ok) },
                onProgress = { msg -> runOnUiThread { appendOutput(msg) } },
                onDone = { recs, error ->
                    // Read the files back on the camera thread (quick), then report.
                    val checks = recs.map { rec -> rec.video?.let { VideoCheck.analyze(this, it.uri) } }
                    val report = highSpeedRecordingReport(hz, recs, checks, error)
                    runOnUiThread {
                        appendOutput(report)
                        summary.appendLine(report)
                        recs.forEachIndexed { i, rec ->
                            if (rec.frames.isNotEmpty()) {
                                saveText("frames-hsrec-case${i + 1}.csv", store.framesCsv(rec.frames), "text/csv")
                            }
                        }
                        writeSummary()
                        currentPlan?.let { applyPlan(it) }
                        endStep()
                    }
                })
        }
    }

    private fun highSpeedRecordingReport(
        hz: Double,
        recs: List<ProbeCamera.HighSpeedRecording>,
        checks: List<VideoCheck.Result?>,
        error: String?,
    ): String = buildString {
        appendLine("== High-speed recording results (${"%.3f".format(hz)} Hz) ==")
        if (error != null) appendLine("Error: $error")
        recs.forEachIndexed { i, rec ->
            val c = rec.case
            appendLine("Case ${i + 1}: ${c.label}")
            if (rec.error != null) appendLine("  error: ${rec.error}")
            if (c.manual) appendLine("  requested: frame ${fmtUs(c.frameDurationNs.toDouble())} µs, exposure ${fmtUs(c.exposureNs.toDouble())} µs")
            if (rec.frames.size >= 2) {
                val sorted = rec.frames.sortedBy { it.frameNumber }
                val median = Timing.medianInterval(rec.frames)
                val span = (sorted.last().timestampNs - sorted.first().timestampNs).toDouble() /
                    (sorted.last().frameNumber - sorted.first().frameNumber)
                val fdMean = rec.frames.mapNotNull { it.frameDurationNs }.average()
                val expMean = rec.frames.mapNotNull { it.exposureNs }.average()
                // In high-speed mode this camera sends one frame report per batch of
                // frames, so consecutive reports are `batch` frames apart.
                val batch = kotlin.math.max(1, (median / fdMean).roundToInt())
                val perFrame = span / batch
                appendLine("  reported:  frame ${fmtUs(fdMean)} µs, exposure ${fmtUs(expMean)} µs")
                appendLine("  reports:   ${rec.frames.size} in 5 s, one per $batch frame(s), ${fmtUs(span)} µs apart")
                appendLine("  sensor:    ${fmtUs(perFrame)} µs per frame (%.3f fps)".format(1e9 / perFrame) +
                    if (c.manual) ", ${"%+.0f".format((perFrame - c.frameDurationNs) / c.frameDurationNs * 1e6)} ppm vs request" else "")
                if (c.manual) {
                    val followed = kotlin.math.abs(perFrame - c.frameDurationNs) / c.frameDurationNs < 0.005
                    appendLine("  verdict:   frame timing ${if (followed) "FOLLOWED" else "did NOT follow"} the request" +
                        "; exposure ${if (kotlin.math.abs(expMean - c.exposureNs) / c.exposureNs < 0.01) "followed" else "did NOT follow"}")
                }
            } else {
                appendLine("  no frame reports")
            }
            val check = checks.getOrNull(i)
            appendLine("  " + (check?.report() ?: if (rec.recorded) "file not checked" else "no file saved"))
            rec.video?.let { if (rec.recorded) appendLine("  saved: Movies/crt-probe/${it.displayName}") }
        }
        appendLine("Note: within each batch the file's frame times are spaced as if at 120 fps, so they alternate")
        appendLine("(e.g. 8.3 / 24.9 ms at 60 fps). The file's AVERAGE interval is the real rate. Filming a CRT")
        appendLine("shows whether the frames themselves are evenly spaced: the band should hold still frame to frame.")
    }

    /**
     * Start a collector on the camera thread, with a watchdog so a stalled
     * camera produces an error instead of a stuck UI.
     */
    private fun collect(skip: Int, count: Int, onEach: ((Int) -> Unit)? = null, onDone: (List<FrameRecord>) -> Unit) {
        val cam = camera ?: run { endStep(); return }
        val c = Collector(skip, count, onEach, onDone)
        cam.post { collector = c }
        // At 20 fps, 320 frames take 16 s; allow generous slack.
        cam.postDelayed(((skip + count) * 100L).coerceAtLeast(10_000)) {
            if (!c.finished && collector === c) {
                collector = null
                runOnUiThread {
                    appendOutput("ERROR: timed out waiting for frames (${c.frames.size}/$count collected, " +
                        "${cam.captureFailures} capture failures).")
                    endStep()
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
        if (busy && runError == null) {
            val first = text.trimStart().lineSequence().first()
            if (first.startsWith("ERROR") || first.startsWith("Stopped") || first.startsWith("Calibration stopped") ||
                first.contains("timed out")) runError = first
        }
        output.append(if (text.endsWith("\n")) text else "$text\n")
        outputScroll.post { outputScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun setBusy(b: Boolean) {
        if (b && !busy) {
            runError = null
            doneBanner.visibility = View.GONE
            showProgress("Running…", 0.0, 0.0, 0)
        }
        if (!b) hideProgress()
        busy = b
        actionButtons.forEach { it.isEnabled = !b }
        statusText.text = if (b) "running…" else ""
        if (b) showTab(results = true)
    }

    // ---- Progress and "done" indicator ----

    /** First error message seen during the current run (null = no errors). */
    private var runError: String? = null
    private val progressHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var progressTicker: Runnable? = null

    /**
     * Show the progress panel. The bar moves smoothly from [from] to [to]
     * (fractions 0..1) over [durationMs]; durationMs = 0 with from == to == 0
     * shows a spinning (indeterminate) bar.
     */
    private fun showProgress(label: String, from: Double, to: Double, durationMs: Long) {
        progressPanel.visibility = View.VISIBLE
        progressLabel.text = label
        progressTicker?.let { progressHandler.removeCallbacks(it) }
        if (durationMs <= 0 && from == 0.0 && to == 0.0) {
            progressBar.isIndeterminate = true
            return
        }
        progressBar.isIndeterminate = false
        val start = android.os.SystemClock.uptimeMillis()
        val tick = object : Runnable {
            override fun run() {
                val f = if (durationMs <= 0) 1.0 else ((android.os.SystemClock.uptimeMillis() - start).toDouble() / durationMs).coerceIn(0.0, 1.0)
                progressBar.progress = ((from + (to - from) * f) * 1000).roundToInt()
                if (f < 1.0) progressHandler.postDelayed(this, 100)
            }
        }
        progressTicker = tick
        tick.run()
    }

    private fun hideProgress() {
        progressTicker?.let { progressHandler.removeCallbacks(it) }
        progressTicker = null
        progressPanel.visibility = View.GONE
    }

    /** End of a run: re-enable buttons, show a large Done / Stopped banner, beep. */
    private fun finishRun() {
        val err = runError
        setBusy(false)
        showTab(results = true)
        if (err == null) {
            doneBanner.text = "✓  Done\nResults saved to Download/crt-probe/${store.sessionName}/\nTap to dismiss"
            doneBanner.setBackgroundColor(0xE0207A3C.toInt())
        } else {
            doneBanner.text = "✗  Stopped\n${err.take(160)}\nTap to dismiss"
            doneBanner.setBackgroundColor(0xE0A12A2A.toInt())
        }
        doneBanner.visibility = View.VISIBLE
        statusText.text = if (err == null) "done ✓" else "stopped ✗"
        try {
            val tone = android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 80)
            tone.startTone(if (err == null) android.media.ToneGenerator.TONE_PROP_ACK else android.media.ToneGenerator.TONE_PROP_NACK, 400)
            progressHandler.postDelayed({ tone.release() }, 800)
        } catch (_: Exception) {}
    }

    private fun showTab(results: Boolean) {
        controlsScroll.visibility = if (results) View.GONE else View.VISIBLE
        outputScroll.visibility = if (results) View.VISIBLE else View.GONE
        controlsTab.isSelected = !results
        resultsTab.isSelected = results
        controlsTab.alpha = if (results) 0.55f else 1f
        resultsTab.alpha = if (results) 1f else 0.55f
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

    private fun label(text: String, sizeSp: Float = 11f) = TextView(this).apply {
        this.text = text
        setTextColor(Color.LTGRAY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    }

    private fun sectionTitle(text: String) = label(text.uppercase(), 10f).apply {
        setTextColor(0xFF8FB8A0.toInt())
        letterSpacing = 0.08f
        setPadding(0, dp(8), 0, dp(2))
    }

    private fun field(initial: String, hint: String, type: Int, widthDp: Int) = EditText(this).apply {
        setText(initial)
        this.hint = hint
        inputType = type
        setTextColor(Color.WHITE)
        setHintTextColor(Color.GRAY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        isSingleLine = true
        setPadding(dp(4), dp(2), dp(4), dp(4))
        layoutParams = LinearLayout.LayoutParams(dp(widthDp), ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun button(text: String, action: Boolean = true, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(10), dp(6), dp(10), dp(6))
        setOnClickListener { onClick() }
        if (action) actionButtons += this
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        views.forEach { addView(it) }
    }

    /** A row of buttons that share the width equally. */
    private fun buttonRow(vararg buttons: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        buttons.forEach {
            addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4)
            })
        }
    }

    /** Label on the left, slider filling the rest of the row. */
    private fun sliderRow(lbl: TextView, bar: SeekBar) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(lbl, LinearLayout.LayoutParams(dp(92), ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(bar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    private lateinit var controlsScroll: ScrollView
    private lateinit var progressPanel: LinearLayout
    private lateinit var progressLabel: TextView
    private lateinit var progressBar: android.widget.ProgressBar
    private lateinit var doneBanner: TextView
    private lateinit var controlsTab: Button
    private lateinit var resultsTab: Button
    private lateinit var statusText: TextView

    private fun buildUi(): View {
        val decimal = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        val integer = InputType.TYPE_CLASS_NUMBER
        val signed = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED

        // Left: preview, with a small live readout along the bottom edge.
        texture = AspectTextureView(this).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    configureTransform(w, h)
                    if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        startCameraIfReady()
                    }
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    // The view just reset the buffer to its own size; put the camera size back.
                    camera?.pinPreviewBufferSize()
                    configureTransform(w, h)
                }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        live = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xAA000000.toInt())
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setPadding(dp(6), dp(3), dp(6), dp(3))
            text = "waiting for camera…"
        }
        progressLabel = label("", 12f).apply { setTextColor(Color.WHITE) }
        progressBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
        }
        progressPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xCC000000.toInt())
            setPadding(dp(12), dp(6), dp(12), dp(6))
            addView(progressLabel)
            addView(progressBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            visibility = View.GONE
        }
        doneBanner = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(14), dp(20), dp(14))
            visibility = View.GONE
            setOnClickListener { visibility = View.GONE }
        }
        val previewPane = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(texture, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            addView(live, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
            addView(progressPanel, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
            addView(doneBanner, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }

        // Right: tab bar, then either the controls or the results.
        controlsTab = button("Controls", action = false) { showTab(results = false) }
        resultsTab = button("Results", action = false) { showTab(results = true) }
        statusText = label("").apply {
            setTextColor(0xFFFFD27A.toInt())
            gravity = Gravity.END
        }
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(8), dp(2))
            addView(controlsTab)
            addView(resultsTab)
            addView(statusText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }

        refreshField = field("60.00", "Hz", decimal, 76)
        kField = field("", "auto", integer, 52)
        periodsField = field("1", "1", integer, 40)
        nudgeField = field("500", "µs", signed, 64)

        val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        presets.forEach { hz ->
            presetRow.addView(button("%.2f".format(hz), action = false) {
                refreshField.setText("%.2f".format(hz))
                applyFromFields()
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            })
        }

        planText = label("", 11f).apply { setTextColor(Color.WHITE) }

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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setOnCheckedChangeListener { _, _ -> reapply() }
        }

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(10), dp(8))

            addView(sectionTitle("CRT refresh"))
            addView(row(refreshField, label(" Hz  "), button("Apply") { applyFromFields() }))
            addView(HorizontalScrollView(this@MainActivity).apply {
                isHorizontalScrollBarEnabled = false
                addView(presetRow)
            })
            addView(planText)

            addView(sectionTitle("Image"))
            addView(sliderRow(isoLabel, isoBar))
            addView(sliderRow(focusLabel, focusBar))
            addView(awbLock)

            addView(sectionTitle("Tests"))
            addView(buttonRow(button("Debug testing (runs all checks)") { runDebugSuite() }))
            addView(buttonRow(
                button("Run test (300)") { runSingleTest() },
                button("Run all presets") { runAllPresets() },
            ))
            addView(buttonRow(button("Calibrate lock") { runCalibration() }))
            addView(row(label("Nudge "), nudgeField, label(" µs  "), button("Phase nudge") { runNudge() }))
            addView(buttonRow(button("Record 10 s") { runRecording() }))

            addView(sectionTitle("Advanced"))
            addView(row(label("k "), kField, label("   exposure periods "), periodsField))
            addView(buttonRow(button("High-speed test (preview)") { runHighSpeedTest() }))
            addView(buttonRow(button("High-speed recording test") { runHighSpeedRecordingTest() }))
            addView(buttonRow(button("High-speed band calibration") { runHsBandSuite() }))

            addView(sectionTitle("Output"))
            addView(buttonRow(
                button("Share summary", action = false) { shareSummary() },
                button("Camera info", action = false) { appendOutput(characteristicsText); showTab(results = true) },
                button("Clear", action = false) { output.text = "" },
            ))
        }
        controlsScroll = ScrollView(this).apply { addView(controls) }

        output = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            setTextColor(0xFFB8F0C8.toInt())
            setTextIsSelectable(true)
            setPadding(dp(10), dp(4), dp(10), dp(8))
        }
        outputScroll = ScrollView(this).apply {
            setBackgroundColor(0xFF101010.toInt())
            addView(output)
        }

        val content = FrameLayout(this).apply {
            addView(controlsScroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(outputScroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        val rightPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF1E1E1E.toInt())
            addView(tabBar)
            addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.BLACK)
            addView(previewPane, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.45f))
            addView(rightPane, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            // Keep content clear of the camera cutout and any system bar that is showing.
            setOnApplyWindowInsetsListener { v, insets ->
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(i.left, i.top, i.right, i.bottom)
                insets
            }
        }
        showTab(results = false)
        return root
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
