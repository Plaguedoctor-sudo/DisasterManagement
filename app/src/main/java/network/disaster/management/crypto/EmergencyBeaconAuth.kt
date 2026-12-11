package network.disaster.management.crypto

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Authentication for life-safety (Pool A) emergency beacons.
 *
 * The wire field is still called `poly1305Tag` for compatibility, but a real
 * HMAC-SHA256 (truncated to 128 bits) is computed over the whole beacon header
 * and ciphertext. Previously the field was filled with random bytes and never
 * verified, so any injected packet could forge an "EMERGENCY BEACON".
 *
 * NOTE: a MAC is only as trustworthy as its key. Until Phase 3 replaces the
 * shipped default group keys, a party who knows those keys can still compute a
 * valid tag. The verification machinery is established here; key secrecy is
 * completed in Phase 3/4.
 */
object EmergencyBeaconAuth {
    private const val TAG_LENGTH = 16
    private const val MAC_ALGORITHM = "HmacSHA256"
    private val DOMAIN = "DISASTER-EMERGENCY-BEACON-V1".toByteArray(Charsets.UTF_8)

    private fun canonicalMessage(env: EnvelopeFormat.EmergencyEnvelope): ByteArray {
        val cipher = env.ciphertext
        val buffer = ByteBuffer.allocate(DOMAIN.size + 1 + 4 + 8 + 32 + 8 + 2 + cipher.size)
            .order(ByteOrder.BIG_ENDIAN)
        buffer.put(DOMAIN)
        buffer.put(env.hopLimit)
        buffer.putInt(env.ttlExpirySeconds)
        buffer.put(env.shortBundleId)
        buffer.put(env.ephemeralX25519Pub)
        buffer.put(env.nonce)
        buffer.putShort(cipher.size.toShort())
        buffer.put(cipher)
        return buffer.array()
    }

    fun computeTag(key: ByteArray, env: EnvelopeFormat.EmergencyEnvelope): ByteArray {
        val mac = Mac.getInstance(MAC_ALGORITHM)
        mac.init(SecretKeySpec(key, MAC_ALGORITHM))
        val tag = mac.doFinal(canonicalMessage(env))
        return tag.copyOf(TAG_LENGTH)
    }

    fun verify(key: ByteArray, env: EnvelopeFormat.EmergencyEnvelope): Boolean {
        if (env.poly1305Tag.size != TAG_LENGTH) return false
        return MessageDigest.isEqual(computeTag(key, env), env.poly1305Tag)
    }
}
