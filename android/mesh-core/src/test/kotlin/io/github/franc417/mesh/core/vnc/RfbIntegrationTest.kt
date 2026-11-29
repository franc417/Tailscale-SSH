package io.github.franc417.mesh.core.vnc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Runs a REAL TigerVNC server (Xtigervnc, the one the phone's desktop uses) and drives it with this client over a real socket:
 * the login, the pixel format, the colours, a size change. Skipped where Xtigervnc, vncpasswd or xsetroot are not installed
 * (CI installs them: tigervnc-standalone-server, tigervnc-tools, x11-xserver-utils).
 */
class RfbIntegrationTest {

    private fun have(name: String): Boolean = try {
        val p = ProcessBuilder("sh", "-c", "command -v $name").redirectErrorStream(true).start()
        p.inputStream.readBytes()
        p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
    } catch (e: Exception) {
        false
    }

    private val canRun: Boolean by lazy { have("Xtigervnc") && have("vncpasswd") && have("xsetroot") }

    private class Events : RfbListener {
        val connected = LinkedBlockingQueue<String>()
        val resized = LinkedBlockingQueue<String>()
        val closed = LinkedBlockingQueue<Pair<RfbClient.Closed, String>>()
        override fun onConnected(width: Int, height: Int, name: String) { connected.add("${width}x$height") }
        override fun onFrame() {}
        override fun onResized(width: Int, height: Int) { resized.add("${width}x$height") }
        override fun onClosed(reason: RfbClient.Closed, detail: String) { closed.add(reason to detail) }
    }

    private class Server(val process: Process, val display: Int, val port: Int, val dir: File) {
        fun stop() {
            process.destroy()
            process.waitFor(5, TimeUnit.SECONDS)
            process.destroyForcibly()
            File("/tmp/.X$display-lock").delete()
            File("/tmp/.X11-unix/X$display").delete()
            dir.deleteRecursively()
        }
    }

    private fun startServer(password: String): Server {
        val dir = Files.createTempDirectory("mesh-vnc-it").toFile()
        val pw = ProcessBuilder("vncpasswd", "-f").redirectErrorStream(false).start()
        pw.outputStream.use { it.write((password + "\n").toByteArray()) }
        val passwdFile = File(dir, "passwd")
        passwdFile.writeBytes(pw.inputStream.readBytes())
        pw.waitFor(10, TimeUnit.SECONDS)
        passwdFile.setReadable(false, false)
        passwdFile.setReadable(true, true)
        val port = ServerSocket(0).use { it.localPort }
        val display = 80 + (port % 100)
        val process = ProcessBuilder(
            "Xtigervnc", ":$display", "-geometry", "800x600", "-depth", "24", "-rfbport", port.toString(), "-localhost",
            "-SecurityTypes", "VncAuth", "-PasswordFile", passwdFile.path, "-AlwaysShared",
        ).redirectErrorStream(true).redirectOutput(File(dir, "xvnc.log")).start()
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 300) }
                return Server(process, display, port, dir)
            } catch (e: Exception) {
                Thread.sleep(150)
            }
        }
        val log = File(dir, "xvnc.log").takeIf { it.exists() }?.readText().orEmpty()
        process.destroyForcibly()
        throw AssertionError("Xtigervnc did not start: $log")
    }

    private fun waitFor(timeoutMs: Long = 10_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }

    @Test
    fun `logs in to a real TigerVNC server sees its colours follows a resize and rejects a wrong password`() {
        // In CI (MESH_REQUIRE_INTEGRATION=1) a missing tool is a failure, never a silent pass.
        check(canRun || System.getenv("MESH_REQUIRE_INTEGRATION") != "1") { "the live VNC test is required here but Xtigervnc, vncpasswd or xsetroot is missing" }
        assumeTrue("needs Xtigervnc, vncpasswd and xsetroot", canRun)
        val server = startServer("mesh1234")
        try {
            val events = Events()
            val client = RfbClient("127.0.0.1", server.port, "mesh1234", events)
            client.start()
            assertEquals("800x600", events.connected.poll(10, TimeUnit.SECONDS))
            assertTrue(client.serverName, client.serverName.isNotEmpty())

            // The root window's colour shows up in the right channels (red stays red, not blue).
            assertEquals(0, ProcessBuilder("xsetroot", "-display", ":${server.display}", "-solid", "#ff8000").start().waitFor())
            assertTrue("the orange screen never arrived", waitFor { client.frameBuffer.pixel(10, 10) == 0xFFFF8000.toInt() })
            assertTrue(waitFor { client.frameBuffer.pixel(799, 599) == 0xFFFF8000.toInt() })

            // The server's pointer picture: a bare X server has none (it sends an empty one), a window manager sets the usual arrow.
            assertTrue(client.updatesReceived > 0 && client.bytesReceived > 0)
            val windowManager = if (have("marco")) ProcessBuilder("marco", "--display=:${server.display}", "--sm-disable").redirectErrorStream(true).redirectOutput(File(server.dir, "wm.log")).start() else null
            try {
                if (windowManager != null) {
                    var x = 100
                    // the server only learns the new arrow once the pointer has moved over the window manager's root window
                    assertTrue("no pointer picture from a real window manager's cursor", waitFor(15_000) { client.pointer(x, 100, 0); x = if (x == 100) 300 else 100; Thread.sleep(100); client.cursor != null })
                    val c = client.cursor!!
                    assertTrue("pointer ${c.width}x${c.height}", c.width in 8..128 && c.height in 8..128)
                    assertTrue(c.argb.any { (it ushr 24) == 0xFF } && c.argb.any { it == 0 })      // some pixels drawn, some see-through
                }
            } finally {
                windowManager?.destroyForcibly()
            }

            // Compressed (ZRLE, the default) and raw both give the same picture.
            client.setCompression(false)
            assertEquals(0, ProcessBuilder("xsetroot", "-display", ":${server.display}", "-solid", "#102030").start().waitFor())
            assertTrue("raw: the picture never changed", waitFor { client.frameBuffer.pixel(20, 20) == 0xFF102030.toInt() })
            client.setCompression(true)
            assertEquals(0, ProcessBuilder("xsetroot", "-display", ":${server.display}", "-solid", "#ff8000").start().waitFor())
            assertTrue("zrle: the picture never changed", waitFor { client.frameBuffer.pixel(20, 20) == 0xFFFF8000.toInt() })

            // The desktop can be made the phone's shape.
            assertTrue("the server never said it can resize", waitFor { client.canResize })
            assertTrue(client.requestResize(640, 288))
            assertEquals("640x288", events.resized.poll(10, TimeUnit.SECONDS))
            assertEquals(640, client.frameBuffer.width)
            assertEquals(288, client.frameBuffer.height)
            assertTrue("the picture after the resize never arrived", waitFor { client.frameBuffer.pixel(639, 287) == 0xFFFF8000.toInt() })

            // Input is accepted without the server dropping us.
            client.pointer(100, 100, 0)
            client.key(0x61, true)
            client.key(0x61, false)
            Thread.sleep(300)
            assertTrue(events.closed.isEmpty())
            client.close()
            assertEquals(RfbClient.Closed.BY_US, events.closed.poll(5, TimeUnit.SECONDS)?.first)

            val wrong = Events()
            RfbClient("127.0.0.1", server.port, "not-it", wrong).start()
            val rejected = wrong.closed.poll(10, TimeUnit.SECONDS)
            assertNotNull(rejected)
            assertEquals(RfbClient.Closed.AUTH_FAILED, rejected!!.first)
        } finally {
            server.stop()
        }
    }
}
