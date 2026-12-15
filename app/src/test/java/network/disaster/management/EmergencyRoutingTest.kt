package network.disaster.management

import network.disaster.management.crypto.EnvelopeFormat
import network.disaster.management.crypto.EmergencyBeaconAuth
import network.disaster.management.crypto.HybridEngine
import network.disaster.management.model.MessageType
import network.disaster.management.routing.BundleStorageVault
import network.disaster.management.routing.TriPoolRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/**
 * Regression tests for the life-safety packet path.
 * Each test fails against the original code:
 *  - emergency beacons carried a random, unverified "Poly1305" tag;
 *  - group emergency frames (proto 0x04 + FLAG_EMERGENCY) were silently dropped.
 */
class EmergencyRoutingTest {

    private val secureRandom = SecureRandom()

    private class FakeVault : BundleStorageVault {
        var stored = 0
        override fun storeBundleWithSubkey(
            bundleId: ByteArray,
            poolType: String,
            payload: ByteArray
        ): Boolean {
            stored++
            return true
        }
    }

    private fun beacon(key: ByteArray, text: String, tag: ByteArray): EnvelopeFormat.EmergencyEnvelope {
        val env = EnvelopeFormat.EmergencyEnvelope(
            hopLimit = 15.toByte(),
            ttlExpirySeconds = 3600,
            shortBundleId = ByteArray(8).also { secureRandom.nextBytes(it) },
            ephemeralX25519Pub = ByteArray(32).also { secureRandom.nextBytes(it) },
            nonce = ByteArray(8).also { secureRandom.nextBytes(it) },
            ciphertext = text.toByteArray(Charsets.UTF_8),
            poly1305Tag = tag
        )
        return env.copy(poly1305Tag = EmergencyBeaconAuth.computeTag(key, env))
    }

    @Test
    fun testEmergencyBeaconMacIsVerified() {
        val key = ByteArray(32) { 0x07 }
        val env = beacon(key, "DISTRESS: trapped", ByteArray(16))
        assertTrue(EmergencyBeaconAuth.verify(key, env))

        // Serialize/deserialize must preserve authenticity.
        val roundTrip = EnvelopeFormat.deserializeEmergency(EnvelopeFormat.serializeEmergency(env))
        assertTrue(roundTrip != null)
        assertTrue(EmergencyBeaconAuth.verify(key, roundTrip!!))

        // Wrong key, tampered text, and a random tag must all be rejected.
        assertFalse(EmergencyBeaconAuth.verify(ByteArray(32) { 0x08 }, env))
        assertFalse(EmergencyBeaconAuth.verify(key, env.copy(ciphertext = "DISTRESS: safe".toByteArray(Charsets.UTF_8))))
        assertFalse(EmergencyBeaconAuth.verify(key, env.copy(poly1305Tag = ByteArray(16))))
    }

    @Test
    fun testForgedBeaconIsNotRenderedAsEmergencyAlert() {
        val key = ByteArray(32) { 0x07 }
        // Random tag: no party holding the key could have produced it.
        val forged = EnvelopeFormat.EmergencyEnvelope(
            hopLimit = 15.toByte(),
            ttlExpirySeconds = 3600,
            shortBundleId = ByteArray(8) { 0x01 },
            ephemeralX25519Pub = ByteArray(32) { 0x02 },
            nonce = ByteArray(8) { 0x03 },
            ciphertext = "FAKE ALERT".toByteArray(Charsets.UTF_8),
            poly1305Tag = ByteArray(16).also { secureRandom.nextBytes(it) }
        )
        val captured = mutableListOf<network.disaster.management.model.FeedMessage>()
        val router = TriPoolRouter(
            FakeVault(),
            ByteArray(16),
            messageSink = { captured.add(it) },
            groupKeyProvider = { listOf(key) }
        )

        router.processIngressPacket(EnvelopeFormat.serializeEmergency(forged))

        assertTrue("A forged beacon must never reach the feed", captured.isEmpty())
    }

    @Test
    fun testSignedBeaconIsAcceptedOnlyFromTrustedIdentity() {
        fun keypair(): Pair<ByteArray, ByteArray> {
            val gen = org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator()
            gen.init(org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters(secureRandom))
            val pair = gen.generateKeyPair()
            return Pair(
                (pair.private as org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters).encoded,
                (pair.public as org.bouncycastle.crypto.params.Ed25519PublicKeyParameters).encoded
            )
        }

        val (trustedPriv, trustedPub) = keypair()
        val (_, strangerPub) = keypair()
        val base = EnvelopeFormat.EmergencyEnvelope(
            hopLimit = 15.toByte(), ttlExpirySeconds = 3600,
            shortBundleId = ByteArray(8) { 0x09 }, ephemeralX25519Pub = ByteArray(32),
            nonce = ByteArray(8), ciphertext = "SOS: collapsed roof".toByteArray(Charsets.UTF_8),
            poly1305Tag = ByteArray(16)
        )
        val signed = base.copy(signature = EmergencyBeaconAuth.signWithIdentity(base, trustedPriv))
        val packet = EnvelopeFormat.serializeEmergency(signed)

        val trusted = mutableListOf<network.disaster.management.model.FeedMessage>()
        val trustedRouter = TriPoolRouter(FakeVault(), ByteArray(16),
            messageSink = { trusted.add(it) }, trustedSigners = { listOf(trustedPub) })
        trustedRouter.processIngressPacket(packet)
        org.junit.Assert.assertEquals(1, trusted.size)

        val untrusted = mutableListOf<network.disaster.management.model.FeedMessage>()
        val untrustedRouter = TriPoolRouter(FakeVault(), ByteArray(16),
            messageSink = { untrusted.add(it) }, trustedSigners = { listOf(strangerPub) })
        untrustedRouter.processIngressPacket(packet)
        assertTrue("A beacon from an untrusted identity must be dropped", untrusted.isEmpty())
    }

    @Test
    fun testAuthenticBeaconReachesFeed() {
        val key = ByteArray(32) { 0x07 }
        val signed = beacon(key, "DISTRESS: need evacuation", ByteArray(16))
        val captured = mutableListOf<network.disaster.management.model.FeedMessage>()
        val router = TriPoolRouter(
            FakeVault(),
            ByteArray(16),
            messageSink = { captured.add(it) },
            groupKeyProvider = { listOf(key) }
        )

        val verdict = router.processIngressPacket(EnvelopeFormat.serializeEmergency(signed))

        assertEquals(TriPoolRouter.RouteVerdict.ACCEPTED_POOL_A, verdict)
        assertEquals(1, captured.size)
        assertEquals("EMERGENCY BEACON", captured[0].senderName)
        assertTrue(captured[0].content.contains("need evacuation"))
    }

    @Test
    fun testTier1GroupEmergencyFrameIsNotDropped() {
        val key = ByteArray(32) { 0x09 }
        val now = 1_700_000_000_000L
        val json = org.json.JSONObject().apply {
            put("id", "EMG-123")
            put("groupId", "GROUP_FIRST_RESPONDERS")
            put("senderName", "Responder-1")
            put("content", "NEED IMMEDIATE EVACUATION")
            put("type", MessageType.EMERGENCY.name)
            put("timestamp", now)
            put("isEmergency", true)
        }.toString()

        val nonce = ByteArray(12).also { secureRandom.nextBytes(it) }
        val bundleId = ByteArray(32).also { secureRandom.nextBytes(it) }
        val x25519 = ByteArray(32).also { secureRandom.nextBytes(it) }
        val kem = ByteArray(1088)
        val diff = 2
        val flags = (EnvelopeFormat.FLAG_ENCRYPTED.toInt() or EnvelopeFormat.FLAG_EMERGENCY.toInt()).toByte()
        val aad = EnvelopeFormat.buildTier1Aad(
            hopLimit = 15.toByte(),
            creationEpoch = now,
            ttlExpiry = now + 72 * 3600 * 1000L,
            powDifficulty = diff,
            bundleId = bundleId,
            rollingRecipientTag = ByteArray(16),
            ephemeralX25519Pub = x25519,
            mlKemCiphertext = kem,
            nonce = nonce,
            bucketLength = 2864,
            flags = flags
        )
        val (ciphertext, macTag) = HybridEngine()
            .encryptPayloadTier1(key, nonce, aad, json.toByteArray(Charsets.UTF_8))
        val envelope = EnvelopeFormat.Tier1Envelope(
            hopLimit = 15.toByte(),
            creationEpoch = now,
            ttlExpiry = now + 72 * 3600 * 1000L,
            powDifficulty = diff,
            powNonce = 0,
            bundleId = bundleId,
            rollingRecipientTag = ByteArray(16),
            ephemeralX25519Pub = x25519,
            mlKemCiphertext = kem,
            nonce = nonce,
            bucketLength = ciphertext.size,
            encryptedBody = ciphertext,
            macTag = macTag,
            flags = flags
        )
        val packet = EnvelopeFormat.serializeTier1(envelope)

        val captured = mutableListOf<network.disaster.management.model.FeedMessage>()
        val router = TriPoolRouter(
            FakeVault(),
            ByteArray(16),
            messageSink = { captured.add(it) },
            groupKeyProvider = { listOf(key) }
        )

        val verdict = router.processIngressPacket(packet)

        assertEquals(TriPoolRouter.RouteVerdict.ACCEPTED_POOL_A, verdict)
        assertEquals("Group emergency alert was silently dropped", 1, captured.size)
        assertEquals("NEED IMMEDIATE EVACUATION", captured[0].content)
    }

    @Test(timeout = 5000)
    fun testMetadataTamperingInvalidatesTier1Decryption() {
        val key = ByteArray(32) { 0x09 }
        val nonce = ByteArray(12).also { secureRandom.nextBytes(it) }
        val bundleId = ByteArray(32).also { secureRandom.nextBytes(it) }
        val kem = ByteArray(1088)
        val text = "SENSITIVE FIELD REPORT"
        val aad = EnvelopeFormat.buildTier1Aad(
            hopLimit = 7.toByte(),
            creationEpoch = 1000L,
            ttlExpiry = 2000L,
            powDifficulty = 2,
            bundleId = bundleId,
            rollingRecipientTag = ByteArray(16),
            ephemeralX25519Pub = ByteArray(32),
            mlKemCiphertext = kem,
            nonce = nonce,
            bucketLength = 2864,
            flags = EnvelopeFormat.FLAG_ENCRYPTED
        )
        val (ciphertext, macTag) = HybridEngine()
            .encryptPayloadTier1(key, nonce, aad, text.toByteArray(Charsets.UTF_8))
        val goodEnvelope = EnvelopeFormat.Tier1Envelope(
            hopLimit = 7.toByte(),
            creationEpoch = 1000L,
            ttlExpiry = 2000L,
            powDifficulty = 2,
            powNonce = 0,
            bundleId = bundleId,
            rollingRecipientTag = ByteArray(16),
            ephemeralX25519Pub = ByteArray(32),
            mlKemCiphertext = kem,
            nonce = nonce,
            bucketLength = ciphertext.size,
            encryptedBody = ciphertext,
            macTag = macTag
        )
        val engine = HybridEngine()
        val plain = engine.decryptPayloadTier1(
            key, nonce, EnvelopeFormat.buildTier1Aad(goodEnvelope),
            ciphertext, macTag
        )
        assertEquals(text, String(plain!!, Charsets.UTF_8))

        // Changing ttlExpiry in the envelope changes the canonical AAD -> tag check fails.
        val tampered = goodEnvelope.copy(ttlExpiry = 9999L)
        val rejected = engine.decryptPayloadTier1(
            key, nonce, EnvelopeFormat.buildTier1Aad(tampered),
            ciphertext, macTag
        )
        assertFalse("Tampered metadata must invalidate decryption", rejected != null)
    }
}
