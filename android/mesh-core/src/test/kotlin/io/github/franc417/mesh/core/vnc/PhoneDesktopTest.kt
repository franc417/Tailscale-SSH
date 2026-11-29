package io.github.franc417.mesh.core.vnc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneDesktopReplyTest {
    @Test
    fun `a ready answer`() {
        val r = PhoneDesktopReply.parse("ready=true\nhost=127.0.0.1\nport=5901\nsecret=abcd2345\nsize=1600x720\ngui=MATE\n")!!
        assertTrue(r.ready)
        assertEquals("127.0.0.1", r.host)
        assertEquals(5901, r.port)
        assertEquals("abcd2345", r.secret)
        assertEquals("1600x720", r.size)
        assertEquals("MATE", r.gui)
    }

    @Test
    fun `not set up`() {
        val r = PhoneDesktopReply.parse("ready=false\nsetup=true\nerror=nothing is set up yet: run  meshphone setup\n")!!
        assertFalse(r.ready)
        assertTrue(r.needsSetup)
        assertTrue(r.error, r.error.contains("meshphone setup"))
    }

    @Test
    fun `a desktop that did not start`() {
        val r = PhoneDesktopReply.parse("ready=false\nsetup=false\nerror=the desktop did not answer in time (see  meshphone logs)")!!
        assertFalse(r.ready)
        assertFalse(r.needsSetup)
    }

    @Test
    fun `windows line endings and extra spaces are fine`() {
        val r = PhoneDesktopReply.parse("ready=true\r\nhost = 127.0.0.1\r\nport=5901\r\nsecret=pw123456\r\n")!!
        assertTrue(r.ready)
        assertEquals("pw123456", r.secret)
    }

    @Test
    fun `a ready answer missing the address or password is not trusted`() {
        for (text in listOf("ready=true\nhost=127.0.0.1\nsecret=x", "ready=true\nport=5901\nsecret=x", "ready=true\nhost=127.0.0.1\nport=5901", "ready=true\nhost=h\nport=99999\nsecret=x")) {
            val r = PhoneDesktopReply.parse(text)!!
            assertFalse(text, r.ready)
            assertTrue(text, r.needsSetup)
        }
    }

    @Test
    fun `text that is not from meshphone connect is not an answer`() {
        assertNull(PhoneDesktopReply.parse(null))
        assertNull(PhoneDesktopReply.parse(""))
        assertNull(PhoneDesktopReply.parse("bash: meshphone: command not found"))
        assertNull(PhoneDesktopReply.parse("usage: meshphone [-h] ..."))
    }

    @Test
    fun `a password containing an equals sign survives`() {
        assertEquals("ab=cd=ef", PhoneDesktopReply.parse("ready=true\nhost=h\nport=5901\nsecret=ab=cd=ef")!!.secret)
    }
}

class PhoneDesktopSizeTest {
    @Test
    fun `a 20 to 9 phone gets a 1600 by 720 desktop`() {
        assertEquals(1600 to 720, PhoneDesktopSize.forScreen(2400, 1080))
        assertEquals(1600 to 720, PhoneDesktopSize.forScreen(1080, 2400))       // portrait or landscape: the desktop is landscape
    }

    @Test
    fun `other shapes keep their shape`() {
        assertEquals(1600 to 900, PhoneDesktopSize.forScreen(1920, 1080))
        assertEquals(1600 to 1200, PhoneDesktopSize.forScreen(2000, 1500))
        val (w, h) = PhoneDesktopSize.forScreen(2640, 1200)!!
        assertEquals(1600, w)
        assertEquals(0, h % 2)
        assertEquals(2640.0 / 1200, w.toDouble() / h, 0.01)
    }

    @Test
    fun `a small screen is not scaled up`() {
        assertEquals(1280 to 720, PhoneDesktopSize.forScreen(1280, 720))
    }

    @Test
    fun `sizes are always even`() {
        for (w in listOf(2401, 2339, 1999)) {
            val (a, b) = PhoneDesktopSize.forScreen(w, 1081)!!
            assertEquals(0, a % 2)
            assertEquals(0, b % 2)
        }
    }

    @Test
    fun `nonsense gives nothing`() {
        assertNull(PhoneDesktopSize.forScreen(0, 1080))
        assertNull(PhoneDesktopSize.forScreen(2400, -1))
        assertNull(PhoneDesktopSize.forScreen(2400, 1080, longSide = 100))
    }
}
