package network.disaster.management

import network.disaster.management.security.TwoPersonIntegrityManager
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.junit.Assert.fail
import org.junit.Test
import java.security.SecureRandom

/** Two-person integrity must be bound to an authorized roster, not any two keypairs. */
class TpiRosterTest {

    private val random = SecureRandom()
    private val action = TwoPersonIntegrityManager.StrategicAction.PANIC_PHYSICAL_PURGE

    private fun keypair(): Pair<ByteArray, ByteArray> {
        val gen = Ed25519KeyPairGenerator()
        gen.init(Ed25519KeyGenerationParameters(random))
        val pair = gen.generateKeyPair()
        return Pair(
            (pair.private as Ed25519PrivateKeyParameters).encoded,
            (pair.public as Ed25519PublicKeyParameters).encoded
        )
    }

    @Test
    fun testTwoSelfGeneratedKeypairsCannotFormQuorum() {
        TwoPersonIntegrityManager.clearAuthorizedOfficers()
        val (privA, pubA) = keypair()
        val (privB, pubB) = keypair()
        val slipA = TwoPersonIntegrityManager.signEndorsement("ATTACKER_A", privA, pubA, action)
        val slipB = TwoPersonIntegrityManager.signEndorsement("ATTACKER_B", privB, pubB, action)
        try {
            TwoPersonIntegrityManager.verifyDualControlQuorum(slipA, slipB, action)
            fail("Unenrolled officers must not form a quorum")
        } catch (expected: TwoPersonIntegrityManager.TpiQuorumViolationException) {
            // expected
        }
    }

    @Test
    fun testEndorsementPublicKeyMustMatchSigningKey() {
        val (privA, _) = keypair()
        val (_, pubB) = keypair()
        try {
            TwoPersonIntegrityManager.signEndorsement("OFFICER", privA, pubB, action)
            fail("A claimed public key that does not match the signing key must be rejected")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }
}
