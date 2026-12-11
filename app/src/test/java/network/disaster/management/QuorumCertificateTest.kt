package network.disaster.management

import network.disaster.management.routing.QuorumElevationEngine
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/** A certificate whose slips have different expiries must verify against each slip's own expiry. */
class QuorumCertificateTest {

    private val secureRandom = SecureRandom()

    private fun engine(): QuorumElevationEngine {
        val gen = Ed25519KeyPairGenerator()
        gen.init(Ed25519KeyGenerationParameters(secureRandom))
        val pair = gen.generateKeyPair()
        return QuorumElevationEngine(
            (pair.private as Ed25519PrivateKeyParameters).encoded,
            (pair.public as Ed25519PublicKeyParameters).encoded
        )
    }

    @Test
    fun testCertificateWithDifferentExpiriesVerifies() {
        val engines = List(3) { engine() }
        val fileHash = ByteArray(32).also { secureRandom.nextBytes(it) }
        val now = System.currentTimeMillis()
        val slips = engines.mapIndexed { index, e ->
            e.createLocalEndorsement(fileHash, now + (index + 1) * 3600_000L)
        }
        val cert = engines[0].assembleQuorumCertificate(slips, fileHash)
        assertTrue("Mixed-expiry certificate must verify", engines[0].verifyQuorumCertificate(cert, fileHash))
    }

    @Test
    fun testTamperedSlipExpiryInvalidatesCertificate() {
        val engines = List(3) { engine() }
        val fileHash = ByteArray(32).also { secureRandom.nextBytes(it) }
        val now = System.currentTimeMillis()
        val slips = engines.mapIndexed { index, e ->
            e.createLocalEndorsement(fileHash, now + (index + 1) * 3600_000L)
        }.toMutableList()
        // Change the signed expiry after signing: verification must fail.
        slips[1] = slips[1].copy(expiry = slips[1].expiry + 1000L)
        val cert = engines[0].assembleQuorumCertificate(slips, fileHash)
        assertFalse("Tampered expiry must invalidate the slip", engines[0].verifyQuorumCertificate(cert, fileHash))
    }
}
