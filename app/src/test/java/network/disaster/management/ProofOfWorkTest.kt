package network.disaster.management

import network.disaster.management.crypto.EmergencyBeaconAuth
import network.disaster.management.crypto.EnvelopeFormat
import network.disaster.management.routing.BundleStorageVault
import network.disaster.management.routing.TriPoolRouter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/** The PoW proof must bind the entire envelope, and storage failures must not be reported as success. */
class ProofOfWorkTest {

    private val secureRandom = SecureRandom()

    private class Vault(private val succeeds: Boolean) : BundleStorageVault {
        override fun storeBundleWithSubkey(
            bundleId: ByteArray,
            poolType: String,
            payload: ByteArray
        ) = succeeds
    }

    private fun powEnvelope(difficulty: Int): EnvelopeFormat.Tier1Envelope {
        val env = EnvelopeFormat.Tier1Envelope(
            hopLimit = 7.toByte(),
            creationEpoch = 1_700_000_000_000L,
            ttlExpiry = 1_700_003_600_000L,
            powDifficulty = difficulty,
            powNonce = 0,
            bundleId = ByteArray(32).also { secureRandom.nextBytes(it) },
            rollingRecipientTag = ByteArray(16),
            ephemeralX25519Pub = ByteArray(32),
            mlKemCiphertext = ByteArray(1088),
            nonce = ByteArray(12),
            bucketLength = 2864,
            encryptedBody = ByteArray(2864).also { secureRandom.nextBytes(it) },
            macTag = ByteArray(16)
        )
        val unsigned = EnvelopeFormat.serializeTier1(env)
        env.powNonce = EnvelopeFormat.solvePoW(unsigned, difficulty)
        return env
    }

    @Test
    fun testPoWBindsWholeEnvelope() {
        // 16-bit difficulty makes an accidental pass after tampering ~1/65536.
        val difficulty = 16
        val router = TriPoolRouter(Vault(true), ByteArray(16), minimumPoWDifficulty = difficulty)
        val raw = EnvelopeFormat.serializeTier1(powEnvelope(difficulty))
        assertTrue("A correctly solved envelope must pass", router.verifyPoW(raw))

        val tampered = raw.clone()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0x01).toByte()
        assertFalse("Changing the last payload byte must invalidate the proof", router.verifyPoW(tampered))
    }

    @Test
    fun testPacketCannotDeclareZeroDifficulty() {
        val router = TriPoolRouter(Vault(true), ByteArray(16))
        val raw = EnvelopeFormat.serializeTier1(powEnvelope(0))
        assertFalse(router.verifyPoW(raw))
    }

    @Test
    fun testFailedVaultWriteIsNotReportedAsAccepted() {
        val router = TriPoolRouter(Vault(false), ByteArray(16))
        val raw = EnvelopeFormat.serializeTier1(powEnvelope(2))
        assertFalse("A failed store must be reported as DROPPED",
            router.processIngressPacket(raw) == TriPoolRouter.RouteVerdict.ACCEPTED_POOL_B)
    }

    @Test
    fun testReplayedBundleIsDropped() {
        val router = TriPoolRouter(Vault(true), ByteArray(16))
        val raw = EnvelopeFormat.serializeTier1(powEnvelope(2))
        org.junit.Assert.assertEquals(TriPoolRouter.RouteVerdict.ACCEPTED_POOL_B, router.processIngressPacket(raw))
        org.junit.Assert.assertEquals("A replayed bundle ID must be dropped",
            TriPoolRouter.RouteVerdict.DROPPED, router.processIngressPacket(raw))
    }

    @Test
    fun testExpiredPacketIsDroppedByTtlValidator() {
        val rejecting = TriPoolRouter(Vault(true), ByteArray(16), ttlValidator = { _, _ -> false })
        val accepting = TriPoolRouter(Vault(true), ByteArray(16), ttlValidator = { _, _ -> true })
        val raw = EnvelopeFormat.serializeTier1(powEnvelope(2))
        org.junit.Assert.assertEquals(TriPoolRouter.RouteVerdict.DROPPED, rejecting.processIngressPacket(raw))
        org.junit.Assert.assertEquals(TriPoolRouter.RouteVerdict.ACCEPTED_POOL_B, accepting.processIngressPacket(raw))
    }

    @Test
    fun testFailedEmergencyVaultWriteIsNotReportedAsAccepted() {
        val key = ByteArray(32) { 0x13 }
        val unsigned = EnvelopeFormat.EmergencyEnvelope(
            hopLimit = 15.toByte(),
            ttlExpirySeconds = 3600,
            shortBundleId = ByteArray(8),
            ephemeralX25519Pub = ByteArray(32),
            nonce = ByteArray(8),
            ciphertext = "HELP".toByteArray(Charsets.UTF_8),
            poly1305Tag = ByteArray(16)
        )
        val signed = unsigned.copy(poly1305Tag = EmergencyBeaconAuth.computeTag(key, unsigned))
        val router = TriPoolRouter(Vault(false), ByteArray(16))
        val verdict = router.processIngressPacket(EnvelopeFormat.serializeEmergency(signed))
        assertFalse(verdict == TriPoolRouter.RouteVerdict.ACCEPTED_POOL_A)
    }
}
