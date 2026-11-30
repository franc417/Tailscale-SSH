package io.github.franc417.mesh.core.vnc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneShareReplyTest {
    @Test
    fun `a ready answer`() {
        val r = PhoneShareReply.parse("ready=true\nhost=100.1.2.3\nport=3390\nuser=mesh\npassword=abcd2345\naddresses=100.1.2.3,192.168.1.20\nvia=tailscale\ntailscale=connected\n")!!
        assertTrue(r.ready)
        assertEquals("100.1.2.3:3390", r.connectTo)
        assertEquals("mesh", r.user)
        assertEquals("abcd2345", r.password)
        assertEquals(listOf("100.1.2.3", "192.168.1.20"), r.addresses)
        assertEquals("tailscale", r.via)
    }

    @Test
    fun `the host is used when no address list comes`() {
        assertEquals(listOf("192.168.1.20"), PhoneShareReply.parse("ready=true\nhost=192.168.1.20\nport=3390\nuser=mesh\npassword=pw123456")!!.addresses)
    }

    @Test
    fun `not installed yet`() {
        val r = PhoneShareReply.parse("ready=false\ninstall=true\nerror=the Remote Desktop server is not installed yet: run  meshphone share --install")!!
        assertFalse(r.ready)
        assertTrue(r.needsInstall)
        assertTrue(r.error, r.error.contains("--install"))
    }

    @Test
    fun `another failure`() {
        val r = PhoneShareReply.parse("ready=false\nerror=this phone has no network address")!!
        assertFalse(r.ready)
        assertFalse(r.needsInstall)
        assertEquals("this phone has no network address", r.error)
    }

    @Test
    fun `stopped`() {
        assertTrue(PhoneShareReply.parse("stopped=true")!!.stopped)
    }

    @Test
    fun `a ready answer without the login is not trusted`() {
        for (text in listOf("ready=true\nhost=h\nport=3390\nuser=mesh", "ready=true\nport=3390\nuser=mesh\npassword=x", "ready=true\nhost=h\nport=0\nuser=mesh\npassword=x")) {
            assertFalse(text, PhoneShareReply.parse(text)!!.ready)
        }
    }

    @Test
    fun `text that is not from meshphone share is not an answer`() {
        assertNull(PhoneShareReply.parse(null))
        assertNull(PhoneShareReply.parse(""))
        assertNull(PhoneShareReply.parse("usage: meshphone [-h] {setup,gui,...}"))
        assertNull(PhoneShareReply.parse("bash: meshphone: command not found"))
    }
}
