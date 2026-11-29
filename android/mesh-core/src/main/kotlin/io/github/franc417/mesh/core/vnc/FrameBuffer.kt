package io.github.franc417.mesh.core.vnc

/**
 * The remote screen as an array of ARGB pixels (alpha always opaque), written by the VNC reader thread and read by the
 * screen that draws it. Both sides take the same lock, and only the part that changed since the last [drain] is handed
 * over, so a small update costs a small copy.
 */
class FrameBuffer {
    private val lock = Any()
    private var pixels = IntArray(0)
    private var w = 0
    private var h = 0
    private var dirtyLeft = 0
    private var dirtyTop = 0
    private var dirtyRight = 0     // exclusive
    private var dirtyBottom = 0    // exclusive

    val width: Int get() = synchronized(lock) { w }
    val height: Int get() = synchronized(lock) { h }

    /** A new size: everything is black and the whole screen counts as changed. */
    fun resize(width: Int, height: Int) {
        require(width in 1..MAX_SIDE && height in 1..MAX_SIDE && width.toLong() * height <= MAX_PIXELS) { "screen size ${width}x$height is not usable" }
        synchronized(lock) {
            w = width
            h = height
            pixels = IntArray(width * height) { OPAQUE_BLACK }
            markDirty(0, 0, width, height)
        }
    }

    /** Stores a rectangle of the server's pixels, four bytes each in the order blue, green, red, unused. False if it does not fit the screen. */
    fun putBgrx(x: Int, y: Int, rw: Int, rh: Int, bytes: ByteArray): Boolean = synchronized(lock) {
        if (!fits(x, y, rw, rh) || bytes.size < rw * rh * 4) return false
        var src = 0
        for (row in 0 until rh) {
            var dst = (y + row) * w + x
            for (col in 0 until rw) {
                pixels[dst++] = OPAQUE_BLACK or (bytes[src].toInt() and 0xFF) or ((bytes[src + 1].toInt() and 0xFF) shl 8) or ((bytes[src + 2].toInt() and 0xFF) shl 16)
                src += 4
            }
        }
        markDirty(x, y, x + rw, y + rh)
        true
    }

    /** Stores a rectangle of ready ARGB pixels (row after row, [rw] wide). False if it does not fit the screen. */
    fun putArgb(x: Int, y: Int, rw: Int, rh: Int, argb: IntArray): Boolean = synchronized(lock) {
        if (!fits(x, y, rw, rh) || argb.size < rw * rh) return false
        for (row in 0 until rh) System.arraycopy(argb, row * rw, pixels, (y + row) * w + x, rw)
        markDirty(x, y, x + rw, y + rh)
        true
    }

    /** Copies the rectangle at ([sx], [sy]) to ([x], [y]) (the server scrolled or moved a window). Overlap is fine. */
    fun copyRect(sx: Int, sy: Int, x: Int, y: Int, rw: Int, rh: Int): Boolean = synchronized(lock) {
        if (!fits(sx, sy, rw, rh) || !fits(x, y, rw, rh)) return false
        val rows = if (y > sy) (rh - 1 downTo 0) else (0 until rh)     // copy in the order that never overwrites what is still to be read
        for (row in rows) System.arraycopy(pixels, (sy + row) * w + sx, pixels, (y + row) * w + x, rw)
        markDirty(x, y, x + rw, y + rh)
        true
    }

    /**
     * Hands the pixels that changed since the last call to [consume] (with the screen width, so it can be used as the
     * bitmap's stride) and forgets them. False when nothing changed. [consume] runs under the lock: keep it short.
     */
    fun drain(consume: (pixels: IntArray, stride: Int, x: Int, y: Int, width: Int, height: Int) -> Unit): Boolean = synchronized(lock) {
        if (dirtyRight <= dirtyLeft || dirtyBottom <= dirtyTop) return false
        consume(pixels, w, dirtyLeft, dirtyTop, dirtyRight - dirtyLeft, dirtyBottom - dirtyTop)
        dirtyLeft = 0
        dirtyTop = 0
        dirtyRight = 0
        dirtyBottom = 0
        true
    }

    /** The whole picture (for a new bitmap that has nothing yet); also counts as having drawn everything, so nothing is dirty afterwards. */
    fun readAll(consume: (pixels: IntArray, width: Int, height: Int) -> Unit): Boolean = synchronized(lock) {
        if (w <= 0 || h <= 0) return false
        consume(pixels, w, h)
        dirtyLeft = 0
        dirtyTop = 0
        dirtyRight = 0
        dirtyBottom = 0
        true
    }

    /** One pixel, for tests and for hit-testing; 0 outside the screen. */
    fun pixel(x: Int, y: Int): Int = synchronized(lock) { if (x in 0 until w && y in 0 until h) pixels[y * w + x] else 0 }

    private fun fits(x: Int, y: Int, rw: Int, rh: Int) = x >= 0 && y >= 0 && rw >= 0 && rh >= 0 && x + rw <= w && y + rh <= h

    private fun markDirty(l: Int, t: Int, r: Int, b: Int) {
        if (dirtyRight <= dirtyLeft || dirtyBottom <= dirtyTop) {
            dirtyLeft = l; dirtyTop = t; dirtyRight = r; dirtyBottom = b
        } else {
            dirtyLeft = minOf(dirtyLeft, l); dirtyTop = minOf(dirtyTop, t)
            dirtyRight = maxOf(dirtyRight, r); dirtyBottom = maxOf(dirtyBottom, b)
        }
    }

    companion object {
        const val OPAQUE_BLACK = 0xFF000000.toInt()
        const val MAX_SIDE = 16384
        const val MAX_PIXELS = 16_000_000L     // a 4000 x 4000 screen: more than a phone can use, and a limit on what a broken server can make us allocate
    }
}
