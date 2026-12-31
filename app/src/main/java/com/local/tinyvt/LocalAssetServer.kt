package com.local.tinyvt

import android.content.res.AssetFileDescriptor
import android.content.res.AssetManager
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

/**
 * Tiny static HTTP server over the APK assets on 127.0.0.1 (random free port).
 * One thread per connection; GET/HEAD only; no directory listing; no path traversal.
 * Every response carries the cross-origin-isolation headers WebAssembly threads need.
 *
 * v1.3: extracted from MainActivity so both the visible app (MainActivity) and the headless
 * inline-dictation engine inside [BubbleAccessibilityService] can serve the exact same assets
 * on their own loopback port. It can additionally hold one in-memory blob of audio
 * ([setPendingAudio]) served at `/__pending_audio.wav`: the recording is handed to the
 * headless page that way instead of pushing megabytes of base64 through evaluateJavascript().
 */
class LocalAssetServer(private val assets: AssetManager, private val rootDir: String) {

    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    /** Port the server is listening on (0 until [start] succeeded). */
    @Volatile
    var port: Int = 0
        private set

    /** The WAV bytes of the recording waiting for the headless page to fetch, or null. */
    @Volatile
    private var pendingAudio: ByteArray? = null

    fun setPendingAudio(bytes: ByteArray?) {
        pendingAudio = bytes
    }

    fun start(): Int {
        val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        running = true
        port = ss.localPort
        val t = Thread {
            while (running) {
                try {
                    val client = ss.accept()
                    val worker = Thread { handleClient(client) }
                    worker.isDaemon = true
                    worker.start()
                } catch (e: IOException) {
                    if (!running) break
                }
            }
        }
        t.isDaemon = true
        t.name = "LocalAssetServer"
        t.start()
        return ss.localPort
    }

    fun stop() {
        running = false
        pendingAudio = null
        try {
            serverSocket?.close()
        } catch (e: IOException) {
        }
        serverSocket = null
        port = 0
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 20000
            val input = BufferedInputStream(client.getInputStream())
            val out = BufferedOutputStream(client.getOutputStream())

            val headerText = readHeader(input)
            if (headerText == null) {
                safeClose(client)
                return
            }
            val lines = headerText.split("\r\n")
            val parts = lines[0].split(" ")
            if (parts.size < 2) {
                sendText(out, 400, "Bad Request", "bad request")
                safeClose(client)
                return
            }
            val method = parts[0].uppercase()
            var target = parts[1]
            val qIdx = target.indexOf('?')
            if (qIdx >= 0) target = target.substring(0, qIdx)

            if (method != "GET" && method != "HEAD") {
                sendText(out, 405, "Method Not Allowed", "method not allowed")
                safeClose(client)
                return
            }
            val isHead = method == "HEAD"

            if (target == "/" || target == "/asr" || target == "/translate") {
                val location = if (target == "/asr") "/asr/" else if (target == "/translate") "/translate/" else "/asr/"
                sendRedirect(out, location)
                safeClose(client)
                return
            }

            val path = normalizePath(target)
            if (path == null) {
                sendText(out, 400, "Bad Request", "bad path")
                safeClose(client)
                return
            }

            // v1.3: the current recording (16 kHz mono 16-bit WAV), kept in memory.
            if (path == PENDING_AUDIO_PATH) {
                val data = pendingAudio
                if (data == null) {
                    sendText(out, 404, "Not Found", "no audio")
                } else {
                    sendBytes(out, data, "audio/wav", isHead)
                }
                safeClose(client)
                return
            }

            val assetPath = if (path.endsWith("/")) rootDir + path + "index.html" else rootDir + path
            serveAsset(out, assetPath, isHead)
            safeClose(client)
        } catch (e: Exception) {
            safeClose(client)
        }
    }

    private fun normalizePath(raw: String): String? {
        val decoded = try {
            URLDecoder.decode(raw, "UTF-8")
        } catch (e: Exception) {
            return null
        }
        if (!decoded.startsWith("/")) return null
        val clean = ArrayList<String>()
        for (seg in decoded.split("/")) {
            when (seg) {
                "", "." -> {}
                ".." -> return null
                else -> {
                    if (seg.contains('\\') || seg.contains('\u0000')) return null
                    clean.add(seg)
                }
            }
        }
        if (clean.isEmpty()) return "/"
        val joined = clean.joinToString("/")
        return if (decoded.endsWith("/")) "/$joined/" else "/$joined"
    }

    private fun serveAsset(out: BufferedOutputStream, assetPath: String, isHead: Boolean) {
        var fd: AssetFileDescriptor? = null
        var stream: InputStream? = null
        var length = -1L
        try {
            val f = assets.openFd(assetPath)
            fd = f
            length = f.length
            stream = f.createInputStream()
        } catch (e: IOException) {
            try {
                stream = assets.open(assetPath)
            } catch (e2: IOException) {
                sendText(out, 404, "Not Found", "not found")
                return
            }
        }
        try {
            val sb = StringBuilder()
            sb.append("HTTP/1.1 200 OK\r\n")
            sb.append("Content-Type: ").append(mimeType(assetPath)).append("\r\n")
            if (length >= 0) sb.append("Content-Length: ").append(length).append("\r\n")
            sb.append("Cross-Origin-Opener-Policy: same-origin\r\n")
            sb.append("Cross-Origin-Embedder-Policy: require-corp\r\n")
            sb.append("Cross-Origin-Resource-Policy: same-origin\r\n")
            sb.append("Cache-Control: no-store\r\n")
            sb.append("Connection: close\r\n")
            sb.append("\r\n")
            out.write(sb.toString().toByteArray(Charsets.US_ASCII))
            val s = stream
            if (!isHead && s != null) {
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
            out.flush()
        } finally {
            try {
                stream?.close()
            } catch (e: IOException) {
            }
            try {
                fd?.close()
            } catch (e: IOException) {
            }
        }
    }

    private fun sendBytes(out: BufferedOutputStream, data: ByteArray, contentType: String, isHead: Boolean) {
        val head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${data.size}\r\n" +
                "Cross-Origin-Resource-Policy: same-origin\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        if (!isHead) out.write(data)
        out.flush()
    }

    private fun readHeader(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var state = 0
        while (buf.size() < 32768) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            if (b == 13 && (state == 0 || state == 2)) {
                state++
            } else if (b == 10 && (state == 1 || state == 3)) {
                state++
                if (state == 4) return buf.toString("ISO-8859-1")
            } else {
                state = 0
            }
        }
        return null
    }

    private fun sendText(out: BufferedOutputStream, code: Int, reason: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code $reason\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun sendRedirect(out: BufferedOutputStream, location: String) {
        val head = "HTTP/1.1 302 Found\r\n" +
                "Location: $location\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    private fun mimeType(path: String): String {
        val p = path.lowercase()
        return when {
            p.endsWith(".html") || p.endsWith(".htm") -> "text/html; charset=utf-8"
            p.endsWith(".js") || p.endsWith(".mjs") -> "text/javascript; charset=utf-8"
            p.endsWith(".css") -> "text/css; charset=utf-8"
            p.endsWith(".json") -> "application/json; charset=utf-8"
            p.endsWith(".wasm") -> "application/wasm"
            p.endsWith(".gz") -> "application/gzip"
            p.endsWith(".svg") -> "image/svg+xml"
            p.endsWith(".png") -> "image/png"
            p.endsWith(".ico") -> "image/x-icon"
            p.endsWith(".txt") -> "text/plain; charset=utf-8"
            p.endsWith(".wav") -> "audio/wav"
            else -> "application/octet-stream"
        }
    }

    private fun safeClose(client: Socket) {
        try {
            client.close()
        } catch (e: IOException) {
        }
    }

    companion object {
        const val PENDING_AUDIO_PATH = "/__pending_audio.wav"
    }
}
