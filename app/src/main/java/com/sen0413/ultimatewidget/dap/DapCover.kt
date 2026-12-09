package com.sen0413.ultimatewidget.dap

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Cover pictures for the DAP. The player has no JPEG decoder, so the phone downloads the
 * thumbnail, crops it to a square and sends it as raw pixels: 120 x 120, RGB565, little-endian
 * (28,800 bytes). Made on first request and kept next to the MP3 files.
 */
object DapCover {
    private const val TAG = "DapCover"
    const val SIZE = 120
    const val BYTES = SIZE * SIZE * 2

    fun fileFor(context: Context, videoId: String): File = File(Mp3Fetcher.libraryDir(context), "$videoId.cov")

    /** The cover file, made now if it is missing. Null when the song has no picture or it cannot be fetched. */
    fun ensure(context: Context, videoId: String): File? {
        val file = fileFor(context, videoId)
        if (file.exists() && file.length() == BYTES.toLong()) return file
        val url = DapSource.thumbnail(videoId) ?: return null
        return try {
            val bytes = download(url) ?: return null
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val pixels = toRgb565(squareThumb(bitmap))
            val tmp = File(file.parentFile, "$videoId.cov.tmp")
            tmp.writeBytes(pixels)
            file.delete()
            if (tmp.renameTo(file)) file else null
        } catch (e: Exception) {
            Log.w(TAG, "cover for $videoId failed: ${e.message}")
            null
        }
    }

    private fun download(url: String): ByteArray? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 8000
        return try {
            if (c.responseCode != 200) null else c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    /** Centre crop to a square, then scale to SIZE x SIZE. */
    private fun squareThumb(src: Bitmap): Bitmap {
        val side = minOf(src.width, src.height)
        val x = (src.width - side) / 2
        val y = (src.height - side) / 2
        val square = Bitmap.createBitmap(src, x, y, side, side)
        return Bitmap.createScaledBitmap(square, SIZE, SIZE, true)
    }

    private fun toRgb565(bitmap: Bitmap): ByteArray {
        val px = IntArray(SIZE * SIZE)
        bitmap.getPixels(px, 0, SIZE, 0, 0, SIZE, SIZE)
        val out = ByteArray(BYTES)
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val v = ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }
}
