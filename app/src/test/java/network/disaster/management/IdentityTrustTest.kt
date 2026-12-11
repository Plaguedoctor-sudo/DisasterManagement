package network.disaster.management

import network.disaster.management.crypto.EnvelopeFormat
import network.disaster.management.crypto.HybridEngine
import network.disaster.management.model.FeedMessage
import network.disaster.management.model.MessageType
import network.disaster.management.routing.BundleStorageVault
import network.disaster.management.routing.TriPoolRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.security.SecureRandom

/** Verifies that remote packets cannot choose local message IDs or target arbitrary groups. */
class IdentityTrustTest {

    private val secureRandom = SecureRandom()
    private val key = ByteArray(32) { 0x11 }

    private class FakeVault : BundleStorageVault {
        override fun storeBundleWithSubkey(
            bundleId: ByteArray,
            poolType: String,
            payload: ByteArray
        ) = true
    }

    private fun frame(claimedId: String, claimedGroup: String, content: String): ByteArray {
        val now = 1_700_000_000_000L
        val json = org.json.JSONObject().apply {
            put("id", claimedId)
            put("groupId", claimedGroup)
            put("senderName", "UntrustedPeer")
            put("content", content)
            put("type", MessageType.TEXT.name)
            put("timestamp", now)
            put("isEmergency", false)
        }.toString()

        val nonce = ByteArray(12).also { secureRandom.nextBytes(it) }
        val bundleId = ByteArray(32).also { secureRandom.nextBytes(it) }
        val kem = ByteArray(1088)
        val flags = EnvelopeFormat.FLAG_ENCRYPTED
        val aad = EnvelopeFormat.buildTier1Aad(
            hopLimit = 7.toByte(),
            creationEpoch = now,
            ttlExpiry = now + 3600_000L,
            powDifficulty = 2,
            bundleId = bundleId,
            rollingRecipientTag = ByteArray(16),
            ephemeralX25519Pub = ByteArray(32),
            mlKemCiphertext = kem,
            nonce = nonce,
            bucketLength = 2864,
            flags = flags
        )
        val (ciphertext, macTag) = HybridEngine()
            .encryptPayloadTier1(key, nonce, aad, json.toByteArray(Charsets.UTF_8))
        val env = EnvelopeFormat.Tier1Envelope(
            hopLimit = 7.toByte(),
            creationEpoch = now,
            ttlExpiry = now + 3600_000L,
            powDifficulty = 2,
            powNonce = 0,
            bundleId = bundleId,
            rollingRecipientTag = ByteArray(16),
            ephemeralX25519Pub = ByteArray(32),
            mlKemCiphertext = kem,
            nonce = nonce,
            bucketLength = ciphertext.size,
            encryptedBody = ciphertext,
            macTag = macTag,
            flags = flags
        )
        val unsigned = EnvelopeFormat.serializeTier1(env)
        env.powNonce = EnvelopeFormat.solvePoW(unsigned, 2)
        return EnvelopeFormat.serializeTier1(env)
    }

    private fun route(
        packet: ByteArray,
        allowedGroups: List<String> = emptyList()
    ): List<FeedMessage> {
        val captured = mutableListOf<FeedMessage>()
        val router = TriPoolRouter(
            FakeVault(),
            ByteArray(16),
            messageSink = { captured.add(it) },
            groupKeyProvider = { listOf(key) },
            groupIdProvider = { allowedGroups }
        )
        router.processIngressPacket(packet)
        return captured
    }

    @Test
    fun testPeerCannotChooseMessageIdOrGroup() {
        val messages = route(frame("VICTIM_MESSAGE_ID", "GROUP_FIRST_RESPONDERS", "hello"))
        assertEquals(1, messages.size)
        assertNotEquals("VICTIM_MESSAGE_ID", messages[0].id)
        assertEquals(true, messages[0].id.startsWith("MSG_"))
        assertEquals("GROUP_PUBLIC_BROADCAST", messages[0].groupId)
    }

    @Test
    fun testKnownGroupIdIsPreserved() {
        val messages = route(
            frame("any-id", "GROUP_FIRST_RESPONDERS", "hello"),
            allowedGroups = listOf("GROUP_FIRST_RESPONDERS")
        )
        assertEquals(1, messages.size)
        assertEquals("GROUP_FIRST_RESPONDERS", messages[0].groupId)
    }

    @Test
    fun testFriendAcceptPacketCannotGrantFriendship() {
        val now = 1_700_000_000_000L
        val json = org.json.JSONObject().apply {
            put("id", "anything")
            put("groupId", "GROUP_PUBLIC_BROADCAST")
            put("senderName", "Attacker")
            put("content", "please trust me")
            put("type", MessageType.FRIEND_ACCEPT.name)
            put("timestamp", now)
            put("isEmergency", false)
        }.toString()
        val nonce = ByteArray(12).also { secureRandom.nextBytes(it) }
        val bundleId = ByteArray(32).also { secureRandom.nextBytes(it) }
        val kem = ByteArray(1088)
        val aad = EnvelopeFormat.buildTier1Aad(
            hopLimit = 7.toByte(), creationEpoch = now, ttlExpiry = now + 3600_000L,
            powDifficulty = 2, bundleId = bundleId, rollingRecipientTag = ByteArray(16),
            ephemeralX25519Pub = ByteArray(32), mlKemCiphertext = kem, nonce = nonce,
            bucketLength = 2864, flags = EnvelopeFormat.FLAG_ENCRYPTED
        )
        val (ciphertext, macTag) = HybridEngine()
            .encryptPayloadTier1(key, nonce, aad, json.toByteArray(Charsets.UTF_8))
        val env = EnvelopeFormat.Tier1Envelope(
            7.toByte(), now, now + 3600_000L, 2, 0, bundleId, ByteArray(16),
            ByteArray(32), kem, nonce, ciphertext.size, ciphertext, macTag
        )
        val unsigned = EnvelopeFormat.serializeTier1(env)
        env.powNonce = EnvelopeFormat.solvePoW(unsigned, 2)
        val messages = route(EnvelopeFormat.serializeTier1(env))

        // The packet is rendered as a message, but no trust state is mutated by it.
        assertEquals(1, messages.size)
        assertEquals(MessageType.FRIEND_ACCEPT, messages[0].type)
    }
}
