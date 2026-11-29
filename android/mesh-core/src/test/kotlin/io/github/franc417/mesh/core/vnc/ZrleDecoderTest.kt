package io.github.franc417.mesh.core.vnc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.Deflater

class ZrleDecoderTest {
    private val deflater = Deflater()

    private fun squeeze(plain: ByteArray): ByteArray {
        deflater.setInput(plain)
        val out = ByteArray(plain.size + 64)
        return out.copyOf(deflater.deflate(out, 0, out.size, Deflater.SYNC_FLUSH))
    }

    /** One pixel as the server sends it: blue, green, red. */
    private fun px(r: Int, g: Int, b: Int) = byteArrayOf(b.toByte(), g.toByte(), r.toByte())

    private fun argb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun decode(d: ZrleDecoder, plain: ByteArray, w: Int, h: Int): IntArray {
        val z = squeeze(plain)
        return d.decode(z, z.size, w, h).copyOf(w * h)
    }

    @Test
    fun `raw tile`() {
        val plain = byteArrayOf(0) + px(1, 2, 3) + px(4, 5, 6) + px(7, 8, 9) + px(10, 11, 12)
        assertEquals(listOf(argb(1, 2, 3), argb(4, 5, 6), argb(7, 8, 9), argb(10, 11, 12)), decode(ZrleDecoder(), plain, 2, 2).toList())
    }

    @Test
    fun `solid tile`() {
        val out = decode(ZrleDecoder(), byteArrayOf(1) + px(9, 9, 9), 3, 2)
        assertTrue(out.all { it == argb(9, 9, 9) })
    }

    @Test
    fun `packed palette with two colours uses one bit per pixel and pads each row to a byte`() {
        // 3 x 2 tile, palette [red, blue]; row 0 = red blue red (101 -> blue is index 1: 010), row 1 = blue blue red (110)
        val plain = byteArrayOf(2) + px(255, 0, 0) + px(0, 0, 255) + byteArrayOf(0b0100_0000, 0b1100_0000.toByte())
        val red = argb(255, 0, 0)
        val blue = argb(0, 0, 255)
        assertEquals(listOf(red, blue, red, blue, blue, red), decode(ZrleDecoder(), plain, 3, 2).toList())
    }

    @Test
    fun `packed palette with five colours uses four bits per pixel`() {
        val colours = (0 until 5).map { px(it * 10, 0, 0) }
        val plain = byteArrayOf(5) + colours.reduce { a, b -> a + b } + byteArrayOf(0x04, 0x30)        // 4 x 1: indexes 0,4,3,0
        assertEquals(listOf(0, 4, 3, 0).map { argb(it * 10, 0, 0) }, decode(ZrleDecoder(), plain, 4, 1).toList())
    }

    @Test
    fun `plain run length tile`() {
        // 4 x 1: red x3 then blue x1; a run of 3 is written as 2
        val plain = byteArrayOf(128.toByte()) + px(255, 0, 0) + byteArrayOf(2) + px(0, 0, 255) + byteArrayOf(0)
        val red = argb(255, 0, 0)
        assertEquals(listOf(red, red, red, argb(0, 0, 255)), decode(ZrleDecoder(), plain, 4, 1).toList())
    }

    @Test
    fun `a long run is written with 255 bytes added up`() {
        // 64 x 8 = 512 pixels of one colour: 511 = 255 + 255 + 1
        val plain = byteArrayOf(128.toByte()) + px(1, 1, 1) + byteArrayOf(255.toByte(), 255.toByte(), 1)
        assertTrue(decode(ZrleDecoder(), plain, 64, 8).all { it == argb(1, 1, 1) })
    }

    @Test
    fun `palette run length tile`() {
        // 5 x 1, palette [red, blue]: index 0 with a run of 2 (0x80 | 0, run-1 = 1), then index 1 single, then index 0 run of 2
        val plain = byteArrayOf((128 + 2).toByte()) + px(255, 0, 0) + px(0, 0, 255) + byteArrayOf(0x80.toByte(), 1, 1, 0x80.toByte(), 1)
        val red = argb(255, 0, 0)
        val blue = argb(0, 0, 255)
        assertEquals(listOf(red, red, blue, red, red), decode(ZrleDecoder(), plain, 5, 1).toList())
    }

    @Test
    fun `a rectangle bigger than a tile is cut into 64 pixel tiles in reading order`() {
        // 70 x 66: four tiles (64x64, 6x64, 64x2, 6x2), each one solid colour
        val plain = byteArrayOf(1) + px(1, 0, 0) + byteArrayOf(1) + px(2, 0, 0) + byteArrayOf(1) + px(3, 0, 0) + byteArrayOf(1) + px(4, 0, 0)
        val out = decode(ZrleDecoder(), plain, 70, 66)
        assertEquals(argb(1, 0, 0), out[0])
        assertEquals(argb(1, 0, 0), out[63 * 70 + 63])
        assertEquals(argb(2, 0, 0), out[64])
        assertEquals(argb(2, 0, 0), out[63 * 70 + 69])
        assertEquals(argb(3, 0, 0), out[64 * 70])
        assertEquals(argb(4, 0, 0), out[65 * 70 + 69])
    }

    @Test
    fun `the zlib stream continues from one rectangle to the next`() {
        val d = ZrleDecoder()
        assertEquals(argb(5, 5, 5), decode(d, byteArrayOf(1) + px(5, 5, 5), 1, 1)[0])
        assertEquals(argb(6, 6, 6), decode(d, byteArrayOf(1) + px(6, 6, 6), 1, 1)[0])      // the same Deflater, so it only works with the same Inflater
    }

    @Test
    fun `damaged data is reported`() {
        val bad = listOf(
            byteArrayOf(0) + px(1, 2, 3),                                                  // raw tile of 2 pixels with 1 pixel of data
            byteArrayOf(129.toByte()),                                                     // run length tile with palette size 1: does not exist
            byteArrayOf(2) + px(1, 1, 1) + px(2, 2, 2) + byteArrayOf(0xFF.toByte()),       // a colour index that is not in the palette
            byteArrayOf(128.toByte()) + px(1, 1, 1) + byteArrayOf(9),                      // a run of 10 in a 2-pixel tile
        )
        for (plain in bad) {
            val z = squeeze(plain)
            try {
                ZrleDecoder().decode(z, z.size, 2, 1)
                throw AssertionError("accepted ${plain.toList()}")
            } catch (e: ZrleDecoder.Bad) {
            }
        }
        try {
            ZrleDecoder().decode(byteArrayOf(1, 2, 3, 4), 4, 2, 1)
            throw AssertionError("accepted garbage")
        } catch (e: ZrleDecoder.Bad) {
        }
    }
}
