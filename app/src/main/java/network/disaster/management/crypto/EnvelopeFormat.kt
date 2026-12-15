package network.disaster.management.crypto

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

object EnvelopeFormat {
    const val MAGIC_HEADER: Short = 0xD74E.toShort()
    const val PROTO_VERSION_TIER1: Byte = 0x04
    const val PROTO_VERSION_EMERGENCY: Byte = 0x05

    const val FLAG_ENCRYPTED: Byte = 0x01
    const val FLAG_EMERGENCY: Byte = 0x02
    const val FLAG_DELIVERY_ACK: Byte = 0x04
    const val FLAG_FILE_MANIFEST: Byte = 0x08
    const val FLAG_FILE_CHUNK: Byte = 0x10
    const val FLAG_NO_RELAY: Byte = 0x20

    const val TIER_S_SIZE = 4096

    /** Version-separated AAD domain so metadata cannot be spliced between protocol versions. */
    const val TIER1_AAD_DOMAIN = "DISASTER-MESH-TIER1-V1"

    /**
     * Canonical AAD covering every Tier-1 metadata field. Both sender and receiver must
     * build this from the same values; the old code authenticated only a constant string,
     * allowing attackers to alter sender/time/TTL/recipient tag without detection.
     */
    fun buildTier1Aad(
        hopLimit: Byte,
        creationEpoch: Long,
        ttlExpiry: Long,
        powDifficulty: Int,
        bundleId: ByteArray,
        rollingRecipientTag: ByteArray,
        ephemeralX25519Pub: ByteArray,
        mlKemCiphertext: ByteArray,
        nonce: ByteArray,
        bucketLength: Int,
        flags: Byte
    ): ByteArray {
        require(bundleId.size == 32) { "bundleId must be 32 bytes" }
        require(rollingRecipientTag.size == 16) { "recipient tag must be 16 bytes" }
        require(ephemeralX25519Pub.size == 32) { "X25519 field must be 32 bytes" }
        require(mlKemCiphertext.size == 1088) { "KEM field must be 1088 bytes" }
        require(nonce.size == 12) { "nonce must be 12 bytes" }

        val domain = TIER1_AAD_DOMAIN.toByteArray(Charsets.UTF_8)
        val canonicalFlags = (flags.toInt() or FLAG_ENCRYPTED.toInt()).toByte()
        val buffer = ByteBuffer.allocate(
            domain.size + 1 + 8 + 8 + 4 + 32 + 16 + 32 + 1088 + 12 + 4 + 1
        ).order(ByteOrder.BIG_ENDIAN)
        buffer.put(domain)
        buffer.put(hopLimit)
        buffer.putLong(creationEpoch)
        buffer.putLong(ttlExpiry)
        buffer.putInt(powDifficulty)
        buffer.put(bundleId)
        buffer.put(rollingRecipientTag)
        buffer.put(ephemeralX25519Pub)
        buffer.put(mlKemCiphertext)
        buffer.put(nonce)
        buffer.putInt(bucketLength)
        buffer.put(canonicalFlags)
        return buffer.array()
    }

    fun buildTier1Aad(env: Tier1Envelope): ByteArray = buildTier1Aad(
        hopLimit = env.hopLimit,
        creationEpoch = env.creationEpoch,
        ttlExpiry = env.ttlExpiry,
        powDifficulty = env.powDifficulty,
        bundleId = env.bundleId,
        rollingRecipientTag = env.rollingRecipientTag,
        ephemeralX25519Pub = env.ephemeralX25519Pub,
        mlKemCiphertext = env.mlKemCiphertext,
        nonce = env.nonce,
        bucketLength = env.bucketLength,
        flags = env.flags
    )

    data class Tier1Envelope(
        val hopLimit: Byte,
        val creationEpoch: Long,
        val ttlExpiry: Long,
        var powDifficulty: Int,
        var powNonce: Int,
        val bundleId: ByteArray,             // 32 bytes
        val rollingRecipientTag: ByteArray,  // 16 bytes
        val ephemeralX25519Pub: ByteArray,   // 32 bytes
        val mlKemCiphertext: ByteArray,      // 1088 bytes
        val nonce: ByteArray,                // 12 bytes
        val bucketLength: Int,               // 4 bytes
        val encryptedBody: ByteArray,        // 2864 bytes
        val macTag: ByteArray,               // 16 bytes
        val flags: Byte = FLAG_ENCRYPTED     // 1 byte flags
    )

    fun serializeTier1(env: Tier1Envelope): ByteArray {
        val buffer = ByteBuffer.allocate(TIER_S_SIZE).order(ByteOrder.BIG_ENDIAN)
        buffer.putShort(MAGIC_HEADER)
        buffer.put(PROTO_VERSION_TIER1)
        // Serialize the declared flags exactly. Callers are responsible for setting
        // FLAG_ENCRYPTED; the old unconditional OR hid logic errors from tests.
        buffer.put(env.flags)
        buffer.put(env.hopLimit)
        buffer.put(ByteArray(3))
        buffer.putLong(env.creationEpoch)
        buffer.putLong(env.ttlExpiry)
        buffer.putInt(env.powDifficulty)
        buffer.putInt(env.powNonce)
        buffer.put(env.bundleId)
        buffer.put(env.rollingRecipientTag)
        buffer.put(env.ephemeralX25519Pub)
        buffer.put(env.mlKemCiphertext)
        buffer.put(env.nonce)
        buffer.putInt(env.bucketLength)
        val bodyBytes = if (env.encryptedBody.size == 2864) env.encryptedBody else env.encryptedBody.copyOf(2864)
        buffer.put(bodyBytes)
        buffer.put(env.macTag)
        return buffer.array()
    }

    fun deserializeTier1(raw: ByteArray): Tier1Envelope? {
        if (raw.size != TIER_S_SIZE) return null
        return try {
            val buffer = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
            val magic = buffer.short
            if (magic != MAGIC_HEADER) return null
            val proto = buffer.get()
            if (proto != PROTO_VERSION_TIER1) return null
            val flags = buffer.get()
            val hopLimit = buffer.get()
            val pad = ByteArray(3)
            buffer.get(pad)
            val creationEpoch = buffer.long
            val ttlExpiry = buffer.long
            val powDifficulty = buffer.int
            val powNonce = buffer.int
            val bundleId = ByteArray(32).also { buffer.get(it) }
            val recipientTag = ByteArray(16).also { buffer.get(it) }
            val x25519 = ByteArray(32).also { buffer.get(it) }
            val mlKem = ByteArray(1088).also { buffer.get(it) }
            val nonce = ByteArray(12).also { buffer.get(it) }
            val bucketLength = buffer.int
            val body = ByteArray(2864).also { buffer.get(it) }
            val mac = ByteArray(16).also { buffer.get(it) }
            Tier1Envelope(
                hopLimit, creationEpoch, ttlExpiry, powDifficulty, powNonce,
                bundleId, recipientTag, x25519, mlKem, nonce, bucketLength, body, mac, flags
            )

        } catch (_: Exception) {
            null
        }
    }

    data class EmergencyEnvelope(
        val hopLimit: Byte,
        val ttlExpirySeconds: Int,
        val shortBundleId: ByteArray,        // 8 bytes
        val ephemeralX25519Pub: ByteArray,   // 32 bytes
        val nonce: ByteArray,                // 8 bytes
        val ciphertext: ByteArray,
        val poly1305Tag: ByteArray,          // 16-byte HMAC (group-key trust)
        val signature: ByteArray = ByteArray(64) // Ed25519 device-identity signature (trust anchor)
    )

    fun serializeEmergency(env: EmergencyEnvelope): ByteArray {
        require(env.ciphertext.size <= 65535) { "Emergency ciphertext exceeds maximum size (65535 bytes)" }
        // Header: 1B magic + 1B proto + 1B flags + 1B hopLimit + 4B ttl + 8B bundleId + 32B x25519 + 8B nonce + 2B cipherLen + cipher + 16B tag
        val total = 4 + 4 + 8 + 32 + 8 + 2 + env.ciphertext.size + 16 + 64
        val buffer = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        buffer.put(0xD7.toByte())
        buffer.put(PROTO_VERSION_EMERGENCY)
        buffer.put((FLAG_ENCRYPTED.toInt() or FLAG_EMERGENCY.toInt()).toByte())
        buffer.put(env.hopLimit)
        buffer.putInt(env.ttlExpirySeconds)
        buffer.put(env.shortBundleId)
        buffer.put(env.ephemeralX25519Pub)
        buffer.put(env.nonce)
        buffer.putShort(env.ciphertext.size.toShort())
        buffer.put(env.ciphertext)
        buffer.put(env.poly1305Tag)
        buffer.put(env.signature.copyOf(64))
        return buffer.array()
    }

    fun deserializeEmergency(raw: ByteArray): EmergencyEnvelope? {
        // Minimum valid frame: 4 + 4 + 8 + 32 + 8 + 2 + ciphertext + 16 + 64 = 138 bytes.
        if (raw.size < 138) return null
        return try {
            val buffer = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
            val magic = buffer.get()
            if (magic != 0xD7.toByte()) return null
            val proto = buffer.get()
            if (proto != PROTO_VERSION_EMERGENCY) return null
            val flags = buffer.get()
            val hopLimit = buffer.get()
            val ttl = buffer.int
            val bundleId = ByteArray(8).also { buffer.get(it) }
            val x25519 = ByteArray(32).also { buffer.get(it) }
            val nonce = ByteArray(8).also { buffer.get(it) }
            val cipherLen = buffer.short.toInt() and 0xFFFF
            if (buffer.remaining() < cipherLen + 16 + 64) return null
            val ciphertext = ByteArray(cipherLen).also { buffer.get(it) }
            val tag = ByteArray(16).also { buffer.get(it) }
            val signature = ByteArray(64).also { buffer.get(it) }
            EmergencyEnvelope(hopLimit, ttl, bundleId, x25519, nonce, ciphertext, tag, signature)
        } catch (_: Exception) {
            null
        }
    }

    fun solvePoW(rawEnvelope: ByteArray, targetDifficulty: Int): Int {
        if (rawEnvelope.size < 32) return 0
        val clone = rawEnvelope.clone()
        val buf = ByteBuffer.wrap(clone).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(0x018, targetDifficulty)
        val md = MessageDigest.getInstance("SHA-256")
        for (nonce in 0..Int.MAX_VALUE) {
            buf.putInt(0x01C, nonce)
            md.reset()
            // Hash the whole envelope so the proof binds the payload, not just the header.
            md.update(clone, 0, clone.size)
            val digest = md.digest()
            var leadingZeros = 0
            for (b in digest) {
                val v = b.toInt() and 0xFF
                if (v == 0) leadingZeros += 8
                else {
                    leadingZeros += Integer.numberOfLeadingZeros(v) - 24
                    break
                }
            }
            if (leadingZeros >= targetDifficulty) {
                return nonce
            }
        }
        return 0
    }
}
