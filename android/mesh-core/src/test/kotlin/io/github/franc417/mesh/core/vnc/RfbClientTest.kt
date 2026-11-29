package io.github.franc417.mesh.core.vnc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The client against a scripted server in this JVM: every byte the client sends is checked, every kind of answer is tried. */
class RfbClientTest {

    private class Events : RfbListener {
        val connected = LinkedBlockingQueue<String>()
        val frames = LinkedBlockingQueue<Int>()
        val resized = LinkedBlockingQueue<String>()
        val closed = LinkedBlockingQueue<Pair<RfbClient.Closed, String>>()
        val clipboard = LinkedBlockingQueue<String>()
        override fun onConnected(width: Int, height: Int, name: String) { connected.add("${width}x$height $name") }
        override fun onFrame() { frames.add(1) }
        override fun onResized(width: Int, height: Int) { resized.add("${width}x$height") }
        override fun onClipboard(text: String) { clipboard.add(text) }
        override fun onClosed(reason: RfbClient.Closed, detail: String) { closed.add(reason to detail) }
    }

    private class Server(val script: (DataInputStream, DataOutputStream) -> Unit) : AutoCloseable {
        val socket = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort
        @Volatile var failure: Throwable? = null
        private val thread = Thread {
            try {
                socket.accept().use { c ->
                    script(DataInputStream(c.getInputStream().buffered()), DataOutputStream(c.getOutputStream().buffered()))
                }
            } catch (e: java.net.SocketException) {
                // the client hung up: normal at the end of a test
            } catch (e: java.io.EOFException) {
            } catch (e: Throwable) {
                failure = e
            }
        }.also { it.isDaemon = true; it.start() }
        override fun close() { socket.close(); thread.join(2000); failure?.let { throw AssertionError("server script failed", it) } }
    }

    private val challenge = ByteArray(16) { (it * 11 + 3).toByte() }

    private fun DataInputStream.bytes(n: Int) = ByteArray(n).also { readFully(it) }

    private fun DataOutputStream.str(s: String) = write(s.toByteArray(Charsets.ISO_8859_1))

    /** Version, VncAuth with [password], ServerInit of [w]x[h] named "test desk"; returns after the client's setup messages are read. */
    private fun handshake(i: DataInputStream, o: DataOutputStream, password: String, w: Int, h: Int, setup: MutableList<ByteArray>) {
        o.str("RFB 003.008\n"); o.flush()
        assertEquals("RFB 003.008\n", String(i.bytes(12), Charsets.US_ASCII))
        o.writeByte(1); o.writeByte(2); o.flush()                    // one security type: VncAuth
        assertEquals(2, i.readUnsignedByte())
        o.write(challenge); o.flush()
        assertArrayEquals(VncAuth.response(password, challenge), i.bytes(16))
        o.writeInt(0); o.flush()                                      // OK
        assertEquals(1, i.readUnsignedByte())                         // shared
        o.writeShort(w); o.writeShort(h)
        o.write(ByteArray(16))                                        // pixel format, replaced by the client
        o.writeInt(9); o.str("test desk"); o.flush()
        setup.add(i.bytes(20))                                        // SetPixelFormat
        val encHeader = i.bytes(4)
        setup.add(encHeader + i.bytes(4 * (((encHeader[2].toInt() and 0xFF) shl 8) or (encHeader[3].toInt() and 0xFF))))
        setup.add(i.bytes(10))                                        // FramebufferUpdateRequest
    }

    /** Reads whichever client message comes next (the order of the client's own requests is not what a test is about) and returns it whole. */
    private fun DataInputStream.message(): ByteArray {
        val type = readUnsignedByte()
        val rest = when (type) {
            3 -> 9
            4 -> 7
            5 -> 5
            251 -> 23
            else -> throw AssertionError("unexpected client message $type")
        }
        return byteArrayOf(type.toByte()) + bytes(rest)
    }

    private fun DataInputStream.messageOfType(type: Int): ByteArray {
        while (true) {
            val m = message()
            if ((m[0].toInt() and 0xFF) == type) return m
        }
    }

    private fun DataOutputStream.rect(x: Int, y: Int, w: Int, h: Int, enc: Int) { writeShort(x); writeShort(y); writeShort(w); writeShort(h); writeInt(enc) }

    private fun DataOutputStream.update(vararg rects: DataOutputStream.() -> Unit) {
        writeByte(0); writeByte(0); writeShort(rects.size)
        rects.forEach { it(this) }
        flush()
    }

    @Test
    fun `connects logs in asks for what it can decode and draws a raw update`() {
        val setup = mutableListOf<ByteArray>()
        val seen = LinkedBlockingQueue<ByteArray>()
        val events = Events()
        Server { i, o ->
            handshake(i, o, "s3cret", 4, 2, setup)
            o.update({
                rect(1, 0, 2, 1, 0)
                write(byteArrayOf(0, 0, 255.toByte(), 0, 255.toByte(), 128.toByte(), 0, 0))
            })
            seen.add(i.bytes(10))                                                                  // the next, incremental request
            runCatching { i.readUnsignedByte() }                                                   // stay connected until the client hangs up
        }.use { server ->
            val client = RfbClient("127.0.0.1", server.port, "s3cret", events)
            client.start()
            assertEquals("4x2 test desk", events.connected.poll(5, TimeUnit.SECONDS))
            assertNotNull(events.frames.poll(5, TimeUnit.SECONDS))
            // pixel format: 32 bits, depth 24, little endian, true colour, 255/255/255, shifts 16/8/0
            assertArrayEquals(byteArrayOf(0, 0, 0, 0, 32, 24, 0, 1, 0, 255.toByte(), 0, 255.toByte(), 0, 255.toByte(), 16, 8, 0, 0, 0, 0), setup[0])
            // encodings: see below
            val enc = java.nio.ByteBuffer.wrap(setup[1])
            assertEquals(2, enc.get().toInt()); enc.get(); assertEquals(6, enc.short.toInt())
            assertEquals(listOf(-239, -308, -223, 16, 1, 0), List(6) { enc.int })   // pointer picture, desktop size x2, ZRLE, copy rect, raw
            assertArrayEquals(byteArrayOf(3, 0, 0, 0, 0, 0, 0, 4, 0, 2), setup[2])               // whole screen, not incremental
            assertArrayEquals(byteArrayOf(3, 1, 0, 0, 0, 0, 0, 4, 0, 2), seen.poll(5, TimeUnit.SECONDS))   // then only changes
            assertEquals(0xFFFF0000.toInt(), client.frameBuffer.pixel(1, 0))          // bytes 0,0,255 = blue 0, green 0, red 255
            assertEquals(0xFF0080FF.toInt(), client.frameBuffer.pixel(2, 0))          // bytes 255,128,0 = blue 255, green 128, red 0
            client.close()
            assertEquals(RfbClient.Closed.BY_US, events.closed.poll(5, TimeUnit.SECONDS)?.first)
        }
    }

    private fun assertNotNull(x: Any?) = org.junit.Assert.assertNotNull(x)

    @Test
    fun `a wrong password is reported as one`() {
        val events = Events()
        Server { i, o ->
            o.str("RFB 003.008\n"); o.flush(); i.bytes(12)
            o.writeByte(1); o.writeByte(2); o.flush(); i.readUnsignedByte()
            o.write(challenge); o.flush(); i.bytes(16)
            o.writeInt(1); o.writeInt(10); o.str("wrong pass"); o.flush()
        }.use { server ->
            RfbClient("127.0.0.1", server.port, "nope", events).start()
            val (reason, detail) = events.closed.poll(5, TimeUnit.SECONDS)!!
            assertEquals(RfbClient.Closed.AUTH_FAILED, reason)
            assertTrue(detail, detail.contains("password"))
            assertTrue(events.connected.isEmpty())
        }
    }

    @Test
    fun `nothing listening is reported as that`() {
        val port = ServerSocket(0).use { it.localPort }
        val events = Events()
        RfbClient("127.0.0.1", port, "x", events, connectTimeoutMs = 1000).start()
        val (reason, detail) = events.closed.poll(5, TimeUnit.SECONDS)!!
        assertEquals(RfbClient.Closed.CONNECT_FAILED, reason)
        assertTrue(detail, detail.contains("127.0.0.1:$port"))
    }

    @Test
    fun `something that is not a vnc server is refused`() {
        val events = Events()
        Server { _, o -> o.str("HTTP/1.1 400\r\n"); o.flush() }.use { server ->
            RfbClient("127.0.0.1", server.port, "x", events).start()
            val (reason, detail) = events.closed.poll(5, TimeUnit.SECONDS)!!
            assertEquals(RfbClient.Closed.UNSUPPORTED, reason)
            assertTrue(detail, detail.contains("not a VNC server"))
        }
    }

    @Test
    fun `a server with no password at all works too`() {
        val events = Events()
        Server { i, o ->
            o.str("RFB 003.008\n"); o.flush(); i.bytes(12)
            o.writeByte(1); o.writeByte(1); o.flush(); assertEquals(1, i.readUnsignedByte())
            o.writeInt(0); o.flush()                       // 3.8 sends a result even for "none"
            assertEquals(1, i.readUnsignedByte())
            o.writeShort(2); o.writeShort(2); o.write(ByteArray(16)); o.writeInt(0); o.flush()
            i.bytes(20 + 4 + 24 + 10)
        }.use { server ->
            RfbClient("127.0.0.1", server.port, "", events).start()
            assertEquals("2x2 ", events.connected.poll(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `an old 3-3 server is handled`() {
        val events = Events()
        Server { i, o ->
            o.str("RFB 003.003\n"); o.flush()
            assertEquals("RFB 003.003\n", String(i.bytes(12), Charsets.US_ASCII))
            o.writeInt(2); o.write(challenge); o.flush()                       // 3.3: the type is a number, then the challenge
            assertArrayEquals(VncAuth.response("pw", challenge), i.bytes(16))
            o.writeInt(0); o.flush()
            assertEquals(1, i.readUnsignedByte())
            o.writeShort(3); o.writeShort(3); o.write(ByteArray(16)); o.writeInt(0); o.flush()
            i.bytes(20 + 4 + 24 + 10)
        }.use { server ->
            RfbClient("127.0.0.1", server.port, "pw", events).start()
            assertEquals("3x3 ", events.connected.poll(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `copy rect moves pixels and a desktop size message changes the size`() {
        val checked = CountDownLatch(1)
        val events = Events()
        val setup = mutableListOf<ByteArray>()
        Server { i, o ->
            handshake(i, o, "p", 4, 1, setup)
            o.update({ rect(0, 0, 2, 1, 0); write(byteArrayOf(0, 0, 100, 0, 0, 0, 50, 0)) },    // two pixels: red 100, then red 50
                { rect(2, 0, 2, 1, 1); writeShort(0); writeShort(0) })
            i.bytes(10)
            checked.await(5, TimeUnit.SECONDS)                 // the size change wipes the picture: wait until the test has looked at it
            o.update({ rect(0, 0, 6, 3, -223) })
            i.bytes(10)
        }.use { server ->
            val client = RfbClient("127.0.0.1", server.port, "p", events)
            client.start()
            events.connected.poll(5, TimeUnit.SECONDS)
            assertNotNull(events.frames.poll(5, TimeUnit.SECONDS))
            val seen = (0..3).map { (client.frameBuffer.pixel(it, 0) shr 16) and 0xFF }
            checked.countDown()
            assertEquals(listOf(100, 50, 100, 50), seen)
            assertEquals("6x3", events.resized.poll(5, TimeUnit.SECONDS))
            assertEquals(6, client.frameBuffer.width)
            assertEquals(3, client.frameBuffer.height)
            client.close()
        }
    }

    @Test
    fun `asking for another size goes through the screen the server described`() {
        val events = Events()
        val setup = mutableListOf<ByteArray>()
        val request = LinkedBlockingQueue<ByteArray>()
        Server { i, o ->
            handshake(i, o, "p", 800, 600, setup)
            o.update({
                rect(0, 0, 800, 600, -308)           // reason 0 (the server itself), status 0
                writeByte(1); write(ByteArray(3))
                writeInt(77); writeShort(0); writeShort(0); writeShort(800); writeShort(600); writeInt(0x1234)
            })
            request.add(i.messageOfType(251))          // SetDesktopSize with one screen (the client's own update requests may come first)
            o.update({
                rect(1, 0, 640, 360, -308)            // x = 1: we asked; y = 0: it worked
                writeByte(1); write(ByteArray(3))
                writeInt(77); writeShort(0); writeShort(0); writeShort(640); writeShort(360); writeInt(0x1234)
            })
            i.message()
        }.use { server ->
            val client = RfbClient("127.0.0.1", server.port, "p", events)
            assertFalse("not before the server says so", client.requestResize(640, 360))
            client.start()
            events.connected.poll(5, TimeUnit.SECONDS)
            assertNotNull(events.frames.poll(5, TimeUnit.SECONDS))
            assertTrue(client.canResize)
            assertTrue(events.resized.isEmpty())      // same size as before: nothing to report
            assertTrue(client.requestResize(640, 360))
            val b = java.nio.ByteBuffer.wrap(request.poll(5, TimeUnit.SECONDS)!!)
            assertEquals(251, b.get().toInt() and 0xFF); b.get()
            assertEquals(640, b.short.toInt()); assertEquals(360, b.short.toInt())
            assertEquals(1, b.get().toInt()); b.get()
            assertEquals(77, b.int)
            assertEquals(0, b.short.toInt()); assertEquals(0, b.short.toInt())
            assertEquals(640, b.short.toInt()); assertEquals(360, b.short.toInt())
            assertEquals(0x1234, b.int)
            assertEquals("640x360", events.resized.poll(5, TimeUnit.SECONDS))
            client.close()
        }
    }

    @Test
    fun `a refused resize leaves the size alone`() {
        val events = Events()
        val setup = mutableListOf<ByteArray>()
        Server { i, o ->
            handshake(i, o, "p", 800, 600, setup)
            o.update({
                rect(1, 1, 800, 600, -308)           // we asked (x = 1) and it failed (y = 1)
                writeByte(1); write(ByteArray(3)); writeInt(1); writeShort(0); writeShort(0); writeShort(800); writeShort(600); writeInt(0)
            })
            i.bytes(10)
        }.use { server ->
            val client = RfbClient("127.0.0.1", server.port, "p", events)
            client.start()
            events.connected.poll(5, TimeUnit.SECONDS)
            assertNotNull(events.frames.poll(5, TimeUnit.SECONDS))
            assertTrue(events.resized.isEmpty())
            client.close()
        }
    }

    @Test
    fun `input goes out as the protocol says`() {
        val events = Events()
        val setup = mutableListOf<ByteArray>()
        val got = LinkedBlockingQueue<ByteArray>()
        Server { i, o ->
            handshake(i, o, "p", 100, 100, setup)
            got.add(i.messageOfType(5))                          // pointer
            got.add(i.messageOfType(4))                          // key
            while (true) {
                val type = i.readUnsignedByte()
                if (type == 6) break
                if (type == 3) i.bytes(9) else throw AssertionError("unexpected client message $type")
            }
            i.bytes(3)
            val head = byteArrayOf(6, 0, 0, 0) + i.bytes(4)                                // cut text: type, 3 padding, length
            got.add(head + i.bytes(java.nio.ByteBuffer.wrap(head, 4, 4).int))
        }.use { server ->
            val client = RfbClient("127.0.0.1", server.port, "p", events)
            client.start()
            events.connected.poll(5, TimeUnit.SECONDS)
            client.pointer(300, 20, 5)
            client.key(0xFF0D, true)
            client.cutText("héllo")
            assertArrayEquals(byteArrayOf(5, 5, 1, 44, 0, 20), got.poll(5, TimeUnit.SECONDS))
            assertArrayEquals(byteArrayOf(4, 1, 0, 0, 0, 0, 0xFF.toByte(), 0x0D), got.poll(5, TimeUnit.SECONDS))
            assertArrayEquals(byteArrayOf(6, 0, 0, 0, 0, 0, 0, 5) + "héllo".toByteArray(Charsets.ISO_8859_1), got.poll(5, TimeUnit.SECONDS))
            client.close()
        }
    }

    @Test
    fun `sending never waits for the server`() {
        // The app's touch handlers call these on its main thread, where waiting for the network is forbidden (and would freeze the screen).
        val events = Events()
        val setup = mutableListOf<ByteArray>()
        val release = CountDownLatch(1)
        Server { i, o ->
            handshake(i, o, "p", 100, 100, setup)
            release.await(30, TimeUnit.SECONDS)                    // a server that has stopped reading
        }.use { server ->
            val client = RfbClient("127.0.0.1", server.port, "p", events)
            client.start()
            assertEquals("100x100 test desk", events.connected.poll(5, TimeUnit.SECONDS))
            val started = System.nanoTime()
            for (i in 0 until 600_000) {                            // far more than the socket's buffers hold
                client.key(0x61 + (i % 20), i % 2 == 0)
                client.pointer(i % 100, i % 50, i % 2)
            }
            val tookMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("sending blocked for ${tookMs}ms", tookMs < 5_000)
            release.countDown()
            client.close()
        }
    }

    @Test
    fun `close sends what was queued before it and the last pointer position survives merging`() {
        val events = Events()
        val setup = mutableListOf<ByteArray>()
        val received = LinkedBlockingQueue<List<ByteArray>>()
        Server { i, o ->
            handshake(i, o, "p", 800, 600, setup)
            val all = mutableListOf<ByteArray>()
            try {
                while (true) all.add(i.message())
            } catch (e: java.io.EOFException) {
                // the client closed: everything it sent is in [all]
            }
            received.add(all)
        }.use { server ->
            val client = RfbClient("127.0.0.1", server.port, "p", events)
            client.start()
            assertEquals("800x600 test desk", events.connected.poll(5, TimeUnit.SECONDS))
            for (i in 0 until 5_000) client.pointer(i % 800, i % 600, 0)     // a swipe: most of these may be merged
            client.pointer(123, 456, 1)                                      // button down
            client.key(0xFFE1, true)
            client.key(0xFFE1, false)                                        // a release right before the screen closes
            client.close()
            val all = received.poll(10, TimeUnit.SECONDS)!!
            assertEquals(RfbClient.Closed.BY_US, events.closed.poll(5, TimeUnit.SECONDS)?.first)
            val inputs = all.filter { (it[0].toInt() and 0xFF) == 4 || (it[0].toInt() and 0xFF) == 5 }
            val pointers = inputs.filter { (it[0].toInt() and 0xFF) == 5 }
            val last = pointers.last()
            assertEquals(1, last[1].toInt())
            assertEquals(123, ((last[2].toInt() and 0xFF) shl 8) or (last[3].toInt() and 0xFF))
            assertEquals(456, ((last[4].toInt() and 0xFF) shl 8) or (last[5].toInt() and 0xFF))
            val keys = inputs.filter { (it[0].toInt() and 0xFF) == 4 }
            assertEquals(listOf(1, 0), keys.map { it[1].toInt() })          // pressed, then released: both arrived before the connection ended
            assertEquals(inputs.last(), keys.last())                         // and in order: the release is the last thing sent
        }
    }

    @Test
    fun `bell colour map and clipboard messages are read past`() {
        val events = Events()
        val setup = mutableListOf<ByteArray>()
        Server { i, o ->
            handshake(i, o, "p", 4, 4, setup)
            o.writeByte(2)                                       // bell
            o.writeByte(1); o.writeByte(0); o.writeShort(0); o.writeShort(2); o.write(ByteArray(12))     // two colour map entries
            o.writeByte(3); o.write(ByteArray(3)); o.writeInt(4); o.str("copy")
            o.update({ rect(0, 0, 1, 1, 0); write(byteArrayOf(1, 2, 3, 0)) })
            i.bytes(10)
        }.use { server ->
            val client = RfbClient("127.0.0.1", server.port, "p", events)
            client.start()
            events.connected.poll(5, TimeUnit.SECONDS)
            assertEquals("copy", events.clipboard.poll(5, TimeUnit.SECONDS))
            assertNotNull(events.frames.poll(5, TimeUnit.SECONDS))
            assertEquals(0xFF030201.toInt(), client.frameBuffer.pixel(0, 0))
            client.close()
        }
    }

    @Test
    fun `a rectangle outside the screen ends the connection instead of crashing`() {
        val events = Events()
        val setup = mutableListOf<ByteArray>()
        Server { i, o ->
            handshake(i, o, "p", 2, 2, setup)
            o.update({ rect(1, 1, 2, 2, 0); write(ByteArray(16)) })
            Thread.sleep(200)
        }.use { server ->
            RfbClient("127.0.0.1", server.port, "p", events).start()
            val (reason, detail) = events.closed.poll(5, TimeUnit.SECONDS)!!
            assertEquals(RfbClient.Closed.UNSUPPORTED, reason)
            assertTrue(detail, detail.contains("outside"))
        }
    }

    @Test
    fun `losing the connection is reported`() {
        val events = Events()
        val setup = mutableListOf<ByteArray>()
        val done = CountDownLatch(1)
        Server { i, o ->
            handshake(i, o, "p", 2, 2, setup)
            done.countDown()
        }.use { server ->
            RfbClient("127.0.0.1", server.port, "p", events).start()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(RfbClient.Closed.LOST, events.closed.poll(5, TimeUnit.SECONDS)?.first)
        }
    }

    @Test
    fun `a zrle rectangle is inflated and drawn and the stream goes on across rectangles`() {
        val events = Events()
        val setup = mutableListOf<ByteArray>()
        val deflater = java.util.zip.Deflater()          // ONE stream for the whole connection, like a real server
        fun zrle(vararg tiles: ByteArray): ByteArray {
            val plain = tiles.fold(ByteArray(0)) { a, b -> a + b }
            deflater.setInput(plain)
            val out = ByteArray(plain.size + 64)
            val n = deflater.deflate(out, 0, out.size, java.util.zip.Deflater.SYNC_FLUSH)
            return out.copyOf(n)
        }
        val solidRed = byteArrayOf(1, 0, 0, 255.toByte())                   // sub-encoding 1: one colour (blue 0, green 0, red 255)
        val solidBlue = byteArrayOf(1, 255.toByte(), 0, 0)
        Server { i, o ->
            handshake(i, o, "p", 4, 2, setup)
            val first = zrle(solidRed)
            o.update({ rect(0, 0, 4, 2, 16); writeInt(first.size); write(first) })
            val second = zrle(solidBlue)                                    // the next rectangle continues the same zlib stream
            o.update({ rect(1, 1, 2, 1, 16); writeInt(second.size); write(second) })
            i.message(); i.message()
            runCatching { i.readUnsignedByte() }
        }.use { server ->
            val client = RfbClient("127.0.0.1", server.port, "p", events)
            client.start()
            events.connected.poll(5, TimeUnit.SECONDS)
            assertNotNull(events.frames.poll(5, TimeUnit.SECONDS))
            assertNotNull(events.frames.poll(5, TimeUnit.SECONDS))
            assertEquals(0xFFFF0000.toInt(), client.frameBuffer.pixel(0, 0))
            assertEquals(0xFFFF0000.toInt(), client.frameBuffer.pixel(3, 1))
            assertEquals(0xFF0000FF.toInt(), client.frameBuffer.pixel(1, 1))
            assertEquals(0xFF0000FF.toInt(), client.frameBuffer.pixel(2, 1))
            assertEquals(0xFFFF0000.toInt(), client.frameBuffer.pixel(0, 1))
            assertEquals(2L, client.updatesReceived)
            assertTrue(client.bytesReceived > 0)
            client.close()
        }
    }

    @Test
    fun `a broken zrle rectangle ends the connection with a reason`() {
        val events = Events()
        val setup = mutableListOf<ByteArray>()
        Server { i, o ->
            handshake(i, o, "p", 4, 2, setup)
            val garbage = byteArrayOf(1, 2, 3, 4, 5, 6)
            o.update({ rect(0, 0, 4, 2, 16); writeInt(garbage.size); write(garbage) })
            Thread.sleep(200)
        }.use { server ->
            RfbClient("127.0.0.1", server.port, "p", events).start()
            val (reason, detail) = events.closed.poll(5, TimeUnit.SECONDS)!!
            assertEquals(RfbClient.Closed.UNSUPPORTED, reason)
            assertTrue(detail, detail.contains("compressed picture"))
        }
    }

    @Test
    fun `the pointer picture is kept and its hidden pixels are transparent`() {
        val events = Events()
        val setup = mutableListOf<ByteArray>()
        Server { i, o ->
            handshake(i, o, "p", 8, 8, setup)
            // 2 x 2 pointer, active point (1, 0); pixels red, green / blue, white (bytes B G R X); mask: row 0 both drawn, row 1 only the first
            val pixels = byteArrayOf(0, 0, 255.toByte(), 0, 0, 255.toByte(), 0, 0, 255.toByte(), 0, 0, 0, 255.toByte(), 255.toByte(), 255.toByte(), 0)
            val mask = byteArrayOf(0b1100_0000.toByte(), 0b1000_0000.toByte())
            o.update({ rect(1, 0, 2, 2, -239); write(pixels); write(mask) })
            i.message()
            runCatching { i.readUnsignedByte() }
        }.use { server ->
            val client = RfbClient("127.0.0.1", server.port, "p", events)
            client.start()
            events.connected.poll(5, TimeUnit.SECONDS)
            assertNotNull(events.frames.poll(5, TimeUnit.SECONDS))
            val c = client.cursor!!
            assertEquals(2, c.width); assertEquals(2, c.height); assertEquals(1, c.hotX); assertEquals(0, c.hotY)
            assertEquals(listOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(), 0), c.argb.toList())    // the 4th pixel is masked out
            client.close()
        }
    }

    @Test
    fun `compression can be switched off while connected`() {
        val events = Events()
        val setup = mutableListOf<ByteArray>()
        val seen = LinkedBlockingQueue<ByteArray>()
        Server { i, o ->
            handshake(i, o, "p", 8, 8, setup)
            while (true) {
                val type = i.readUnsignedByte()
                if (type == 2) {                                   // SetEncodings
                    val head = i.bytes(3)
                    val count = ((head[1].toInt() and 0xFF) shl 8) or (head[2].toInt() and 0xFF)
                    seen.add(i.bytes(4 * count))
                    break
                }
                i.bytes(when (type) { 3 -> 9; 4 -> 7; 5 -> 5; else -> throw AssertionError("unexpected client message $type") })
            }
            runCatching { i.readUnsignedByte() }
        }.use { server ->
            val client = RfbClient("127.0.0.1", server.port, "p", events)
            client.start()
            events.connected.poll(5, TimeUnit.SECONDS)
            client.setCompression(false)
            val enc = java.nio.ByteBuffer.wrap(seen.poll(5, TimeUnit.SECONDS)!!)
            assertEquals(listOf(-239, -308, -223, 1, 0), List(5) { enc.int })        // no ZRLE any more
            client.close()
        }
    }
}
