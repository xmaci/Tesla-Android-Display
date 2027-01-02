package com.xmaci.tesladroid.car

import com.xmaci.tesladroid.core.Access
import com.xmaci.tesladroid.core.BlackBox
import com.xmaci.tesladroid.core.Prefs

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64

/**
 * Minimal HTTP + WebSocket server for the car browser. No external libraries.
 *
 * Listens on 7777 (car link), plus more ports for the picture streams: see [PICTURE_PORTS].
 * GET /            -> assets/index.html (the car client)
 * GET /<file>      -> other files from assets
 * GET /ws          -> WebSocket; only the newest connection is kept (one car at a time)
 */
class CarServer(
    private val openAsset: (String) -> ByteArray?,
    private val listener: Listener,
    private val log: (String) -> Unit = {},
    /**
     * Which local address a client may connect to. The server binds 0.0.0.0 (the car's packets arrive on
     * the VPN address), so without this anyone on the same Wi‑Fi or network as the phone could watch and
     * control it. StreamService allows only the car address (7.7.7.8) and the phone itself.
     */
    private val allowLocal: (String) -> Boolean = { true },
) {
    interface Listener {
        fun onOpen(conn: Conn)
        fun onText(conn: Conn, text: String)
        fun onClose(conn: Conn)
        /**
         * Long-lived HTTP responses (e.g. /mjpeg). Return true if handled; the socket is then owned by the listener.
         * [cors]: header line(s) that let our own page read the answer from the plain address; empty for anyone else.
         */
        fun onHttp(path: String, sock: Socket, out: OutputStream, cors: String): Boolean = false
    }

    companion object {
        /** When the car last opened a connection to us (ms, wall clock): a car on the hotspot whose browser sends nothing. */
        @Volatile var lastConnect = 0L
        @Volatile var lastFrom = ""
        /** Files of the page the car keeps (see manifest()). */
        val CACHED = listOf("index.html", "style.css", "app.js")
        private const val HOP = "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>TeslaDroid</title></head><body style=\"margin:0;background:#000;color:#9aa0a6;font:28px sans-serif;text-align:center\"><div style=\"padding-top:35vh\">TeslaDroid</div><script>setTimeout(function(){location.replace(\"http://\"+location.hostname+\":7777/\")},400)</script></body></html>"
        val PING_GIF = byteArrayOf(0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 1, 0, 1, 0, 0x80.toByte(), 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0x21, 0xF9.toByte(), 4, 1, 0, 0, 0, 0, 0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x44, 1, 0, 0x3B)
        private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        /**
         * MCU1's browser never gives back the connection of a picture stream that was replaced, and it has six per
         * address and port: after the sixth stream of a page nothing reached the phone any more — no picture, no panel —
         * until another site was opened (13.12 18:11, 30.12 15:17, 01.01 19:59). So later streams go to other ports.
         */
        val PICTURE_PORTS = intArrayOf(7778, 8080) + IntArray(18) { 7781 + it }
        /** Served to anyone who reaches the car address. */
        private val PUBLIC = CACHED + listOf("ping", "ping.gif", "td.appcache", "hop")
        private const val MAX_FRAME = 128 * 1024
    }

    /** First port that bound (used for the car link); all bound ports listen. */
    @Volatile var port = 0
        private set
    @Volatile var ports: List<Int> = emptyList()
        private set
    @Volatile var lastError = ""
        private set
    private val servers = ArrayList<ServerSocket>()
    private val refused = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile var current: Conn? = null
        private set

    /** Every incoming connection, newest first (diagnostics shown in the app). */
    val connLog = java.util.concurrent.ConcurrentLinkedDeque<String>()

    /** Listens on every port in [want] that can be bound; the first one is the car link (7777). */
    fun start(want: IntArray = intArrayOf(Prefs.CAR_PORT) + PICTURE_PORTS): Boolean {
        val ok = ArrayList<Int>()
        val errs = ArrayList<String>()
        for (p in want) {
            try {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(InetSocketAddress("0.0.0.0", p), 16)
                synchronized(servers) { servers.add(s) }
                ok.add(p)
                Thread({ acceptLoop(s) }, "car-accept-$p").apply { isDaemon = true; start() }
            } catch (e: IOException) {
                errs.add("port $p: ${e.message}")
            }
        }
        ports = ok
        port = ok.firstOrNull() ?: 0
        lastError = errs.joinToString("; ")
        log("listening on $ok ${if (errs.isEmpty()) "" else errs}")
        return ok.isNotEmpty()
    }

    fun stop() {
        synchronized(servers) {
            for (s in servers) try { s.close() } catch (_: IOException) {}
            servers.clear()
        }
        current?.close()
        current = null
    }

    private fun diag(s: String) { try { BlackBox.add("net", s) } catch (_: Throwable) {} }

    private fun note(s: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        connLog.addFirst("$t $s")
        while (connLog.size > 12) connLog.pollLast()
        log(s)
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val sock = try { s.accept() } catch (_: IOException) { break }
            Thread({ handle(sock) }, "car-conn").apply { isDaemon = true; start() }
        }
    }

    private fun handle(sock: Socket) {
        val who = "${sock.inetAddress?.hostAddress} → ${sock.localAddress?.hostAddress}:${sock.localPort}"
        if (!allowLocal(sock.localAddress?.hostAddress ?: "")) {
            note("refused $who (not the car address)")
            diag("⚠ refused $who (not the car address)")
            try { sock.close() } catch (_: IOException) {}
            return
        }
        lastConnect = System.currentTimeMillis(); lastFrom = sock.inetAddress?.hostAddress ?: ""
        note("connect $who")
        try {
            sock.tcpNoDelay = true
            sock.soTimeout = 15000
            val input = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()
            val requestLine = readLine(input) ?: return sock.close()
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
            }
            val parts = requestLine.split(" ")
            if (parts.size < 2 || parts[0] != "GET") return reply(sock, out, 405, "text/plain", "method".toByteArray())
            val path = parts[1].substringBefore('?')
            note("GET $path from ${sock.inetAddress?.hostAddress}")
            // Black box: the page and the live connection (not every icon/panel request).
            if (path == "/" || path == "/ws") diag("car asks $path from ${sock.inetAddress?.hostAddress}")
            val origin = headers["origin"]
            val ip = sock.inetAddress?.hostAddress ?: ""
            val cors = if (origin != null && Access.originOk(origin)) "Access-Control-Allow-Origin: ${origin.trim()}\r\nVary: Origin\r\n" else ""
            val name = if (path == "/") "index.html" else path.trimStart('/')
            // The page's own files hold nothing private. Everything else — the picture, the apps, control — is for our page
            // only, and while the Tesla has it open, not for another device.
            if (name !in PUBLIC) {
                val c = current
                val why = when {
                    !Access.hostOk(headers["host"]) -> "address ${headers["host"]?.take(60)}"
                    !Access.originOk(origin) -> "site ${origin?.take(60)}"
                    c != null && Access.taken(c.open, c.tesla, c.ip, ip, headers["user-agent"]) -> "device $ip: the Tesla has the page open"
                    else -> null
                }
                if (why != null) {
                    if (refused.size < 50 && refused.add(why)) diag("⚠ refused $path, foreign $why")
                    return reply(sock, out, 403, "text/plain", "refused".toByteArray())
                }
            }
            if (path == "/ws" && headers["upgrade"]?.lowercase() == "websocket") {
                upgrade(sock, input, out, headers["sec-websocket-key"] ?: return sock.close(), ip, Access.isTesla(headers["user-agent"]))
                return
            }
            if (listener.onHttp(path, sock, out, cors)) return
            serveAsset(sock, out, name, cors)
        } catch (e: Exception) {
            try { sock.close() } catch (_: IOException) {}
        }
    }

    private fun serveAsset(sock: Socket, out: OutputStream, name: String, cors: String) {
        if (name.contains("..") || name.isEmpty()) return reply(sock, out, 404, "text/plain", "not found".toByteArray())
        if (name == "ping") return reply(sock, out, 200, "text/plain", "TeslaDroid OK".toByteArray())
        // 1×1 GIF: the MCU1 waiting page (a data: page, so a foreign origin) asks whether the phone answers. Nothing in it.
        if (name == "ping.gif") return reply(sock, out, 200, "image/gif", PING_GIF, "Access-Control-Allow-Origin: *\r\n")
        // Opened for an instant by MCU1 on the way from the waiting page (see app.js, hop): another address, then back.
        if (name == "hop") return reply(sock, out, 200, "text/html; charset=utf-8", HOP.toByteArray())
        if (name == "td.appcache") return reply(sock, out, 200, "text/cache-manifest", manifest().toByteArray())
        val bytes = openAsset(name) ?: return reply(sock, out, 404, "text/plain", "not found".toByteArray())
        val type = when (name.substringAfterLast('.')) {
            "html" -> "text/html; charset=utf-8"
            "js" -> "application/javascript; charset=utf-8"
            "css" -> "text/css"
            "png" -> "image/png"
            "jpg" -> "image/jpeg"
            "svg" -> "image/svg+xml"
            else -> "application/octet-stream"
        }
        reply(sock, out, 200, type, bytes, cors)
    }

    /**
     * The page kept by the car browser (Application Cache, WebKit 601 and older Chromium): the car shows it at once,
     * without the network, and it waits for the phone itself. Without it a car that woke up before it joined the
     * hotspot sent its request over its own mobile network, where 7.7.7.8 never answers, and showed a white page until
     * another site was opened (reports 16–17.12). The comment line changes with the files, so a new page is fetched.
     */
    fun manifest(): String {
        val crc = java.util.zip.CRC32()
        for (f in CACHED) openAsset(f)?.let { crc.update(it) }
        return "CACHE MANIFEST\n# ${java.lang.Long.toHexString(crc.value)}\nCACHE:\n/\n/style.css\n/app.js\nNETWORK:\n*\n"
    }

    private fun reply(sock: Socket, out: OutputStream, code: Int, type: String, body: ByteArray, cors: String = "") {
        val status = mapOf(200 to "OK", 404 to "Not Found", 403 to "Forbidden", 405 to "Method Not Allowed")[code] ?: "Error"
        out.write(("HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-cache\r\n${cors}Connection: close\r\n\r\n").toByteArray())
        out.write(body)
        out.flush()
        sock.close()
    }

    private fun upgrade(sock: Socket, input: InputStream, out: OutputStream, key: String, ip: String, tesla: Boolean) {
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray()))
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray())
        out.flush()
        sock.soTimeout = 0
        val conn = Conn(sock, out, ip, tesla)
        // Newest car connection wins; two at the same moment must not both stay open.
        // Asked again under the lock: the Tesla may have connected since the check above.
        synchronized(this) {
            val c = current
            if (c != null && !tesla && c.open && c.tesla && c.ip != ip) { conn.close(); return }
            c?.close(); current = conn; listener.onOpen(conn)
        }
        try {
            // A message may arrive in fragments (FIN bit clear, then continuation frames, opcode 0);
            // control frames (ping/close) may sit between them.
            var msgOp = 0
            val msg = java.io.ByteArrayOutputStream()
            while (true) {
                val f = readFrame(input) ?: break
                when (f.op) {
                    0x8 -> break
                    0x9 -> conn.send(0xA, f.data)
                    0xA -> {}
                    else -> {
                        if (f.op != 0) { msgOp = f.op; msg.reset() }
                        msg.write(f.data)
                        if (msg.size() > MAX_FRAME) throw IOException("message too large")
                        if (f.fin) {
                            // One bad message must not cost the connection.
                            if (msgOp == 0x1) try { listener.onText(conn, String(msg.toByteArray(), Charsets.UTF_8)) } catch (e: RuntimeException) { log("message: $e") }
                            msg.reset(); msgOp = 0
                        }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            conn.close()
            synchronized(this) { if (current === conn) current = null }
            listener.onClose(conn)
        }
    }

    private class Frame(val fin: Boolean, val op: Int, val data: ByteArray)

    /** Reads one client frame (always masked, small text control messages). */
    private fun readFrame(input: InputStream): Frame? {
        val b1 = input.read()
        val b2 = input.read()
        if (b1 < 0 || b2 < 0) return null
        var len = (b2 and 0x7F).toLong()
        if (len == 126L) {
            val e = readN(input, 2)
            len = ((e[0].toLong() and 0xFF) shl 8) or (e[1].toLong() and 0xFF)
        } else if (len == 127L) {
            val e = readN(input, 8)
            len = 0
            for (b in e) len = (len shl 8) or (b.toLong() and 0xFF)
        }
        if (len > MAX_FRAME) throw IOException("frame too large")
        val mask = if (b2 and 0x80 != 0) readN(input, 4) else null
        val data = readN(input, len.toInt())
        if (mask != null) for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
        return Frame(b1 and 0x80 != 0, b1 and 0x0F, data)
    }

    private fun readN(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw IOException("eof")
            off += r
        }
        return buf
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 8192) return null
            sb.append(c.toChar())
        }
    }

    class Conn(private val sock: Socket, private val out: OutputStream, val ip: String = "", val tesla: Boolean = false) {
        @Volatile var open = true
            private set

        fun sendText(s: String) = send(0x1, s.toByteArray(Charsets.UTF_8))
        fun sendBinary(header: ByteArray, body: ByteArray) = send(0x2, header, body)

        @Synchronized
        fun send(opcode: Int, vararg parts: ByteArray): Boolean {
            if (!open) return false
            val n = parts.sumOf { it.size }
            val h = when {
                n < 126 -> byteArrayOf((0x80 or opcode).toByte(), n.toByte())
                n < 65536 -> byteArrayOf((0x80 or opcode).toByte(), 126, (n shr 8).toByte(), n.toByte())
                else -> ByteArray(10).also {
                    it[0] = (0x80 or opcode).toByte(); it[1] = 127
                    for (i in 0 until 8) it[9 - i] = (n.toLong() shr (8 * i)).toByte()
                }
            }
            return try {
                out.write(h)
                for (p in parts) out.write(p)
                out.flush()
                true
            } catch (_: IOException) {
                close(); false
            } catch (e: RuntimeException) {
                // Never take the app down for one message (e.g. sent from the main thread by mistake).
                System.err.println("send: $e"); false
            }
        }

        fun close() {
            open = false
            try { sock.close() } catch (_: IOException) {}
        }
    }
}
