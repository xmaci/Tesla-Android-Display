package com.xmaci.tesladroid

import com.xmaci.tesladroid.car.CarServer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CarServerTest {

    private fun free(): Int = java.net.ServerSocket(0).use { it.localPort }
    private val p1 = free()
    private val p2 = free()

    private fun startServer(listener: CarServer.Listener): CarServer {
        val s = CarServer({ name -> if (name == "index.html") "<html>car</html>".toByteArray() else null }, listener)
        assertTrue(s.start(intArrayOf(p1, p2)))
        assertEquals(listOf(p1, p2), s.ports)
        return s
    }

    private fun http(port: Int, path: String): String = Socket("127.0.0.1", port).use { s ->
        s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: 127.0.0.1:7777\r\n\r\n".toByteArray())
        s.getInputStream().bufferedReader().readText()
    }

    @Test fun servesPageAndPingOnEveryPort() {
        val srv = startServer(object : CarServer.Listener {
            override fun onOpen(conn: CarServer.Conn) {}
            override fun onText(conn: CarServer.Conn, text: String) {}
            override fun onClose(conn: CarServer.Conn) {}
        })
        try {
            val page = http(p1, "/")
            assertTrue(page, page.startsWith("HTTP/1.1 200") && page.endsWith("<html>car</html>"))
            assertTrue(http(p2, "/ping").contains("TeslaDroid OK"))
            assertTrue(http(p1, "/nope").startsWith("HTTP/1.1 404"))
            assertTrue(srv.connLog.any { it.contains("GET /ping") })
        } finally { srv.stop() }
    }

    @Test fun websocketTextInAndBinaryOut() {
        val got = CountDownLatch(1)
        var received = ""
        val srv = startServer(object : CarServer.Listener {
            override fun onOpen(conn: CarServer.Conn) {}
            override fun onText(conn: CarServer.Conn, text: String) {
                received = text
                conn.sendBinary(byteArrayOf(1, 2, 3), ByteArray(70000) { 7 })   // >65535 -> 64-bit length form
                got.countDown()
            }
            override fun onClose(conn: CarServer.Conn) {}
        })
        try {
            Socket("127.0.0.1", p1).use { s ->
                val key = Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
                s.getOutputStream().write(("GET /ws HTTP/1.1\r\nHost: 127.0.0.1:7777\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n").toByteArray())
                val input = DataInputStream(s.getInputStream())
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) head.append(input.readByte().toInt().toChar())
                assertTrue(head.toString(), head.startsWith("HTTP/1.1 101"))
                // masked client text frame "ack:5:12"
                val payload = "ack:5:12".toByteArray()
                val mask = byteArrayOf(9, 8, 7, 6)
                val frame = byteArrayOf(0x81.toByte(), (0x80 or payload.size).toByte()) + mask +
                    ByteArray(payload.size) { (payload[it].toInt() xor mask[it % 4].toInt()).toByte() }
                s.getOutputStream().write(frame)
                assertTrue(got.await(3, TimeUnit.SECONDS))
                assertEquals("ack:5:12", received)
                assertEquals(0x82, input.readUnsignedByte())
                assertEquals(127, input.readUnsignedByte())
                assertEquals(70003L, input.readLong())
                val body = ByteArray(70003); input.readFully(body)
                assertEquals(1, body[0].toInt()); assertEquals(7, body[70002].toInt())
            }
        } finally { srv.stop() }
    }

    @Test fun fragmentedTextWithPingInBetween() {
        val got = CountDownLatch(1)
        var received = ""
        val srv = startServer(object : CarServer.Listener {
            override fun onOpen(conn: CarServer.Conn) {}
            override fun onText(conn: CarServer.Conn, text: String) { received = text; got.countDown() }
            override fun onClose(conn: CarServer.Conn) {}
        })
        fun masked(b0: Int, payload: ByteArray): ByteArray {
            val mask = byteArrayOf(1, 2, 3, 4)
            return byteArrayOf(b0.toByte(), (0x80 or payload.size).toByte()) + mask +
                ByteArray(payload.size) { (payload[it].toInt() xor mask[it % 4].toInt()).toByte() }
        }
        try {
            Socket("127.0.0.1", p1).use { s ->
                val key = Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
                s.getOutputStream().write(("GET /ws HTTP/1.1\r\nHost: 127.0.0.1:7777\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n").toByteArray())
                val input = DataInputStream(s.getInputStream())
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) head.append(input.readByte().toInt().toChar())
                val out = s.getOutputStream()
                out.write(masked(0x01, "prof:{\"a\":".toByteArray()))      // text, FIN clear
                out.write(masked(0x89, "hi".toByteArray()))                  // ping in between
                out.write(masked(0x80, "1}".toByteArray()))                  // continuation, FIN set
                assertTrue(got.await(3, TimeUnit.SECONDS))
                assertEquals("prof:{\"a\":1}", received)
                assertEquals(0x8A, input.readUnsignedByte())                  // pong
            }
        } finally { srv.stop() }
    }

    // ---- stability ----

    private fun ws(port: Int): Socket {
        val s = Socket("127.0.0.1", port); s.soTimeout = 5000
        s.getOutputStream().write(("GET /ws HTTP/1.1\r\nHost: 127.0.0.1:7777\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: AAAAAAAAAAAAAAAAAAAAAA==\r\n\r\n").toByteArray())
        val head = StringBuilder(); while (!head.endsWith("\r\n\r\n")) { val c = s.getInputStream().read(); if (c < 0) throw java.io.EOFException(); head.append(c.toChar()) }
        return s
    }
    private fun frame(t: String): ByteArray { val p = t.toByteArray(); return byteArrayOf(0x81.toByte(), (0x80 or p.size).toByte(), 0, 0, 0, 0) + p }

    /** The page reloads, two pages open at once, sockets cut rudely: in the end exactly one open connection, the newest. */
    @Test fun manyPagesAtOnceLeaveOneConnection() {
        val open = java.util.concurrent.ConcurrentHashMap.newKeySet<CarServer.Conn>()
        val srv = startServer(object : CarServer.Listener {
            override fun onOpen(conn: CarServer.Conn) { open.add(conn) }
            override fun onText(conn: CarServer.Conn, text: String) { conn.sendText("re $text") }
            override fun onClose(conn: CarServer.Conn) { open.remove(conn) }
        })
        try {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(16)
            for (i in 0 until 400) pool.execute {
                try { val s = ws(if (i % 2 == 0) p1 else p2); s.getOutputStream().write(frame("p")); if (i % 3 == 0) s.setSoLinger(true, 0); if (i % 5 != 0) s.close() } catch (_: Exception) {}
            }
            pool.shutdown(); assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))
            Thread.sleep(700)          // a connection whose page is gone may still be waiting for its thread: it would displace the last one
            val last = ws(p1); last.getOutputStream().write(frame("alive"))
            val b = ByteArray(10); DataInputStream(last.getInputStream()).readFully(b)
            assertEquals("re alive", String(b, 2, 8))
            for (i in 0 until 50) { if (open.size == 1) break; Thread.sleep(100) }
            assertEquals(1, open.size); assertTrue(srv.current!!.open)
            last.close()
        } finally { srv.stop() }
    }

    @Test fun badMessageDoesNotCostTheConnection() {
        val srv = startServer(object : CarServer.Listener {
            override fun onOpen(conn: CarServer.Conn) {}
            override fun onText(conn: CarServer.Conn, text: String) { val p = text.split(' '); conn.sendText(p[1]) }      // «t» alone: no [1]
            override fun onClose(conn: CarServer.Conn) {}
        })
        try {
            val s = ws(p1); s.getOutputStream().write(frame("t")); s.getOutputStream().write(frame("t ok"))
            val b = ByteArray(4); DataInputStream(s.getInputStream()).readFully(b); assertEquals("ok", String(b, 2, 2)); s.close()
        } finally { srv.stop() }
    }

    @Test fun garbageDoesNotStopTheServer() {
        val srv = startServer(object : CarServer.Listener {
            override fun onOpen(conn: CarServer.Conn) {}
            override fun onText(conn: CarServer.Conn, text: String) {}
            override fun onClose(conn: CarServer.Conn) {}
        })
        try {
            val r = java.util.Random(1)
            repeat(150) { Socket("127.0.0.1", p1).use { s -> val b = ByteArray(1 + r.nextInt(300)); r.nextBytes(b); try { s.getOutputStream().write(b) } catch (_: Exception) {} } }
            repeat(20) { try { val s = ws(p1); s.getOutputStream().write(byteArrayOf(0x81.toByte(), 0xFF.toByte(), 127, 127, 127, 127, 127, 127, 127, 127)); s.close() } catch (_: Exception) {} }
            assertTrue(http(p1, "/").endsWith("<html>car</html>"))
        } finally { srv.stop() }
    }

    // ---- who may talk to the phone ----

    private fun ask(path: String, headers: String): String = Socket("127.0.0.1", p1).use { s ->
        s.soTimeout = 3000
        s.getOutputStream().write("GET $path HTTP/1.1\r\n$headers\r\n".toByteArray())
        val sb = StringBuilder(); try { while (!sb.endsWith("\r\n\r\n")) { val c = s.getInputStream().read(); if (c < 0) break; sb.append(c.toChar()) } } catch (_: java.io.IOException) {}
        sb.toString()
    }

    @Test fun foreignSiteCanNeitherControlNorRead() {
        var opened = 0
        val srv = startServer(object : CarServer.Listener {
            override fun onOpen(conn: CarServer.Conn) { opened++ }
            override fun onText(conn: CarServer.Conn, text: String) {}
            override fun onClose(conn: CarServer.Conn) {}
            override fun onHttp(path: String, sock: Socket, out: java.io.OutputStream, cors: String): Boolean {
                if (path != "/panel") return false
                out.write("HTTP/1.1 200 OK\r\n${cors}Content-Length: 0\r\n\r\n".toByteArray()); sock.close(); return true
            }
        })
        val up = "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: AAAAAAAAAAAAAAAAAAAAAA==\r\n"
        val own = "Host: 7.7.7.8.sslip.io:7777\r\n"
        try {
            assertTrue(ask("/ws", own + "Origin: http://evil.example\r\n" + up).startsWith("HTTP/1.1 403"))
            assertTrue(ask("/ws", own + "Origin: null\r\n" + up).startsWith("HTTP/1.1 403"))
            assertTrue(ask("/ws", "Host: evil.example:7777\r\n" + up).startsWith("HTTP/1.1 403"))
            assertTrue(ask("/panel", own + "Origin: http://evil.example\r\n").startsWith("HTTP/1.1 403"))
            assertEquals(0, opened)
            // our page, opened by name, socket and requests on the plain address
            assertTrue(ask("/ws", "Host: 7.7.7.8:7777\r\nOrigin: http://7.7.7.8.sslip.io:7777\r\n" + up).startsWith("HTTP/1.1 101"))
            assertTrue(ask("/panel", "Host: 7.7.7.8:7777\r\nOrigin: http://7.7.7.8.sslip.io:7777\r\n").contains("Access-Control-Allow-Origin: http://7.7.7.8.sslip.io:7777\r\n"))
            assertTrue(!ask("/panel", own).contains("Access-Control"))
            // the waiting page is a data: page: its ping must be readable
            assertTrue(ask("/ping.gif", "Host: 7.7.7.8:7777\r\nOrigin: null\r\n").let { it.startsWith("HTTP/1.1 200") && it.contains("Allow-Origin: *") })
        } finally { srv.stop() }
    }

    /** A port held by another app is reported, not hidden behind the spare one. */
    @Test fun busyPortIsNotInTheList() {
        java.net.ServerSocket(p1).use {
            val s = CarServer({ null }, object : CarServer.Listener {
                override fun onOpen(conn: CarServer.Conn) {}
                override fun onText(conn: CarServer.Conn, text: String) {}
                override fun onClose(conn: CarServer.Conn) {}
            })
            assertTrue(s.start(intArrayOf(p1, p2))); assertEquals(listOf(p2), s.ports); assertTrue(s.lastError.contains("$p1")); s.stop()
        }
    }
}
