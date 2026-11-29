package io.github.davidleemartins.crtprobe

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Saves results in two places:
 *  1. The app's own external files folder:
 *       /sdcard/Android/data/io.github.davidleemartins.crtprobe/files/results/<session>/
 *  2. A copy in the public Downloads folder (via MediaStore, no permission needed):
 *       /sdcard/Download/crt-probe/<session>/
 * Videos go to /sdcard/Movies/crt-probe/.
 *
 * A "session" is one launch of the app.
 */
class ResultsStore(private val context: Context) {

    val sessionName: String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    val appDir: File = File(context.getExternalFilesDir(null), "results/$sessionName").apply { mkdirs() }
    val downloadsPath = "${Environment.DIRECTORY_DOWNLOADS}/crt-probe/$sessionName"

    private val downloadUris = HashMap<String, Uri>()

    /** Write (or overwrite) a text file in both locations. Returns an error message or null. */
    fun writeText(name: String, content: String, mime: String = "text/plain"): String? {
        var error: String? = null
        try {
            File(appDir, name).writeText(content)
        } catch (e: Exception) {
            error = "app folder: ${e.message}"
        }
        try {
            val uri = downloadUris[name] ?: run {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, downloadsPath)
                }
                context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?.also { downloadUris[name] = it }
            }
            if (uri != null) {
                context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(content.toByteArray()) }
            } else {
                error = (error?.let { "$it; " } ?: "") + "Downloads: insert failed"
            }
        } catch (e: Exception) {
            error = (error?.let { "$it; " } ?: "") + "Downloads: ${e.message}"
        }
        return error
    }

    fun framesCsv(frames: List<FrameRecord>): String = buildString {
        appendLine("frame_number,timestamp_ns,interval_ns,exposure_ns,frame_duration_ns,iso,rolling_shutter_skew_ns,tag")
        var prev: FrameRecord? = null
        for (f in frames.sortedBy { it.frameNumber }) {
            val interval = prev?.let { if (f.frameNumber - it.frameNumber == 1L) f.timestampNs - it.timestampNs else null }
            appendLine(listOf(
                f.frameNumber, f.timestampNs, interval ?: "", f.exposureNs ?: "", f.frameDurationNs ?: "",
                f.sensitivity ?: "", f.rollingShutterSkewNs ?: "", f.tag ?: "",
            ).joinToString(","))
            prev = f
        }
    }

    class VideoTarget(val uri: Uri, val pfd: ParcelFileDescriptor, val displayName: String)

    /** Create a pending video entry in Movies/crt-probe. */
    fun createVideo(label: String): VideoTarget? {
        val name = "crt-probe-$sessionName-$label.mp4"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/crt-probe")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        val pfd = context.contentResolver.openFileDescriptor(uri, "rw") ?: return null
        return VideoTarget(uri, pfd, name)
    }

    fun finishVideo(t: VideoTarget, keep: Boolean) {
        try { t.pfd.close() } catch (_: Exception) {}
        if (keep) {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            context.contentResolver.update(t.uri, values, null, null)
        } else {
            context.contentResolver.delete(t.uri, null, null)
        }
    }
}
