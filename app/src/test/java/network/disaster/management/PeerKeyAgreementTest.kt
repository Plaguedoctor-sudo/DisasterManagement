package network.disaster.management

import network.disaster.management.crypto.PeerKeyAgreement
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.fail
import org.junit.Test

/** Hybrid X25519 + ML-KEM-768 handshake with Ed25519 transcript binding. */
class PeerKeyAgreementTest {

    @Test
    fun testBothPeersDeriveTheSameBoundKey() {
        val alice = PeerKeyAgreement.generate()
        val bob = PeerKeyAgreement.generate()
        val sessionId = ByteArray(16) { (it + 7).toByte() }

        val pending = alice.initiate(sessionId)
        val initiation = PeerKeyAgreement.Initiation.parse(pending.initiation.serialize())

        val (acceptance, bobKey) = bob.respond(initiation)
        val wireAcceptance = PeerKeyAgreement.Acceptance.parse(acceptance.serialize())
        val aliceKey = alice.finish(pending, wireAcceptance, bob.identityPublic)

        assertArrayEquals(aliceKey, bobKey)
    }

    @Test
    fun testQrStringRoundTripDerivesSameKey() {
        val alice = PeerKeyAgreement.generate()
        val bob = PeerKeyAgreement.generate()
        val pending = alice.initiate(ByteArray(16) { 0x33 })

        val initQr = network.disaster.management.security.PairingManager
            .encodeInitiation(pending.initiation)
        val parsedInit = network.disaster.management.security.PairingManager.parseInitiation(initQr)
        val (acceptance, bobKey) = bob.respond(parsedInit)

        val accQr = network.disaster.management.security.PairingManager
            .encodeAcceptance(acceptance)
        val parsedAcc = network.disaster.management.security.PairingManager.parseAcceptance(accQr)
        val aliceKey = alice.finish(pending, parsedAcc, parsedAcc.identityPub)
        assertArrayEquals(bobKey, aliceKey)
    }

    @Test
    fun testTamperedTranscriptIsRejected() {
        val alice = PeerKeyAgreement.generate()
        val bob = PeerKeyAgreement.generate()
        val attacker = PeerKeyAgreement.generate()
        val pending = alice.initiate(ByteArray(16) { 0x42 })

        // A MITM rewrites the initiator's X25519 public key without a valid signature.
        val forged = pending.initiation.copy(
            xPub = ByteArray(32).also { attacker.identityPublic.copyInto(it) }
        )
        try {
            bob.respond(forged)
            fail("Rewritten transcript must be rejected")
        } catch (expected: PeerKeyAgreement.ProtocolException) {
            // expected
        }
    }

    @Test
    fun testAcceptanceFromUnexpectedIdentityIsRejected() {
        val alice = PeerKeyAgreement.generate()
        val bob = PeerKeyAgreement.generate()
        val stranger = PeerKeyAgreement.generate()
        val pending = alice.initiate(ByteArray(16) { 0x11 })
        val (acceptance, _) = bob.respond(pending.initiation)
        try {
            alice.finish(pending, acceptance, stranger.identityPublic)
            fail("Acceptance from an unexpected identity must be rejected")
        } catch (expected: PeerKeyAgreement.ProtocolException) {
            // expected
        }
    }
}
