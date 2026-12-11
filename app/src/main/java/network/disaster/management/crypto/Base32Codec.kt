package network.disaster.management.crypto

/**
 * RFC 4648 Base32 codec. Extracted from the removed DNS-tunneling demo so the
 * encoding utility remains testable without keeping dead exfiltration code.
 */
object Base32Codec {
    private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz234567"

    fun toBase32(data: ByteArray): String {
        val out = StringBuilder()
        var buf = 0
        var bits = 0
        for (byte in data) {
            buf = (buf shl 8) or (byte.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                out.append(ALPHABET[(buf ushr (bits - 5)) and 0x1F])
                bits -= 5
            }
        }
        if (bits > 0) out.append(ALPHABET[(buf shl (5 - bits)) and 0x1F])
        return out.toString()
    }

    fun fromBase32(encoded: String): ByteArray {
        val clean = encoded.lowercase().trimEnd('=')
        val out = ArrayList<Byte>()
        var buf = 0
        var bits = 0
        for (c in clean) {
            val idx = ALPHABET.indexOf(c)
            if (idx < 0) continue
            buf = (buf shl 5) or idx
            bits += 5
            if (bits >= 8) {
                out.add(((buf ushr (bits - 8)) and 0xFF).toByte())
                bits -= 8
            }
        }
        return out.toByteArray()
    }
}
