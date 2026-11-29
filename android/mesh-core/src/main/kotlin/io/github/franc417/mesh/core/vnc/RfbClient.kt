package io.github.franc417.mesh.core.vnc

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer

/** What the screen that shows the desktop wants to hear about. Called on the reader thread, never on the UI thread. */
interface RfbListener {
    fun onConnected(width: Int, height: Int, name: String)

    /** The picture changed: read it from [RfbClient.frameBuffer]. */
    fun onFrame()

    /** The desktop got another size (the server's choice, or the answer to [RfbClient.requestResize]). */
    fun onResized(width: Int, height: Int)

    fun onClipboard(text: String) {}

    /** The pointer's picture changed (read [RfbClient.cursor]). */
    fun onCursor() {}

    /** The connection is over; [detail] says why in words a person can read. */
    fun onClosed(reason: RfbClient.Closed, detail: String)
}

/** The few things the input side needs from a connection, so it can be tested without one. */
interface VncOutput {
    val width: Int
    val height: Int
    fun pointer(x: Int, y: Int, buttons: Int)
    fun key(keysym: Int, down: Boolean)
}

class RfbException(message: String, val reason: RfbClient.Closed) : IOException(message)

/**
 * A VNC (RFB 3.3 / 3.7 / 3.8) client for one desktop, plain Java sockets, no Android. It asks the server for 32-bit colour and
 * the simplest encodings (Raw and CopyRect, plus the two "the desktop changed size" ones). That costs nothing on 127.0.0.1 and
 * keeps both sides' CPU use low, which matters on a phone running the desktop in proot. The cursor is drawn by the server into the picture.
 */
class RfbClient(
    private val host: String,
    private val port: Int,
    private val password: String,
    private val listener: RfbListener,
    private val connectTimeoutMs: Int = 4000,
    useCompression: Boolean = true,
) : VncOutput {
    enum class Closed { BY_US, CONNECT_FAILED, AUTH_FAILED, UNSUPPORTED, LOST }

    val frameBuffer = FrameBuffer()

    @Volatile var serverName: String = ""
        private set

    /** The mouse pointer's picture, which Mesh draws itself at the finger's position (so it never waits for the server); null = hidden. */
    @Volatile var cursor: CursorImage? = null
        private set

    /** Picture updates and bytes received so far: the screen turns the change per second into "frames per second" and "KB per second". */
    @Volatile var updatesReceived: Long = 0
        private set
    @Volatile var bytesReceived: Long = 0
        private set

    @Volatile private var compression = useCompression
    private val zrle = ZrleDecoder()

    /** True once the server has said it can change the desktop size ([requestResize]). */
    @Volatile var canResize: Boolean = false
        private set

    override val width: Int get() = frameBuffer.width
    override val height: Int get() = frameBuffer.height

    private data class Screen(val id: Int, val flags: Int)

    @Volatile private var screens: List<Screen> = emptyList()
    @Volatile private var closing = false
    @Volatile private var socket: Socket? = null
    private var thread: Thread? = null

    // Everything that goes to the server goes through this queue and one writer thread. The callers are the screen's touch handlers, which
    // run on the app's main thread, where Android forbids network use (and a slow server must never freeze the screen).
    private val queueLock = java.util.concurrent.locks.ReentrantLock()
    private val queueChanged = queueLock.newCondition()
    private val queue = java.util.ArrayDeque<ByteArray>()
    private var writerDone = false          // no more messages are accepted; the writer finishes what is queued and closes the socket
    @Volatile private var writer: Thread? = null

    fun start() {
        val t = Thread({ run() }, "mesh-vnc")
        t.isDaemon = true
        thread = t
        t.start()
    }

    /** Ends the connection. What was already queued (a key release, a button up) is sent first; this never blocks on the network. */
    fun close() {
        closing = true
        val w = writer
        if (w == null) {
            closeSocket()
            return
        }
        queueLock.lock()
        try {
            writerDone = true
            queueChanged.signalAll()
        } finally {
            queueLock.unlock()
        }
        // If the server is not reading (so the writer is stuck), do not wait for it for ever.
        val guard = Thread({
            try {
                Thread.sleep(CLOSE_GRACE_MS)
            } catch (_: InterruptedException) {
            }
            closeSocket()
        }, "mesh-vnc-close")
        guard.isDaemon = true
        guard.start()
    }

    private fun closeSocket() {
        try {
            socket?.close()
        } catch (_: IOException) {
        }
    }

    // ----------------------------------------------------------------------------------------------- input

    override fun pointer(x: Int, y: Int, buttons: Int) {
        val b = ByteBuffer.allocate(6)
        b.put(5).put(buttons.toByte()).putShort(x.coerceIn(0, 65535).toShort()).putShort(y.coerceIn(0, 65535).toShort())
        send(b.array())
    }

    override fun key(keysym: Int, down: Boolean) {
        val b = ByteBuffer.allocate(8)
        b.put(4).put(if (down) 1 else 0).putShort(0).putInt(keysym)
        send(b.array())
    }

    /** Switches the compressed picture format (ZRLE) on or off while connected. Off = raw pixels, no work for the server, many more bytes. */
    fun setCompression(on: Boolean) {
        compression = on
        send(encodingsMessage())
    }

    private fun encodingsMessage(): ByteArray {
        val encodings = ArrayList<Int>()
        encodings.add(ENC_CURSOR)
        encodings.add(ENC_EXTENDED_DESKTOP_SIZE)
        encodings.add(ENC_DESKTOP_SIZE)
        if (compression) encodings.add(ENC_ZRLE)
        encodings.add(ENC_COPY_RECT)
        encodings.add(ENC_RAW)
        val e = ByteBuffer.allocate(4 + 4 * encodings.size)
        e.put(2).put(0).putShort(encodings.size.toShort())
        encodings.forEach { e.putInt(it) }
        return e.array()
    }

    fun cutText(text: String) {
        val bytes = text.take(MAX_CLIPBOARD).toByteArray(Charsets.ISO_8859_1)
        val b = ByteBuffer.allocate(8 + bytes.size)
        b.put(6).put(0).put(0).put(0).putInt(bytes.size).put(bytes)
        send(b.array())
    }

    /** Asks the server for a desktop of this size (it answers with [RfbListener.onResized]). False when the server cannot do that. */
    fun requestResize(width: Int, height: Int): Boolean {
        val screen = screens.firstOrNull() ?: return false
        if (!canResize || width !in 1..65535 || height !in 1..65535) return false
        val b = ByteBuffer.allocate(8 + 16)
        b.put(251.toByte()).put(0).putShort(width.toShort()).putShort(height.toShort()).put(1).put(0)
        b.putInt(screen.id).putShort(0).putShort(0).putShort(width.toShort()).putShort(height.toShort()).putInt(screen.flags)
        send(b.array())
        return true
    }

    /** Queues a message for the writer thread; returns at once. A pointer message replaces a queued one with the same buttons: only the newest position matters. */
    private fun send(bytes: ByteArray) {
        queueLock.lock()
        try {
            if (writerDone || queue.size >= MAX_QUEUED) return
            val last = queue.peekLast()
            if (last != null && isPointer(bytes) && isPointer(last) && last[1] == bytes[1]) queue.pollLast()
            queue.addLast(bytes)
            queueChanged.signalAll()
        } finally {
            queueLock.unlock()
        }
    }

    private fun isPointer(message: ByteArray) = message.size == 6 && message[0] == 5.toByte()

    /** The next message to write, waiting for one; null once [close] was called and everything queued has been taken. */
    private fun nextMessage(): ByteArray? {
        queueLock.lock()
        try {
            while (queue.isEmpty()) {
                if (writerDone) return null
                queueChanged.awaitUninterruptibly()
            }
            return queue.pollFirst()
        } finally {
            queueLock.unlock()
        }
    }

    private fun writeLoop(output: BufferedOutputStream) {
        try {
            while (true) {
                val message = nextMessage() ?: break
                output.write(message)
                if (queueIsEmpty()) output.flush()
            }
            output.flush()
        } catch (_: IOException) {
            // the reader thread notices the broken connection and reports it
        } finally {
            if (closing) closeSocket()
        }
    }

    private fun queueIsEmpty(): Boolean {
        queueLock.lock()
        try {
            return queue.isEmpty()
        } finally {
            queueLock.unlock()
        }
    }

    // ----------------------------------------------------------------------------------------------- the connection

    private fun run() {
        val s = Socket()
        socket = s
        try {
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(host, port), connectTimeoutMs)
            } catch (e: IOException) {
                if (closing) return finish(Closed.BY_US, "") else throw RfbException("Nothing answers at $host:$port: ${e.message ?: "connection refused"}", Closed.CONNECT_FAILED)
            }
            val counted = object : java.io.FilterInputStream(s.getInputStream()) {
                override fun read(): Int = super.read().also { if (it >= 0) bytesReceived++ }
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) bytesReceived += it }
            }
            val input = DataInputStream(BufferedInputStream(counted, 1 shl 16))
            val output = BufferedOutputStream(s.getOutputStream(), 1 shl 14)
            val w = Thread({ writeLoop(output) }, "mesh-vnc-write")
            w.isDaemon = true
            writer = w
            w.start()
            handshake(input)
            readLoop(input)
            finish(Closed.BY_US, "")           // the loop only ends by itself when close() was called
        } catch (e: RfbException) {
            finish(if (closing) Closed.BY_US else e.reason, e.message ?: "")
        } catch (e: IOException) {
            finish(if (closing) Closed.BY_US else Closed.LOST, "The desktop connection ended: ${e.message ?: "closed"}")
        } finally {
            // The reader is done: the writer has nothing left to say to this server.
            queueLock.lock()
            try {
                writerDone = true
                queueChanged.signalAll()
            } finally {
                queueLock.unlock()
            }
            // On a deliberate close() the writer still has to send what was queued (a key release, a mouse button up); it closes the socket
            // itself when it is done (or the close() timer does). Any other end of the connection closes it now.
            if (!closing || writer == null) {
                try {
                    s.close()
                } catch (_: IOException) {
                }
            }
        }
    }

    private var finished = false

    private fun finish(reason: Closed, detail: String) {
        synchronized(this) {
            if (finished) return
            finished = true
        }
        listener.onClosed(reason, detail)
    }

    private fun handshake(input: DataInputStream) {
        val versionBytes = ByteArray(12)
        input.readFully(versionBytes)
        val version = String(versionBytes, Charsets.US_ASCII)
        val m = Regex("""RFB (\d{3})\.(\d{3})\n""").matchEntire(version)
            ?: throw RfbException("That is not a VNC server (it said \"${version.trim().take(20)}\")", Closed.UNSUPPORTED)
        val serverMinor = m.groupValues[1].toInt() * 1000 + m.groupValues[2].toInt()
        val minor = when {
            serverMinor >= 3008 -> 8
            serverMinor >= 3007 -> 7
            else -> 3
        }
        send("RFB 003.00$minor\n".toByteArray(Charsets.US_ASCII))

        val type: Int
        if (minor == 3) {
            type = input.readInt()
            if (type == 0) throw RfbException("The server refused the connection: ${readReason(input)}", Closed.UNSUPPORTED)
        } else {
            val count = input.readUnsignedByte()
            if (count == 0) throw RfbException("The server refused the connection: ${readReason(input)}", Closed.UNSUPPORTED)
            val offered = ByteArray(count)
            input.readFully(offered)
            val has = offered.map { it.toInt() and 0xFF }
            type = when {
                2 in has -> 2
                1 in has -> 1
                else -> throw RfbException("This VNC server wants a kind of login Mesh does not know (offered: ${has.joinToString()}).", Closed.UNSUPPORTED)
            }
            send(byteArrayOf(type.toByte()))
        }
        when (type) {
            1 -> {}
            2 -> {
                val challenge = ByteArray(16)
                input.readFully(challenge)
                send(VncAuth.response(password, challenge))
            }
            else -> throw RfbException("This VNC server wants a kind of login Mesh does not know (type $type).", Closed.UNSUPPORTED)
        }
        if (type != 1 || minor >= 8) {
            if (input.readInt() != 0) {
                val why = if (minor >= 8) readReason(input) else ""
                throw RfbException("The desktop did not accept the password" + if (why.isNotBlank()) " ($why)" else "", Closed.AUTH_FAILED)
            }
        }
        send(byteArrayOf(1))   // ClientInit: share the desktop

        val width = input.readUnsignedShort()
        val height = input.readUnsignedShort()
        input.skipFully(16)    // the server's own pixel format: replaced below
        val nameLength = input.readInt()
        if (nameLength < 0 || nameLength > 4096) throw RfbException("The server sent a desktop name that is not believable.", Closed.UNSUPPORTED)
        val nameBytes = ByteArray(nameLength)
        input.readFully(nameBytes)
        serverName = String(nameBytes, Charsets.UTF_8)
        try {
            frameBuffer.resize(width, height)
        } catch (e: IllegalArgumentException) {
            throw RfbException(e.message ?: "Unusable desktop size", Closed.UNSUPPORTED)
        }

        // 32 bits per pixel, little endian, red<<16 | green<<8 | blue: a pixel is the bytes B, G, R, unused.
        send(byteArrayOf(0, 0, 0, 0, 32, 24, 0, 1, 0, 255.toByte(), 0, 255.toByte(), 0, 255.toByte(), 16, 8, 0, 0, 0, 0))
        send(encodingsMessage())
        requestUpdate(incremental = false)
        listener.onConnected(width, height, serverName)
    }

    private fun readReason(input: DataInputStream): String {
        val n = input.readInt()
        if (n < 0 || n > 4096) return ""
        val b = ByteArray(n)
        input.readFully(b)
        return String(b, Charsets.UTF_8)
    }

    private fun requestUpdate(incremental: Boolean) {
        val b = ByteBuffer.allocate(10)
        b.put(3).put(if (incremental) 1 else 0).putShort(0).putShort(0).putShort(minOf(frameBuffer.width, 65535).toShort()).putShort(minOf(frameBuffer.height, 65535).toShort())
        send(b.array())
    }

    private var raw = ByteArray(0)

    private fun readLoop(input: DataInputStream) {
        while (!closing) {
            when (val type = input.readUnsignedByte()) {
                0 -> readUpdate(input)
                1 -> {                                    // colour map: unused with true colour, but it has to be read
                    input.skipFully(1 + 2)
                    input.skipFully(6L * input.readUnsignedShort())
                }
                2 -> {}                                   // bell
                3 -> {
                    input.skipFully(3)
                    val length = input.readInt()
                    if (length < 0 || length > MAX_CLIPBOARD * 4) {
                        input.skipFully(Math.abs(length.toLong()).coerceAtMost(MAX_SKIP))     // extended clipboard or too long: not used
                    } else {
                        val b = ByteArray(length)
                        input.readFully(b)
                        listener.onClipboard(String(b, Charsets.ISO_8859_1))
                    }
                }
                else -> throw RfbException("The server sent a message Mesh does not know ($type).", Closed.UNSUPPORTED)
            }
        }
    }

    private fun readUpdate(input: DataInputStream) {
        input.skipFully(1)
        val rects = input.readUnsignedShort()
        repeat(rects) {
            val x = input.readUnsignedShort()
            val y = input.readUnsignedShort()
            val w = input.readUnsignedShort()
            val h = input.readUnsignedShort()
            when (val encoding = input.readInt()) {
                ENC_RAW -> {
                    val size = w * h * 4
                    if (size > MAX_RECT_BYTES) throw RfbException("The server sent a picture part that is too big.", Closed.UNSUPPORTED)
                    if (raw.size < size) raw = ByteArray(size)
                    input.readFully(raw, 0, size)
                    if (!frameBuffer.putBgrx(x, y, w, h, raw)) throw RfbException("The server drew outside the desktop.", Closed.UNSUPPORTED)
                }
                ENC_COPY_RECT -> {
                    val sx = input.readUnsignedShort()
                    val sy = input.readUnsignedShort()
                    if (!frameBuffer.copyRect(sx, sy, x, y, w, h)) throw RfbException("The server moved a part of the picture outside the desktop.", Closed.UNSUPPORTED)
                }
                ENC_ZRLE -> {
                    val length = input.readInt()
                    if (length < 0 || length > MAX_RECT_BYTES) throw RfbException("The server sent a picture part that is too big.", Closed.UNSUPPORTED)
                    if (raw.size < length) raw = ByteArray(length)
                    input.readFully(raw, 0, length)
                    try {
                        val decoded = zrle.decode(raw, length, w, h)
                        if (!frameBuffer.putArgb(x, y, w, h, decoded)) throw RfbException("The server drew outside the desktop.", Closed.UNSUPPORTED)
                    } catch (e: ZrleDecoder.Bad) {
                        throw RfbException("The server's compressed picture could not be read: ${e.message}", Closed.UNSUPPORTED)
                    }
                }
                ENC_CURSOR -> {
                    // x, y = the active point; the picture is w*h pixels in our format, then a bit mask of the pixels that are drawn
                    val maskBytes = ((w + 7) / 8) * h
                    if (w.toLong() * h * 4 + maskBytes > MAX_CURSOR_BYTES) throw RfbException("The server sent a pointer picture that is too big.", Closed.UNSUPPORTED)
                    val pixelBytes = ByteArray(w * h * 4)
                    input.readFully(pixelBytes)
                    val mask = ByteArray(maskBytes)
                    input.readFully(mask)
                    cursor = if (w == 0 || h == 0) null else buildCursor(x, y, w, h, pixelBytes, mask)
                    listener.onCursor()
                }
                ENC_DESKTOP_SIZE -> resized(w, h)
                ENC_EXTENDED_DESKTOP_SIZE -> {
                    val count = input.readUnsignedByte()
                    input.skipFully(3)
                    val list = ArrayList<Screen>(count)
                    repeat(count) {
                        val id = input.readInt()
                        input.skipFully(8)            // x, y, width, height of the screen
                        list.add(Screen(id, input.readInt()))
                    }
                    screens = list
                    canResize = true
                    // x is why it changed (1 = we asked), y is 0 when it worked
                    if (!(x == 1 && y != 0) && w > 0 && h > 0) resized(w, h)
                }
                else -> throw RfbException("The server used a picture format Mesh does not know ($encoding).", Closed.UNSUPPORTED)
            }
        }
        updatesReceived++
        listener.onFrame()
        requestUpdate(incremental = true)
    }

    private fun buildCursor(hotX: Int, hotY: Int, w: Int, h: Int, pixelBytes: ByteArray, mask: ByteArray): CursorImage {
        val argb = IntArray(w * h)
        val rowBytes = (w + 7) / 8
        for (row in 0 until h) {
            for (col in 0 until w) {
                val visible = (mask[row * rowBytes + col / 8].toInt() shr (7 - col % 8)) and 1 != 0
                if (!visible) continue
                val i = (row * w + col) * 4
                argb[row * w + col] = 0xFF000000.toInt() or ((pixelBytes[i + 2].toInt() and 0xFF) shl 16) or ((pixelBytes[i + 1].toInt() and 0xFF) shl 8) or (pixelBytes[i].toInt() and 0xFF)
            }
        }
        return CursorImage(w, h, hotX, hotY, argb)
    }

    private fun resized(w: Int, h: Int) {
        if (w == frameBuffer.width && h == frameBuffer.height) return
        try {
            frameBuffer.resize(w, h)
        } catch (e: IllegalArgumentException) {
            throw RfbException(e.message ?: "Unusable desktop size", Closed.UNSUPPORTED)
        }
        listener.onResized(w, h)
    }

    private fun DataInputStream.skipFully(count: Long) {
        var left = count
        val scratch = ByteArray(8192)
        while (left > 0) {
            val n = read(scratch, 0, minOf(left, scratch.size.toLong()).toInt())
            if (n < 0) throw java.io.EOFException()
            left -= n
        }
    }

    private fun DataInputStream.skipFully(count: Int) = skipFully(count.toLong())

    companion object {
        const val ENC_RAW = 0
        const val ENC_COPY_RECT = 1
        const val ENC_ZRLE = 16
        const val ENC_CURSOR = -239
        const val ENC_DESKTOP_SIZE = -223
        const val ENC_EXTENDED_DESKTOP_SIZE = -308
        private const val MAX_QUEUED = 20_000
        private const val CLOSE_GRACE_MS = 1_000L
        private const val MAX_RECT_BYTES = 64 * 1024 * 1024
        private const val MAX_CURSOR_BYTES = 4L * 1024 * 1024
        private const val MAX_CLIPBOARD = 262_144
        private const val MAX_SKIP = 64L * 1024 * 1024
    }
}
