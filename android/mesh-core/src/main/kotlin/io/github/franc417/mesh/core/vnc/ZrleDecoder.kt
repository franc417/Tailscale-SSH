package io.github.franc417.mesh.core.vnc

import java.io.IOException
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * The ZRLE picture encoding: the rectangle is cut into 64x64 tiles, each stored as raw pixels, one colour, a small palette (packed)
 * or runs, and the whole thing is zlib-compressed in ONE stream that lasts as long as the connection (so the inflater must live as long).
 * With our pixel format (32 bits, colours in the low three bytes) a "compressed pixel" is three bytes: blue, green, red.
 */
internal class ZrleDecoder {
    private val inflater = Inflater()
    private var plain = ByteArray(1 shl 16)
    private var pixels = IntArray(0)

    class Bad(message: String) : IOException(message)

    /** Decompresses [length] bytes of [compressed] and returns the picture of the [w] x [h] rectangle (row after row). */
    fun decode(compressed: ByteArray, length: Int, w: Int, h: Int): IntArray {
        val total = inflate(compressed, length)
        if (pixels.size < w * h) pixels = IntArray(w * h)
        val r = Reader(plain, total)
        var ty = 0
        while (ty < h) {
            val th = minOf(TILE, h - ty)
            var tx = 0
            while (tx < w) {
                tile(r, w, tx, ty, minOf(TILE, w - tx), th)
                tx += TILE
            }
            ty += TILE
        }
        return pixels
    }

    private fun inflate(compressed: ByteArray, length: Int): Int {
        inflater.setInput(compressed, 0, length)
        var total = 0
        try {
            while (true) {
                if (total == plain.size) plain = plain.copyOf(plain.size * 2)
                val n = inflater.inflate(plain, total, plain.size - total)
                total += n
                if (n == 0 && (inflater.needsInput() || inflater.finished())) break
                if (n == 0 && inflater.needsDictionary()) throw Bad("zlib wants a dictionary")
                if (total > MAX_PLAIN) throw Bad("a picture part that is too big")
            }
        } catch (e: DataFormatException) {
            throw Bad("the picture data was damaged (${e.message})")
        }
        return total
    }

    private fun tile(r: Reader, stride: Int, tx: Int, ty: Int, tw: Int, th: Int) {
        val sub = r.u8()
        val rle = sub and 0x80 != 0
        val size = sub and 0x7F
        val count = tw * th
        fun put(index: Int, argb: Int) {
            pixels[(ty + index / tw) * stride + tx + index % tw] = argb
        }
        when {
            !rle && size == 0 -> for (i in 0 until count) put(i, r.pixel())
            !rle && size == 1 -> {
                val c = r.pixel()
                for (i in 0 until count) put(i, c)
            }
            !rle && size in 2..16 -> {
                val palette = IntArray(size) { r.pixel() }
                val bits = if (size == 2) 1 else if (size <= 4) 2 else 4
                val mask = (1 shl bits) - 1
                for (row in 0 until th) {
                    var byte = 0
                    var left = 0
                    for (col in 0 until tw) {
                        if (left == 0) {
                            byte = r.u8()
                            left = 8
                        }
                        left -= bits
                        val index = (byte shr left) and mask
                        if (index >= size) throw Bad("a colour that is not in the palette")
                        put(row * tw + col, palette[index])
                    }
                }
            }
            rle && size == 0 -> {
                var i = 0
                while (i < count) {
                    val c = r.pixel()
                    val run = r.run()
                    if (i + run > count) throw Bad("a run that is longer than its tile")
                    for (k in 0 until run) put(i + k, c)
                    i += run
                }
            }
            rle && size >= 2 -> {
                val palette = IntArray(size) { r.pixel() }
                var i = 0
                while (i < count) {
                    val b = r.u8()
                    val index = b and 0x7F
                    if (index >= size) throw Bad("a colour that is not in the palette")
                    val run = if (b and 0x80 != 0) r.run() else 1
                    if (i + run > count) throw Bad("a run that is longer than its tile")
                    for (k in 0 until run) put(i + k, palette[index])
                    i += run
                }
            }
            else -> throw Bad("a tile type that does not exist ($sub)")
        }
    }

    private class Reader(val data: ByteArray, val end: Int) {
        var pos = 0

        fun u8(): Int {
            if (pos >= end) throw Bad("the picture data ended early")
            return data[pos++].toInt() and 0xFF
        }

        fun pixel(): Int {
            val b = u8()
            val g = u8()
            val red = u8()
            return OPAQUE or (red shl 16) or (g shl 8) or b
        }

        /** A run length: 1 plus the sum of bytes up to and including the first one below 255. */
        fun run(): Int {
            var n = 1
            while (true) {
                val b = u8()
                n += b
                if (b != 255) return n
                if (n > MAX_RUN) throw Bad("a run that is not believable")
            }
        }
    }

    companion object {
        private const val TILE = 64
        private const val OPAQUE = 0xFF000000.toInt()
        private const val MAX_PLAIN = 128 * 1024 * 1024
        private const val MAX_RUN = 64 * 64
    }
}

/** The mouse pointer as the server draws it: [argb] is [width] x [height] pixels, the active point is ([hotX], [hotY]). */
class CursorImage(val width: Int, val height: Int, val hotX: Int, val hotY: Int, val argb: IntArray)
