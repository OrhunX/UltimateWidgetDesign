package com.sen0413.ultimatewidget.dap

import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * The tiny web server on the phone that the DAP downloads its music from:
 *  - GET /manifest.tsv     the song list (see [DapManifest])
 *  - GET /track/<id>.mp3   one finished MP3 file
 *  - GET /                 a plain-text status line
 * It also answers the player's UDP "DAPSYNC?" broadcast, for networks where Bluetooth did not
 * hand over the address.
 */
class DapServer(private val provider: Provider) {
    interface Provider {
        /** The song list, or null while it is still being prepared (the player then waits and retries). */
        fun manifest(): String?
        fun file(videoId: String): File?
        /** 120x120 RGB565 cover picture of a song, or null when there is none. */
        fun cover(videoId: String): File? = null
        /** Cover of the n-th playlist of the manifest (0-based) as 120x120 RGB565, or null. */
        fun playlistCover(index: Int): ByteArray? = null
        fun statusLine(): String
    }

    @Volatile var port: Int = 0
        private set
    @Volatile var lastRequestAt: Long = 0
        private set
    val requests = AtomicInteger(0)

    private var http: ServerSocket? = null
    private var udp: DatagramSocket? = null
    private val pool = Executors.newCachedThreadPool()

    /** False when no port could be opened. */
    fun start(): Boolean {
        if (http != null) return true
        val server = try {
            ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(DapProtocol.HTTP_PORT)) }
        } catch (e: IOException) {
            try { ServerSocket(0) } catch (e2: IOException) { return false }
        }
        http = server
        port = server.localPort
        pool.execute { try { acceptLoop(server) } catch (e: Exception) { /* server closed */ } }
        try {
            val socket = DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(DapProtocol.DISCOVERY_PORT)) }
            udp = socket
            pool.execute { try { discoveryLoop(socket) } catch (e: Exception) { /* socket closed */ } }
        } catch (e: IOException) {
            // Discovery is optional: Bluetooth tells the player where we are.
        }
        return true
    }

    fun stop() {
        runCatching { http?.close() }
        runCatching { udp?.close() }
        http = null
        udp = null
        pool.shutdownNow()
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (e: IOException) { return }
            try {
                // A player that gives up mid-download makes the write fail. That is routine, and an exception that
                // escapes a pool thread would take the whole app down on Android.
                pool.execute { try { handle(socket) } catch (e: Exception) { runCatching { socket.close() } } }
            } catch (e: Exception) {
                runCatching { socket.close() }
            }
        }
    }

    private fun discoveryLoop(socket: DatagramSocket) {
        val buffer = ByteArray(64)
        while (!socket.isClosed) {
            val packet = DatagramPacket(buffer, buffer.size)
            try { socket.receive(packet) } catch (e: IOException) { return }
            val text = String(packet.data, 0, packet.length, Charsets.US_ASCII).trim()
            if (text.startsWith("DAPSYNC?")) {
                val reply = "DAPSYNC $port".toByteArray(Charsets.US_ASCII)
                runCatching { socket.send(DatagramPacket(reply, reply.size, packet.address, packet.port)) }
            }
        }
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 30_000
            val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val requestLine = reader.readLine() ?: return
            var rangeHeader: String? = null
            while (true) {
                val header = reader.readLine() ?: break
                if (header.isEmpty()) break
                if (header.startsWith("Range:", ignoreCase = true)) rangeHeader = header.substringAfter(':').trim()
            }
            lastRequestAt = System.currentTimeMillis()
            requests.incrementAndGet()
            val parts = requestLine.split(' ')
            val method = parts.getOrNull(0).orEmpty()
            val path = parts.getOrNull(1).orEmpty().substringBefore('?')
            val out = BufferedOutputStream(s.getOutputStream())
            if (method != "GET" && method != "HEAD") {
                send(out, 405, "Method Not Allowed", "text/plain", "method not allowed".toByteArray(), true)
                return
            }
            val headOnly = method == "HEAD"
            when {
                path == "/manifest.tsv" -> {
                    val manifest = provider.manifest()
                    if (manifest == null) {
                        send(out, 503, "Service Unavailable", "text/plain", "still preparing".toByteArray(), headOnly)
                    } else {
                        send(out, 200, "OK", "text/plain; charset=utf-8", manifest.toByteArray(Charsets.UTF_8), headOnly)
                    }
                }
                path.startsWith("/cover/") && path.endsWith(".rgb") -> {
                    val id = path.removePrefix("/cover/").removeSuffix(".rgb")
                    val file = if (DapSource.isValid(id)) provider.cover(id) else null
                    if (file == null || !file.exists()) {
                        send(out, 404, "Not Found", "text/plain", "no cover".toByteArray(), headOnly)
                    } else {
                        send(out, 200, "OK", "application/octet-stream", file.readBytes(), headOnly)
                    }
                }
                path.startsWith("/plcover/") && path.endsWith(".rgb") -> {
                    val index = path.removePrefix("/plcover/").removeSuffix(".rgb").toIntOrNull()
                    val bytes = index?.let { provider.playlistCover(it) }
                    if (bytes == null) {
                        send(out, 404, "Not Found", "text/plain", "no cover".toByteArray(), headOnly)
                    } else {
                        send(out, 200, "OK", "application/octet-stream", bytes, headOnly)
                    }
                }
                path == "/" ->
                    send(out, 200, "OK", "text/plain; charset=utf-8", (provider.statusLine() + "\n").toByteArray(Charsets.UTF_8), headOnly)
                path.startsWith("/track/") && path.endsWith(".mp3") -> {
                    val id = path.removePrefix("/track/").removeSuffix(".mp3")
                    val file = if (DapSource.isValid(id)) provider.file(id) else null
                    if (file == null || !file.exists()) {
                        send(out, 404, "Not Found", "text/plain", "no such track".toByteArray(), headOnly)
                    } else {
                        // A player that lost the connection asks for "bytes=N-" to continue where it stopped.
                        val total = file.length()
                        val start = DapProtocol.rangeStart(rangeHeader, total)
                        if (start == DapProtocol.RANGE_UNSATISFIABLE) {
                            header(out, 416, "Range Not Satisfiable", "text/plain", 0, "Content-Range: bytes */$total")
                            out.flush()
                            return
                        }
                        if (start > 0) {
                            header(out, 206, "Partial Content", "audio/mpeg", total - start, "Content-Range: bytes $start-${total - 1}/$total")
                        } else {
                            header(out, 200, "OK", "audio/mpeg", total)
                        }
                        if (!headOnly) {
                            file.inputStream().use { input ->
                                var skip = start
                                while (skip > 0) {
                                    val n = input.skip(skip)
                                    if (n <= 0) break
                                    skip -= n
                                }
                                val chunk = ByteArray(16 * 1024)
                                while (true) {
                                    val n = input.read(chunk)
                                    if (n < 0) break
                                    out.write(chunk, 0, n)
                                }
                            }
                        }
                        out.flush()
                    }
                }
                else -> send(out, 404, "Not Found", "text/plain", "not found".toByteArray(), headOnly)
            }
        }
    }

    private fun header(out: BufferedOutputStream, code: Int, status: String, type: String, length: Long, extra: String = "") {
        val more = if (extra.isEmpty()) "" else "$extra\r\n"
        val text = "HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: $length\r\n${more}Connection: close\r\n\r\n"
        out.write(text.toByteArray(Charsets.ISO_8859_1))
    }

    private fun send(out: BufferedOutputStream, code: Int, status: String, type: String, body: ByteArray, headOnly: Boolean) {
        header(out, code, status, type, body.size.toLong())
        if (!headOnly) out.write(body)
        out.flush()
    }
}
