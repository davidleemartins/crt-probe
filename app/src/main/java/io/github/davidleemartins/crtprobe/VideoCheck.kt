package io.github.davidleemartins.crtprobe

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri

/**
 * Reads a saved MP4 back and measures the frame timestamps actually stored in
 * it. This is independent of the camera's own reporting: it shows how many
 * frames reached the file and how far apart they are.
 */
object VideoCheck {

    data class Result(
        val frames: Int,
        val durationUs: Long,
        val medianIntervalUs: Double,
        val meanIntervalUs: Double,
        val minIntervalUs: Long,
        val maxIntervalUs: Long,
        val containerFps: Int?,
        /** Most common spacings between stored frame times (rounded to 10 µs), with counts. */
        val commonIntervals: List<Pair<Long, Int>>,
        val error: String?,
    ) {
        fun report(): String = buildString {
            if (error != null) { append("video check failed: $error"); return@buildString }
            append("file: $frames frames over %.2f s, average interval %.1f µs (%.3f fps)".format(
                durationUs / 1e6, meanIntervalUs, 1e6 / meanIntervalUs))
            if (containerFps != null) append(", container says $containerFps fps")
            append("\n        frame-time spacing: ")
            append(commonIntervals.joinToString(", ") { (us, n) -> "$us µs ×$n" })
        }
    }

    fun analyze(context: Context, uri: Uri): Result {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(context, uri, null)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    track = i; format = f; break
                }
            }
            if (track < 0) return empty("no video track")
            ex.selectTrack(track)
            val times = ArrayList<Long>()
            while (true) {
                val t = ex.sampleTime
                if (t < 0) break
                times += t
                if (!ex.advance()) break
            }
            // Samples come in decode order; sort to presentation order.
            times.sort()
            if (times.size < 2) return empty("only ${times.size} frames in file")
            val intervals = (1 until times.size).map { times[it] - times[it - 1] }
            val sortedI = intervals.sorted()
            val median = if (sortedI.size % 2 == 1) sortedI[sortedI.size / 2].toDouble()
            else (sortedI[sortedI.size / 2 - 1] + sortedI[sortedI.size / 2]) / 2.0
            val fps = if (format?.containsKey(MediaFormat.KEY_FRAME_RATE) == true)
                try { format.getInteger(MediaFormat.KEY_FRAME_RATE) } catch (e: Exception) { null } else null
            return Result(
                frames = times.size,
                durationUs = times.last() - times.first(),
                medianIntervalUs = median,
                meanIntervalUs = intervals.average(),
                minIntervalUs = sortedI.first(),
                maxIntervalUs = sortedI.last(),
                containerFps = fps,
                commonIntervals = intervals.groupingBy { (it + 5) / 10 * 10 }.eachCount()
                    .entries.sortedByDescending { it.value }.take(3).map { it.key to it.value },
                error = null,
            )
        } catch (e: Exception) {
            return empty("${e.javaClass.simpleName}: ${e.message}")
        } finally {
            ex.release()
        }
    }

    private fun empty(msg: String) = Result(0, 0, Double.NaN, Double.NaN, 0, 0, null, emptyList(), msg)
}
