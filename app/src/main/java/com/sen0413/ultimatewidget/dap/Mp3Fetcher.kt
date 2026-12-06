package com.sen0413.ultimatewidget.dap

import android.content.Context
import android.media.MediaMetadataRetriever
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Downloads a YouTube video as an MP3 file with yt-dlp, which runs inside the app (the
 * youtubedl-android library bundles Python, yt-dlp and ffmpeg). The player in the DAP decodes
 * MP3 only, so every file is converted to 44.1 kHz stereo MP3 (VBR, about 190 kbps).
 *
 * This is outside YouTube's terms of service; the project is a course prototype.
 */
object Mp3Fetcher {
    private const val TAG = "Mp3Fetcher"
    private val lock = Any()
    @Volatile private var initialized = false

    /** Null when the downloader is ready, otherwise the reason it is not. */
    fun ensureReady(context: Context): String? = synchronized(lock) {
        if (initialized) return null
        try {
            YoutubeDL.getInstance().init(context.applicationContext)
            FFmpeg.getInstance().init(context.applicationContext)
            initialized = true
            null
        } catch (t: Throwable) {
            Log.w(TAG, "init failed", t)
            t.message ?: t.javaClass.simpleName
        }
    }

    /** The folder of finished MP3 files, named by video id. */
    fun libraryDir(context: Context): File = File(context.filesDir, "dap").also { it.mkdirs() }

    fun fileFor(context: Context, videoId: String): File = File(libraryDir(context), "$videoId.mp3")

    /** Length of an MP3 in seconds, or 0 when it cannot be read. */
    fun durationSec(file: File): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.path)
            val ms = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            DapMatch.toSeconds(ms)
        } catch (t: Throwable) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Downloads [videoId] into the library. Returns null on success, otherwise a short reason.
     * [onProgress] receives 0..100 while downloading.
     */
    suspend fun download(context: Context, videoId: String, onProgress: (Int) -> Unit): String? = withContext(Dispatchers.IO) {
        ensureReady(context)?.let { return@withContext "downloader is not ready: $it" }
        val final = fileFor(context, videoId)
        val work = File(libraryDir(context), "tmp").also { it.mkdirs() }
        val attempts = listOf(emptyList<String>(), listOf("--extractor-args", "youtube:player_client=android_vr"))
        var last = "unknown error"
        for (extra in attempts) {
            clean(work, videoId)
            val request = com.yausername.youtubedl_android.YoutubeDLRequest("https://www.youtube.com/watch?v=$videoId")
            request.addOption("-x")
            request.addOption("--audio-format", "mp3")
            request.addOption("--audio-quality", "2")
            request.addOption("--postprocessor-args", "ffmpeg:-ar 44100 -ac 2")
            request.addOption("--no-playlist")
            request.addOption("--no-mtime")
            request.addOption("-o", File(work, "$videoId.%(ext)s").absolutePath)
            extra.chunked(2).forEach { request.addOption(it[0], it[1]) }
            try {
                YoutubeDL.getInstance().execute(request, videoId) { progress, _, _ -> onProgress(progress.toInt().coerceIn(0, 100)) }
                val made = File(work, "$videoId.mp3")
                if (made.exists() && made.length() > 10_000) {
                    final.delete()
                    if (made.renameTo(final)) {
                        clean(work, videoId)
                        return@withContext null
                    }
                    last = "could not store the file"
                } else {
                    last = "no audio file was produced"
                }
            } catch (t: Throwable) {
                last = t.message?.lines()?.lastOrNull { it.isNotBlank() }?.take(200) ?: t.javaClass.simpleName
                Log.w(TAG, "download failed: $last")
            }
        }
        clean(work, videoId)
        last
    }

    /** Stops a running download (the app's Stop button). */
    fun cancel(videoId: String) {
        runCatching { YoutubeDL.getInstance().destroyProcessById(videoId) }
    }

    private fun clean(dir: File, videoId: String) {
        dir.listFiles { f -> f.name.startsWith(videoId) }?.forEach { it.delete() }
    }

    /** Updates yt-dlp itself (YouTube changes often, so the bundled copy goes stale). */
    suspend fun updateDownloader(context: Context): String = withContext(Dispatchers.IO) {
        ensureReady(context)?.let { return@withContext "downloader is not ready: $it" }
        try {
            val status = YoutubeDL.getInstance().updateYoutubeDL(context.applicationContext, YoutubeDL.UpdateChannel.NIGHTLY)
            status?.name ?: "done"
        } catch (t: Throwable) {
            t.message ?: t.javaClass.simpleName
        }
    }
}
