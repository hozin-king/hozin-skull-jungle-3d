package com.hozinking.skulljungle

import android.content.ContentValues
import android.content.Context
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Surface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records the 12 s loop to an MP4 via MediaRecorder. The video surface is
 * handed to [JungleRenderer], which blits the FBO texture into it — the
 * recorder itself never touches GL.
 *
 * Output: Movies/SkullJungle3D on Android 10+ (MediaStore, no permission
 * needed), otherwise the app's external Movies dir.
 */
class VideoRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var outputUri: Uri? = null
    private var outputFile: File? = null
    private var pfd: android.os.ParcelFileDescriptor? = null

    /** Human-readable file name, e.g. "skull-jungle-20261130-231500.mp4". */
    val fileName: String =
        "skull-jungle-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".mp4"

    /** Configure the recorder and return its input surface. Throws on failure. */
    fun prepare(): Surface {
        val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
        recorder = rec
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        rec.setVideoEncodingBitRate(8_000_000)
        rec.setVideoFrameRate(JungleRenderer.REC_FPS)
        rec.setVideoSize(JungleRenderer.REC_WIDTH, JungleRenderer.REC_HEIGHT)
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/SkullJungle3D")
            }
            val uri = context.contentResolver.insert(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
            ) ?: throw IllegalStateException("gagal membuat entri MediaStore")
            outputUri = uri
            val fd = context.contentResolver.openFileDescriptor(uri, "w")
                ?: throw IllegalStateException("gagal membuka file output")
            pfd = fd
            rec.setOutputFile(fd.fileDescriptor)
        } else {
            @Suppress("DEPRECATION")
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)!!
            val file = File(dir, fileName)
            outputFile = file
            rec.setOutputFile(file.absolutePath)
        }
        rec.prepare()
        return rec.surface
    }

    /** Stop and finalise. Returns a short location label, or null if nothing usable was written. */
    fun stop(): String? {
        val rec = recorder ?: return null
        recorder = null
        return try {
            rec.stop()
            rec.release()
            pfd?.close()
            pfd = null
            if (Build.VERSION.SDK_INT >= 29) "Movies/SkullJungle3D/$fileName" else outputFile?.absolutePath
        } catch (e: Exception) {
            try { rec.release() } catch (ignored: Exception) { }
            try { pfd?.close() } catch (ignored: Exception) { }
            pfd = null
            discardOutput()
            null
        }
    }

    /** Give up without finalising: release the recorder and delete the partial file. */
    fun discard() {
        val rec = recorder ?: return
        recorder = null
        try { rec.release() } catch (ignored: Exception) { }
        try { pfd?.close() } catch (ignored: Exception) { }
        pfd = null
        discardOutput()
    }

    private fun discardOutput() {
        outputUri?.let { context.contentResolver.delete(it, null, null) }
        outputUri = null
        outputFile?.delete()
        outputFile = null
    }
}
