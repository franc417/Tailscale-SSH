package io.github.franc417.mesh.core.vnc

/** What `meshphone share --lines` (running in Termux) printed: one `key=value` per line, see meshphone.py. */
data class PhoneShareReply(
    val ready: Boolean,
    val host: String = "",
    val port: Int = 0,
    val user: String = "",
    val password: String = "",
    /** Every address the other computer could use, the Tailscale one first. */
    val addresses: List<String> = emptyList(),
    /** "tailscale" (only your tailnet can reach it), "lan" (this Wi-Fi) or "any" (every network). */
    val via: String = "",
    val error: String = "",
    /** The Remote Desktop server is not installed yet; installing it is the cure. */
    val needsInstall: Boolean = false,
    /** Something older than this answered "stopped=true". */
    val stopped: Boolean = false,
) {
    /** The line to give the other computer: Windows Remote Desktop takes "address:port". */
    val connectTo: String get() = "$host:$port"

    companion object {
        /** Null when the text is not from `meshphone share` at all (an older meshphone, Termux's own error, nothing). */
        fun parse(text: String?): PhoneShareReply? {
            if (text.isNullOrBlank()) return null
            val fields = HashMap<String, String>()
            for (line in text.lineSequence()) {
                val eq = line.indexOf('=')
                if (eq > 0) fields[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
            }
            if (fields["stopped"] == "true") return PhoneShareReply(false, stopped = true)
            val ready = fields["ready"] ?: return null
            if (ready != "true") {
                return PhoneShareReply(false, error = fields["error"].orEmpty().ifBlank { "Sharing is not ready." }, needsInstall = fields["install"] == "true")
            }
            val port = fields["port"]?.toIntOrNull()?.takeIf { it in 1..65535 }
            val host = fields["host"].orEmpty()
            val user = fields["user"].orEmpty()
            val password = fields["password"].orEmpty()
            if (port == null || host.isEmpty() || user.isEmpty() || password.isEmpty()) {
                return PhoneShareReply(false, error = "meshphone answered, but without the address or the login: update it with git pull.")
            }
            val addresses = fields["addresses"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf(host) }
            return PhoneShareReply(true, host, port, user, password, addresses, fields["via"].orEmpty())
        }
    }
}
