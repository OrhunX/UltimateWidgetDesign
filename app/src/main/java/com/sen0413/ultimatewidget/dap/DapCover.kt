package com.sen0413.ultimatewidget.dap

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.Log
import com.sen0413.ultimatewidget.data.Playlist
import com.sen0413.ultimatewidget.ui.kit.Ink
import com.sen0413.ultimatewidget.ui.views.PlaylistCover
import kotlinx.coroutines.runBlocking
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

    /**
     * A playlist's cover drawn the way the app shows it: the user's photo, else the emoji on the
     * playlist color, else a 2x2 collage of the first four songs' covers. Null if drawing fails.
     */
    fun playlist(context: Context, playlist: Playlist): ByteArray? = try {
        toRgb565(drawPlaylist(context, playlist))
    } catch (e: Exception) {
        Log.w(TAG, "playlist cover failed: ${e.message}")
        null
    }

    /** True when the user gave the playlist a cover of its own: a photo or an emoji. */
    fun hasOwnCover(playlist: Playlist): Boolean = playlist.coverPath != null || playlist.emoji.isNotEmpty()

    /** The playlist's own cover as a picture, for the DAP look; null when it has none. */
    fun ownCover(context: Context, playlist: Playlist): Bitmap? =
        if (hasOwnCover(playlist)) runCatching { drawPlaylist(context, playlist) }.getOrNull() else null

    private fun drawPlaylist(context: Context, playlist: Playlist): Bitmap {
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val full = RectF(0f, 0f, SIZE.toFloat(), SIZE.toFloat())
        val photo = playlist.coverPath?.let { BitmapFactory.decodeFile(it) }
        val entries = playlist.entries.take(4)
        when {
            photo != null -> drawCropped(canvas, photo, full)
            playlist.emoji.isNotEmpty() || entries.isEmpty() -> {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                paint.color = if (playlist.color != 0) playlist.color else Ink.VIOLET
                canvas.drawRect(full, paint)
                paint.color = 0x28FFFFFF
                canvas.drawCircle(SIZE * 0.85f, SIZE * 0.15f, SIZE * 0.45f, paint)
                val text = Paint(Paint.ANTI_ALIAS_FLAG)
                text.textAlign = Paint.Align.CENTER
                text.color = 0xFFFFFFFF.toInt()
                text.textSize = SIZE * (if (playlist.emoji.isEmpty()) 0.42f else 0.5f)
                val y = SIZE / 2f - (text.descent() + text.ascent()) / 2f
                canvas.drawText(playlist.emoji.ifEmpty { "\u266A" }, SIZE / 2f, y, text)
            }
            else -> {
                val tiles = entries.map { runBlocking { PlaylistCover.artFor(context, it) } }
                if (tiles.size < 4) {
                    drawCropped(canvas, tiles.first(), full)
                } else {
                    val half = SIZE / 2f
                    tiles.forEachIndexed { i, tile ->
                        val x = (i % 2) * half
                        val y = (i / 2) * half
                        drawCropped(canvas, tile, RectF(x, y, x + half, y + half))
                    }
                }
            }
        }
        return bitmap
    }

    /** The sharper copy of a song's cover kept for the app's own player (offline mode). */
    private fun appFileFor(context: Context, videoId: String): File = File(Mp3Fetcher.libraryDir(context), "$videoId.jpg")

    /**
     * The cover for a sent song when the app itself plays its MP3 (the files carry no art):
     * the kept large copy, else downloaded once now (when online) and kept, else the player's
     * small cover, else null. Runs on a background thread.
     */
    fun appArt(context: Context, mp3: File): Bitmap? {
        val videoId = mp3.name.removeSuffix(".mp3")
        if (mp3.parentFile != Mp3Fetcher.libraryDir(context) || !DapSource.isValid(videoId)) return null
        val big = appFileFor(context, videoId)
        if (big.isFile) BitmapFactory.decodeFile(big.path)?.let { return it }
        try {
            if (online(context)) DapSource.thumbnail(videoId)?.replace("/mqdefault.jpg", "/hqdefault.jpg")?.let { download(it) }?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.let { src ->
                val side = minOf(src.width, src.height)
                val square = Bitmap.createBitmap(src, (src.width - side) / 2, (src.height - side) / 2, side, side)
                val scaled = if (side > APP_SIZE) Bitmap.createScaledBitmap(square, APP_SIZE, APP_SIZE, true) else square
                val tmp = File(big.parentFile, "$videoId.jpg.tmp")
                tmp.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                if (!tmp.renameTo(big)) tmp.delete()
                return scaled
            }
        } catch (e: Exception) {
            Log.i(TAG, "no large cover for $videoId now: ${e.message}")
        }
        return fromRgb565(fileFor(context, videoId))
    }

    private fun online(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /** The player's small cover file back as a picture. */
    private fun fromRgb565(file: File): Bitmap? {
        if (!file.isFile || file.length() != BYTES.toLong()) return null
        val b = file.readBytes()
        val px = IntArray(SIZE * SIZE)
        for (i in px.indices) {
            val v = (b[2 * i].toInt() and 0xFF) or ((b[2 * i + 1].toInt() and 0xFF) shl 8)
            val r = (v shr 11) and 0x1F
            val g = (v shr 5) and 0x3F
            val bl = v and 0x1F
            px[i] = (0xFF shl 24) or (((r shl 3) or (r shr 2)) shl 16) or (((g shl 2) or (g shr 4)) shl 8) or ((bl shl 3) or (bl shr 2))
        }
        return Bitmap.createBitmap(px, SIZE, SIZE, Bitmap.Config.ARGB_8888)
    }

    private const val APP_SIZE = 400

    private fun drawCropped(canvas: Canvas, bitmap: Bitmap, target: RectF) {
        val side = minOf(bitmap.width, bitmap.height)
        val left = (bitmap.width - side) / 2
        val top = (bitmap.height - side) / 2
        canvas.drawBitmap(bitmap, Rect(left, top, left + side, top + side), target, Paint(Paint.FILTER_BITMAP_FLAG))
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
