package io.github.franc417.mesh.core.vnc

/** What `meshphone connect` (running in Termux) printed: one `key=value` per line, see meshphone.py. */
data class PhoneDesktopReply(
    val ready: Boolean,
    val host: String = "",
    val port: Int = 0,
    val secret: String = "",
    val size: String = "",
    val gui: String = "",
    /** Said in words a person can read when [ready] is false. */
    val error: String = "",
    /** True when the cure is to run the one-time setup (nothing installed yet, or no password saved). */
    val needsSetup: Boolean = false,
) {
    companion object {
        /** Null when the text is not from `meshphone connect` at all (Termux's own error, an old meshphone, nothing). */
        fun parse(text: String?): PhoneDesktopReply? {
            if (text.isNullOrBlank()) return null
            val fields = HashMap<String, String>()
            for (line in text.lineSequence()) {
                val eq = line.indexOf('=')
                if (eq > 0) fields[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
            }
            val ready = fields["ready"] ?: return null
            if (ready != "true") {
                return PhoneDesktopReply(false, error = fields["error"].orEmpty().ifBlank { "The desktop is not ready." }, needsSetup = fields["setup"] == "true")
            }
            val port = fields["port"]?.toIntOrNull()?.takeIf { it in 1..65535 }
            val host = fields["host"].orEmpty()
            val secret = fields["secret"].orEmpty()
            if (port == null || host.isEmpty() || secret.isEmpty()) {
                return PhoneDesktopReply(false, error = "meshphone answered, but without the address or the password: update it with git pull and run meshphone setup.", needsSetup = true)
            }
            return PhoneDesktopReply(true, host, port, secret, fields["size"].orEmpty(), fields["gui"].orEmpty())
        }
    }
}

/** The shape the phone's desktop should have: the phone screen's own, so there are no black bars and nothing is stretched. */
object PhoneDesktopSize {
    const val LONG_SIDE = 1600
    private const val MIN_SIDE = 320

    /** (width, height) in landscape, the long side at most [LONG_SIDE], both even; null for a screen size that makes no sense. */
    fun forScreen(screenWidth: Int, screenHeight: Int, longSide: Int = LONG_SIDE): Pair<Int, Int>? {
        if (screenWidth <= 0 || screenHeight <= 0 || longSide < MIN_SIDE) return null
        val long = maxOf(screenWidth, screenHeight).toDouble()
        val short = minOf(screenWidth, screenHeight).toDouble()
        val scale = minOf(1.0, longSide / long)
        val w = even(long * scale)
        val h = even(short * scale)
        if (h < MIN_SIDE / 2) return null
        return w to h
    }

    private fun even(v: Double): Int = (Math.round(v).toInt() / 2) * 2
}
