package io.github.franc417.mesh.core.vnc

import io.github.franc417.mesh.core.Mip
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VncAuthTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun `reverses the bits of every key byte`() {
        assertEquals(0x0E, VncAuth.reverseBits('p'.code))     // 0111 0000 -> 0000 1110
        assertEquals(0x80, VncAuth.reverseBits(0x01))
        assertEquals(0x00, VncAuth.reverseBits(0x00))
        assertEquals(0xFF, VncAuth.reverseBits(0xFF))
    }

    @Test
    fun `matches an answer made independently with openssl des-ecb`() {
        // key = "password" with each byte's bits reversed (0e86ceceeef64e26); challenge 00..0f; made with `openssl enc -des-ecb -nopad`
        val challenge = hex("000102030405060708090a0b0c0d0e0f")
        assertArrayEquals(hex("b866924125c8eebb9debc1db61c538e2"), VncAuth.response("password", challenge))
    }

    @Test
    fun `only the first eight characters count and a short password is padded with zeros`() {
        val c = ByteArray(16) { (it * 7).toByte() }
        assertArrayEquals(VncAuth.response("password", c), VncAuth.response("passwordEXTRA", c))
        assertArrayEquals(VncAuth.response("abc", c), VncAuth.response("abc\u0000\u0000\u0000\u0000\u0000", c))
        assertFalse(VncAuth.response("abc", c).contentEquals(VncAuth.response("abd", c)))
    }
}

class X11KeysTest {
    @Test
    fun `letters digits and punctuation`() {
        assertEquals('c'.code, X11Keys.forCode("KeyC"))
        assertEquals('7'.code, X11Keys.forCode("Digit7"))
        assertEquals('-'.code, X11Keys.forCode("Minus"))
        assertEquals(0x20, X11Keys.forCode("Space"))
    }

    @Test
    fun `special keys`() {
        assertEquals(0xFF0D, X11Keys.forCode("Enter"))
        assertEquals(0xFF1B, X11Keys.forCode("Escape"))
        assertEquals(0xFF51, X11Keys.forCode("ArrowLeft"))
        assertEquals(0xFFBE, X11Keys.forCode("F1"))
        assertEquals(0xFFC9, X11Keys.forCode("F12"))
        assertEquals(0xFFE1, X11Keys.forCode("ShiftLeft"))
        assertEquals(0xFFE3, X11Keys.forCode("ControlLeft"))
        assertEquals(0xFFE9, X11Keys.forCode("AltLeft"))
        assertEquals(0xFFEB, X11Keys.forCode("MetaLeft"))
        assertEquals(0xFFEB, X11Keys.forCode("Meta"))
        assertEquals(0xFF55, X11Keys.forCode("PgUp"))
        assertEquals(0xFFFF, X11Keys.forCode("Delete"))
    }

    @Test
    fun `unknown names have no key`() {
        assertNull(X11Keys.forCode("Nonsense"))
        assertNull(X11Keys.forCode(""))
    }

    @Test
    fun `typed characters`() {
        assertEquals('a'.code, X11Keys.forChar('a'.code))
        assertEquals('A'.code, X11Keys.forChar('A'.code))        // the server presses Shift for it
        assertEquals(0xE9, X11Keys.forChar('é'.code))            // Latin-1 is its own keysym
        assertEquals(0x01000000 + 0x20AC, X11Keys.forChar('€'.code))
        assertEquals(0x01000000 + 0x1F600, X11Keys.forChar(0x1F600))
        assertEquals(X11Keys.RETURN, X11Keys.forChar('\n'.code))
        assertEquals(X11Keys.TAB, X11Keys.forChar('\t'.code))
        assertNull(X11Keys.forChar(0x07))
        assertNull(X11Keys.forChar(0x85))
    }

    @Test
    fun `every key the on-screen keyboard can send has a keysym`() {
        val codes = ("ABC ArrowDown ArrowLeft ArrowRight ArrowUp Backquote Backslash Backspace BracketLeft BracketRight Comma Digit0 Digit1 Digit2 Digit3 " +
            "Digit4 Digit5 Digit6 Digit7 Digit8 Digit9 End Enter Equal Escape F10 F11 F12 Home Meta Minus PageDown PageUp Period PgDn PgUp PrintScreen Quote " +
            "Semicolon Slash Space Tab").split(" ").filter { it != "ABC" }
        for (c in codes) assertTrue("no keysym for $c", X11Keys.forCode(c) != null)
    }
}

class FrameBufferTest {
    private fun bgrx(vararg pixels: Triple<Int, Int, Int>): ByteArray =
        pixels.flatMap { (r, g, b) -> listOf(b.toByte(), g.toByte(), r.toByte(), 0) }.toByteArray()

    @Test
    fun `resize makes an opaque black screen that counts as changed`() {
        val fb = FrameBuffer()
        fb.resize(4, 3)
        assertEquals(4, fb.width)
        assertEquals(3, fb.height)
        assertEquals(0xFF000000.toInt(), fb.pixel(3, 2))
        var seen = ""
        assertTrue(fb.drain { _, stride, x, y, w, h -> seen = "$stride $x $y $w $h" })
        assertEquals("4 0 0 4 3", seen)
        assertFalse(fb.drain { _, _, _, _, _, _ -> })     // nothing new
    }

    @Test
    fun `server pixels are blue green red and become ARGB`() {
        val fb = FrameBuffer()
        fb.resize(4, 2)
        fb.drain { _, _, _, _, _, _ -> }
        assertTrue(fb.putBgrx(1, 1, 2, 1, bgrx(Triple(255, 0, 0), Triple(0, 128, 255))))
        assertEquals(0xFFFF0000.toInt(), fb.pixel(1, 1))
        assertEquals(0xFF0080FF.toInt(), fb.pixel(2, 1))
        var area = ""
        fb.drain { _, _, x, y, w, h -> area = "$x $y $w $h" }
        assertEquals("1 1 2 1", area)       // only what changed
    }

    @Test
    fun `changed areas are merged`() {
        val fb = FrameBuffer()
        fb.resize(10, 10)
        fb.drain { _, _, _, _, _, _ -> }
        fb.putBgrx(0, 0, 1, 1, bgrx(Triple(1, 2, 3)))
        fb.putBgrx(8, 7, 2, 3, ByteArray(24))
        var area = ""
        fb.drain { _, _, x, y, w, h -> area = "$x $y $w $h" }
        assertEquals("0 0 10 10", area)
    }

    @Test
    fun `rectangles outside the screen are refused`() {
        val fb = FrameBuffer()
        fb.resize(4, 4)
        assertFalse(fb.putBgrx(3, 3, 2, 2, ByteArray(16)))
        assertFalse(fb.putBgrx(0, 0, 2, 2, ByteArray(8)))        // too few bytes
        assertFalse(fb.copyRect(0, 0, 3, 3, 2, 2))
        assertFalse(fb.copyRect(-1, 0, 0, 0, 1, 1))
    }

    @Test
    fun `copy rect moves pixels even when the areas overlap`() {
        val fb = FrameBuffer()
        fb.resize(4, 1)
        fb.putBgrx(0, 0, 4, 1, bgrx(Triple(10, 0, 0), Triple(20, 0, 0), Triple(30, 0, 0), Triple(40, 0, 0)))
        assertTrue(fb.copyRect(0, 0, 1, 0, 3, 1))                // shift right by one
        assertEquals(listOf(10, 10, 20, 30), (0..3).map { (fb.pixel(it, 0) shr 16) and 0xFF })
        assertTrue(fb.copyRect(1, 0, 0, 0, 3, 1))                // and back left
        assertEquals(listOf(10, 20, 30, 30), (0..3).map { (fb.pixel(it, 0) shr 16) and 0xFF })
        fb.resize(2, 2)
        fb.putBgrx(0, 0, 2, 2, bgrx(Triple(1, 0, 0), Triple(2, 0, 0), Triple(3, 0, 0), Triple(4, 0, 0)))
        assertTrue(fb.copyRect(0, 0, 0, 1, 2, 1))                // down, vertically
        assertEquals(listOf(1, 2, 1, 2), listOf(fb.pixel(0, 0), fb.pixel(1, 0), fb.pixel(0, 1), fb.pixel(1, 1)).map { (it shr 16) and 0xFF })
    }

    @Test
    fun `read all hands over the whole picture and clears what was changed`() {
        val fb = FrameBuffer()
        assertFalse(fb.readAll { _, _, _ -> })               // nothing yet
        fb.resize(3, 2)
        fb.putBgrx(1, 1, 1, 1, bgrx(Triple(9, 8, 7)))
        var seen = ""
        assertTrue(fb.readAll { px, w, h -> seen = "$w $h ${px.size} ${Integer.toHexString(px[4])}" })
        assertEquals("3 2 6 ff090807", seen)
        assertFalse(fb.drain { _, _, _, _, _, _ -> })       // everything was handed over
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an absurd size is refused`() {
        FrameBuffer().resize(20000, 20000)
    }
}

class VncInputSinkTest {
    private class Recorder(override var width: Int = 800, override var height: Int = 600) : VncOutput {
        val calls = mutableListOf<String>()
        override fun pointer(x: Int, y: Int, buttons: Int) { calls.add("p $x $y $buttons") }
        override fun key(keysym: Int, down: Boolean) { calls.add("k ${Integer.toHexString(keysym)} ${if (down) "down" else "up"}") }
    }

    @Test
    fun `relative moves start in the middle and are clamped to the screen`() {
        val r = Recorder()
        val sink = VncInputSink(r)
        sink.move(10f, -20f)
        sink.move(-1000f, 1000f)
        assertEquals(listOf("p 410 280 0", "p 0 599 0"), r.calls)
    }

    @Test
    fun `speed scales the finger movement`() {
        val r = Recorder()
        val sink = VncInputSink(r) { 2f }
        sink.move(5f, 5f)
        assertEquals(listOf("p 410 310 0"), r.calls)
    }

    @Test
    fun `touch places the pointer by fraction`() {
        val r = Recorder()
        VncInputSink(r).moveAbs(0.5f, 1f)
        assertEquals(listOf("p 399 599 0"), r.calls)
    }

    @Test
    fun `buttons are held in the mask`() {
        val r = Recorder()
        val sink = VncInputSink(r)
        sink.button(Mip.BUTTON_LEFT, true)
        sink.move(1f, 0f)           // dragging: the button stays down
        sink.button(Mip.BUTTON_RIGHT, true)
        sink.button(Mip.BUTTON_LEFT, false)
        sink.button(Mip.BUTTON_RIGHT, false)
        sink.button(Mip.BUTTON_BACK, true)
        sink.button(Mip.BUTTON_FORWARD, true)     // no room in the mask: ignored
        assertEquals(listOf("p 400 300 1", "p 401 300 1", "p 401 300 5", "p 401 300 4", "p 401 300 0", "p 401 300 128"), r.calls)
    }

    @Test
    fun `scrolling clicks the wheel once per whole step and keeps the remainder`() {
        val r = Recorder()
        val sink = VncInputSink(r)
        sink.scroll(0.6f, 0f)
        assertTrue(r.calls.isEmpty())
        sink.scroll(0.6f, 0f)                      // 1.2 in total: one click up, 0.2 left over
        assertEquals(listOf("p 400 300 8", "p 400 300 0"), r.calls)
        r.calls.clear()
        sink.scroll(-2.3f, 0f)                     // 0.2 - 2.3 = -2.1: two clicks down
        assertEquals(listOf("p 400 300 16", "p 400 300 0", "p 400 300 16", "p 400 300 0"), r.calls)
        r.calls.clear()
        sink.scroll(0f, 1f)
        sink.scroll(0f, -1f)
        assertEquals(listOf("p 400 300 64", "p 400 300 0", "p 400 300 32", "p 400 300 0"), r.calls)
    }

    @Test
    fun `scrolling while a button is held keeps that button`() {
        val r = Recorder()
        val sink = VncInputSink(r)
        sink.button(Mip.BUTTON_LEFT, true)
        r.calls.clear()
        sink.scroll(1f, 0f)
        assertEquals(listOf("p 400 300 9", "p 400 300 1"), r.calls)
    }

    @Test
    fun `keys and typed text become keysyms`() {
        val r = Recorder()
        val sink = VncInputSink(r)
        sink.key("ControlLeft", true)
        sink.key("KeyC", true)
        sink.key("KeyC", false)
        sink.key("ControlLeft", false)
        sink.key("NoSuchKey", true)
        sink.text("Hi\n")
        assertEquals(
            listOf("k ffe3 down", "k 63 down", "k 63 up", "k ffe3 up", "k 48 down", "k 48 up", "k 69 down", "k 69 up", "k ff0d down", "k ff0d up"),
            r.calls,
        )
    }

    @Test
    fun `release all lets go of everything held`() {
        val r = Recorder()
        val sink = VncInputSink(r)
        sink.key("ShiftLeft", true)
        sink.button(Mip.BUTTON_LEFT, true)
        r.calls.clear()
        sink.releaseAll()
        assertEquals(listOf("k ffe1 up", "p 400 300 0"), r.calls)
        r.calls.clear()
        sink.releaseAll()
        assertTrue(r.calls.isEmpty())
    }
}
