package com.akira.mandotv

import android.content.Context
import android.net.Uri
import java.io.BufferedOutputStream
import java.io.FileInputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Pequeño servidor HTTP que sirve el vídeo o la foto elegida a la tele.
 * Admite peticiones Range, que la tele usa para avanzar y retroceder.
 */
object MediaServer {
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private lateinit var appCtx: Context

    @Volatile private var uri: Uri? = null
    @Volatile var mime: String = "video/mp4"
        private set
    @Volatile private var size: Long = -1
    @Volatile private var path: String = ""

    val running: Boolean get() = server?.isClosed == false

    @Synchronized
    fun start(ctx: Context): Int {
        appCtx = ctx.applicationContext
        server?.let { if (!it.isClosed) return it.localPort }
        val s = ServerSocket(0)
        server = s
        pool.execute {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (e: Exception) { break }
                pool.execute { handle(c) }
            }
        }
        return s.localPort
    }

    @Synchronized
    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        server = null
    }

    /** Prepara un archivo y devuelve la ruta con la que se sirve. */
    fun serve(u: Uri, m: String, s: Long): String {
        uri = u
        mime = m
        size = s
        val ext = when {
            m.contains("mp4") -> "mp4"
            m.contains("matroska") || m.contains("mkv") -> "mkv"
            m.contains("webm") -> "webm"
            m.contains("quicktime") -> "mov"
            m.contains("3gpp") -> "3gp"
            m.contains("avi") -> "avi"
            m.contains("png") -> "png"
            m.contains("gif") -> "gif"
            m.contains("webp") -> "webp"
            m.startsWith("image/") -> "jpg"
            else -> "mp4"
        }
        path = "/m/" + UUID.randomUUID().toString().take(8) + "." + ext
        return path
    }

    /** IP del móvil en la misma red que la tele. */
    fun localIp(tvIp: String): String? {
        val prefix = tvIp.substringBeforeLast('.') + "."
        var fallback: String? = null
        try {
            for (ni in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in Collections.list(ni.inetAddresses)) {
                    if (a is Inet4Address && a.isSiteLocalAddress) {
                        val h = a.hostAddress ?: continue
                        if (h.startsWith(prefix)) return h
                        if (fallback == null) fallback = h
                    }
                }
            }
        } catch (_: Exception) {
        }
        return fallback
    }

    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 8192) return sb.toString()
        }
    }

    private fun handle(c: Socket) {
        try {
            c.soTimeout = 30000
            val inp = c.getInputStream()
            val out = BufferedOutputStream(c.getOutputStream(), 64 * 1024)
            val req = readLine(inp) ?: return
            val parts = req.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val reqPath = parts[1].substringBefore('?')
            var range: String? = null
            while (true) {
                val l = readLine(inp) ?: break
                if (l.isEmpty()) break
                val i = l.indexOf(':')
                if (i > 0 && l.substring(0, i).trim().equals("range", ignoreCase = true)) {
                    range = l.substring(i + 1).trim()
                }
            }
            val u = uri
            if (u == null || reqPath != path) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }

            val pfd = appCtx.contentResolver.openFileDescriptor(u, "r") ?: return
            pfd.use { fd ->
                val total = if (size > 0) size else fd.statSize
                var start = 0L
                var end = total - 1
                var partial = false
                if (range != null && total > 0) {
                    val m = Regex("bytes=(\\d*)-(\\d*)").find(range)
                    if (m != null) {
                        val a = m.groupValues[1]
                        val b = m.groupValues[2]
                        if (a.isEmpty() && b.isNotEmpty()) {
                            start = maxOf(0, total - b.toLong())
                        } else {
                            start = a.toLongOrNull() ?: 0
                            if (b.isNotEmpty()) end = minOf(b.toLong(), total - 1)
                        }
                        partial = true
                    }
                }
                if (total > 0 && start >= total) {
                    out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }
                val len = if (total > 0) end - start + 1 else -1
                val dlna = if (mime.startsWith("image/")) "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=00900000000000000000000000000000"
                else "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                val h = StringBuilder()
                h.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                h.append("Content-Type: $mime\r\n")
                h.append("Accept-Ranges: bytes\r\n")
                if (len >= 0) h.append("Content-Length: $len\r\n")
                if (partial) h.append("Content-Range: bytes $start-$end/$total\r\n")
                h.append("transferMode.dlna.org: ").append(if (mime.startsWith("image/")) "Interactive" else "Streaming").append("\r\n")
                h.append("contentFeatures.dlna.org: $dlna\r\n")
                h.append("Connection: close\r\n\r\n")
                out.write(h.toString().toByteArray())
                if (method == "HEAD") {
                    out.flush()
                    return
                }
                FileInputStream(fd.fileDescriptor).use { fis ->
                    val ch = fis.channel
                    if (start > 0) ch.position(start)
                    val buf = ByteArray(64 * 1024)
                    var left = if (len >= 0) len else Long.MAX_VALUE
                    while (left > 0) {
                        val n = fis.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        left -= n
                    }
                }
                out.flush()
            }
        } catch (_: Exception) {
            // La tele cierra conexiones a menudo al buscar; es normal.
        } finally {
            try { c.close() } catch (_: Exception) {}
        }
    }
}
