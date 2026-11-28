package io.github.franc417.mesh.core.vnc

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * VNC's password check ("VncAuth"): the server sends 16 random bytes and the client sends them back encrypted with DES, the
 * key being the password (first 8 characters, padded with zeros) with the bits of every key byte in reverse order.
 * The password never crosses the connection. Weak by modern standards, which is why the desktop only listens on 127.0.0.1.
 */
object VncAuth {
    fun response(password: String, challenge: ByteArray): ByteArray {
        require(challenge.size == 16) { "a VNC challenge is 16 bytes" }
        val raw = password.toByteArray(Charsets.ISO_8859_1)
        val key = ByteArray(8) { i -> if (i < raw.size) reverseBits(raw[i].toInt() and 0xFF).toByte() else 0 }
        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DES"))
        return cipher.doFinal(challenge)   // two independent 8-byte blocks
    }

    fun reverseBits(value: Int): Int {
        var v = value and 0xFF
        var r = 0
        repeat(8) {
            r = (r shl 1) or (v and 1)
            v = v shr 1
        }
        return r
    }
}
