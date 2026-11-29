package io.github.franc417.mesh.core.vnc

import io.github.franc417.mesh.core.InputSink
import io.github.franc417.mesh.core.Mip

/**
 * Turns what the trackpad and keyboard views produce into VNC: the pointer is an absolute position plus the buttons held, so
 * relative moves are added up here; scrolling is the wheel "buttons"; keys and typed text are keysyms.
 *
 * [speed] is how many desktop pixels one pixel of finger movement is worth; the screen supplies it so the pointer follows the finger
 * at about the same pace whatever the desktop's size and zoom are.
 */
class VncInputSink(private val out: VncOutput, private val speed: () -> Float = { 1f }) : InputSink {
    private var x = 0f
    private var y = 0f
    private var placed = false          // false until the pointer has a position: it then starts in the middle of the desktop
    private var buttons = 0
    private var verticalCarry = 0f
    private var horizontalCarry = 0f
    private val pressed = LinkedHashSet<Int>()

    private fun place() {
        if (!placed) {
            placed = true
            x = out.width / 2f
            y = out.height / 2f
        }
        x = x.coerceIn(0f, (out.width - 1).coerceAtLeast(0).toFloat())
        y = y.coerceIn(0f, (out.height - 1).coerceAtLeast(0).toFloat())
    }

    /** Where the pointer is on the desktop (the middle until it has been moved), for drawing the pointer without waiting for the server. */
    @Synchronized
    fun position(): Pair<Int, Int> {
        place()
        return x.toInt() to y.toInt()
    }

    private fun send(mask: Int = buttons) = out.pointer(x.toInt(), y.toInt(), mask)

    @Synchronized
    override fun move(dx: Float, dy: Float) {
        place()
        val s = speed()
        x += dx * s
        y += dy * s
        place()
        send()
    }

    @Synchronized
    override fun moveAbs(x: Float, y: Float) {
        placed = true
        this.x = x.coerceIn(0f, 1f) * (out.width - 1).coerceAtLeast(0)
        this.y = y.coerceIn(0f, 1f) * (out.height - 1).coerceAtLeast(0)
        place()
        send()
    }

    @Synchronized
    override fun button(button: Int, down: Boolean) {
        val bit = when (button) {
            Mip.BUTTON_LEFT -> 1
            Mip.BUTTON_MIDDLE -> 2
            Mip.BUTTON_RIGHT -> 4
            Mip.BUTTON_BACK -> 128
            else -> return          // VNC's button mask has no room for "forward"
        }
        buttons = if (down) buttons or bit else buttons and bit.inv()
        place()
        send()
    }

    /** A positive [vertical] is the wheel turning up (the page moves down), as on the computer side; each whole step is one wheel click. */
    @Synchronized
    override fun scroll(vertical: Float, horizontal: Float) {
        place()
        verticalCarry += vertical
        horizontalCarry += horizontal
        var clicks = 0
        while (verticalCarry >= 1f && clicks < MAX_CLICKS) { wheel(WHEEL_UP); verticalCarry -= 1f; clicks++ }
        while (verticalCarry <= -1f && clicks < MAX_CLICKS) { wheel(WHEEL_DOWN); verticalCarry += 1f; clicks++ }
        while (horizontalCarry >= 1f && clicks < MAX_CLICKS) { wheel(WHEEL_RIGHT); horizontalCarry -= 1f; clicks++ }
        while (horizontalCarry <= -1f && clicks < MAX_CLICKS) { wheel(WHEEL_LEFT); horizontalCarry += 1f; clicks++ }
        if (clicks >= MAX_CLICKS) { verticalCarry = 0f; horizontalCarry = 0f }
    }

    private fun wheel(bit: Int) {
        send(buttons or bit)
        send(buttons)
    }

    @Synchronized
    override fun key(code: String, down: Boolean) {
        val keysym = X11Keys.forCode(code) ?: return
        if (down) pressed.add(keysym) else pressed.remove(keysym)
        out.key(keysym, down)
    }

    @Synchronized
    override fun text(text: String) {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            val keysym = X11Keys.forChar(cp) ?: continue
            out.key(keysym, true)
            out.key(keysym, false)
        }
    }

    /** Lets go of everything still held (keys, mouse buttons): used when the screen closes so nothing stays stuck on the desktop. */
    @Synchronized
    fun releaseAll() {
        for (keysym in pressed.toList()) out.key(keysym, false)
        pressed.clear()
        if (buttons != 0) {
            buttons = 0
            if (placed) send()
        }
    }

    companion object {
        const val WHEEL_UP = 8
        const val WHEEL_DOWN = 16
        const val WHEEL_LEFT = 32
        const val WHEEL_RIGHT = 64
        private const val MAX_CLICKS = 40
    }
}
