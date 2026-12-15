package network.disaster.management.crypto

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.params.*
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.pqc.crypto.mlkem.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Hybrid peer key agreement with transcript binding.
 *
 * Flow:
 *   Initiator -> responder: ephemeral X25519 public + ephemeral ML-KEM encapsulation
 *     public key + session id, signed with the initiator's Ed25519 identity.
 *   Responder -> initiator: its ephemeral X25519 public + ML-KEM ciphertext to the
 *     initiator's encapsulation key + the responder's identity, signed with its
 *     Ed25519 identity and covering the entire first message.
 *   Both sides derive HKDF-SHA256(X25519 secret || ML-KEM secret, salt=SHA256(transcript)).
 *
 * Transcript binding means a man-in-the-middle cannot swap any public value without
 * invalidating an Ed25519 signature. Both sides release the same 32-byte key only
 * after verifying the peer's identity signature over the transcript.
 *
 * NOTE: this is the protocol primitive. Wiring it into the QR pairing UI is separate.
 */
class PeerKeyAgreement(
    val identityPrivate: ByteArray,
    val identityPublic: ByteArray
) {
    data class Initiation(
        val identityPub: ByteArray,
        val xPub: ByteArray,
        val kemPub: ByteArray,
        val sessionId: ByteArray,
        val signature: ByteArray
    ) {
        fun serialize(): ByteArray = pack(identityPub, xPub, kemPub, sessionId, signature)
        companion object {
            fun parse(raw: ByteArray): Initiation {
                val p = unpack(raw, 5)
                return Initiation(p[0], p[1], p[2], p[3], p[4])
            }
        }
    }

    data class Acceptance(
        val identityPub: ByteArray,
        val xPub: ByteArray,
        val kemCiphertext: ByteArray,
        val signature: ByteArray
    ) {
        fun serialize(): ByteArray = pack(identityPub, xPub, kemCiphertext, signature)
        companion object {
            fun parse(raw: ByteArray): Acceptance {
                val p = unpack(raw, 4)
                return Acceptance(p[0], p[1], p[2], p[3])
            }
        }
    }

    /** Ephemeral secrets held by the initiator until the acceptance arrives. */
    class PendingInitiation internal constructor(
        val initiation: Initiation,
        internal val xPrivate: AsymmetricKeyParameter,
        internal val kemPrivate: AsymmetricKeyParameter
    )

    class ProtocolException(message: String) : SecurityException(message)

    companion object {
        private const val INFO = "DM-PEER-AGREEMENT-V1"

        fun generate(): PeerKeyAgreement {
            val random = SecureRandom()
            val ed = Ed25519KeyPairGenerator().apply {
                init(Ed25519KeyGenerationParameters(random))
            }.generateKeyPair()
            return PeerKeyAgreement(
                identityPrivate = (ed.private as Ed25519PrivateKeyParameters).encoded,
                identityPublic = (ed.public as Ed25519PublicKeyParameters).encoded
            )
        }

        private fun pack(vararg fields: ByteArray): ByteArray {
            val buf = ByteBuffer.allocate(fields.sumOf { it.size + 2 })
            for (field in fields) {
                buf.putShort(field.size.toShort())
                buf.put(field)
            }
            return buf.array()
        }

        private fun unpack(raw: ByteArray, count: Int): List<ByteArray> {
            val buf = ByteBuffer.wrap(raw)
            val out = mutableListOf<ByteArray>()
            repeat(count) {
                val len = buf.short.toInt() and 0xFFFF
                if (buf.remaining() < len) throw ProtocolException("Malformed handshake field")
                val field = ByteArray(len)
                buf.get(field)
                out.add(field)
            }
            if (buf.hasRemaining()) throw ProtocolException("Trailing bytes in handshake")
            return out
        }

        private fun transcript(vararg fields: ByteArray): ByteArray {
            val buf = ByteBuffer.allocate(fields.sumOf { it.size + 2 })
            for (field in fields) {
                buf.putShort(field.size.toShort())
                buf.put(field)
            }
            return buf.array()
        }

        private fun sign(payload: ByteArray, privateKey: ByteArray): ByteArray {
            val signer = Ed25519Signer()
            signer.init(true, Ed25519PrivateKeyParameters(privateKey, 0))
            signer.update(payload, 0, payload.size)
            return signer.generateSignature()
        }

        private fun verify(payload: ByteArray, signature: ByteArray, publicKey: ByteArray): Boolean = try {
            val verifier = Ed25519Signer()
            verifier.init(false, Ed25519PublicKeyParameters(publicKey, 0))
            verifier.update(payload, 0, payload.size)
            verifier.verifySignature(signature)
        } catch (_: Exception) {
            false
        }

        private fun derive(xSecret: ByteArray, kemSecret: ByteArray, transcript: ByteArray): ByteArray {
            val ikm = ByteArray(xSecret.size + kemSecret.size)
            System.arraycopy(xSecret, 0, ikm, 0, xSecret.size)
            System.arraycopy(kemSecret, 0, ikm, xSecret.size, kemSecret.size)
            val salt = MessageDigest.getInstance("SHA-256").digest(transcript)
            val hkdf = HKDFBytesGenerator(SHA256Digest())
            hkdf.init(HKDFParameters(ikm, salt, INFO.toByteArray(Charsets.UTF_8)))
            val key = ByteArray(32)
            hkdf.generateBytes(key, 0, 32)
            ikm.fill(0)
            return key
        }

        private fun xAgreement(priv: AsymmetricKeyParameter, pub: ByteArray): ByteArray {
            val agree = X25519Agreement()
            agree.init(priv)
            val secret = ByteArray(32)
            agree.calculateAgreement(X25519PublicKeyParameters(pub, 0), secret, 0)
            return secret
        }
    }

    fun initiate(sessionId: ByteArray): PendingInitiation {
        val random = SecureRandom()
        val x = X25519KeyPairGenerator().apply { init(X25519KeyGenerationParameters(random)) }
            .generateKeyPair()
        val kem = MLKEMKeyPairGenerator().apply {
            init(MLKEMKeyGenerationParameters(random, MLKEMParameters.ml_kem_768))
        }.generateKeyPair()

        val xPub = (x.public as X25519PublicKeyParameters).encoded
        val kemPub = (kem.public as MLKEMPublicKeyParameters).encoded
        val transcript = transcript(sessionId, identityPublic, xPub, kemPub)
        val initiation = Initiation(identityPublic, xPub, kemPub, sessionId, sign(transcript, identityPrivate))
        return PendingInitiation(initiation, x.private, kem.private)
    }

    fun respond(init: Initiation): Pair<Acceptance, ByteArray> {
        require(init.xPub.size == 32 && init.kemPub.size == 1184 && init.identityPub.size == 32) {
            throw ProtocolException("Invalid initiation fields")
        }
        val firstTranscript = transcript(init.sessionId, init.identityPub, init.xPub, init.kemPub)
        if (!verify(firstTranscript, init.signature, init.identityPub)) {
            throw ProtocolException("Initiator identity signature invalid")
        }

        val random = SecureRandom()
        val x = X25519KeyPairGenerator().apply { init(X25519KeyGenerationParameters(random)) }
            .generateKeyPair()
        val encapsulated = MLKEMGenerator(random)
            .generateEncapsulated(
                MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, init.kemPub)
            )
        val xPub = (x.public as X25519PublicKeyParameters).encoded

        val fullTranscript = transcript(firstTranscript, identityPublic, xPub, encapsulated.encapsulation)
        val acceptance = Acceptance(
            identityPublic, xPub, encapsulated.encapsulation,
            sign(fullTranscript, identityPrivate)
        )
        val xSecret = xAgreement(x.private, init.xPub)
        val key = derive(xSecret, encapsulated.secret, fullTranscript)
        xSecret.fill(0)
        encapsulated.secret.fill(0)
        return Pair(acceptance, key)
    }

    fun finish(pending: PendingInitiation, acceptance: Acceptance, peerIdentityPub: ByteArray): ByteArray {
        require(acceptance.xPub.size == 32 && acceptance.kemCiphertext.size == 1088 &&
            acceptance.identityPub.size == 32 && peerIdentityPub.contentEquals(acceptance.identityPub)) {
            throw ProtocolException("Invalid acceptance fields or unexpected peer identity")
        }
        val init = pending.initiation
        val firstTranscript = transcript(init.sessionId, init.identityPub, init.xPub, init.kemPub)
        val fullTranscript = transcript(
            firstTranscript, acceptance.identityPub, acceptance.xPub, acceptance.kemCiphertext
        )
        if (!verify(fullTranscript, acceptance.signature, peerIdentityPub)) {
            throw ProtocolException("Responder identity signature invalid")
        }
        val xSecret = xAgreement(pending.xPrivate, acceptance.xPub)
        val kemSecret = MLKEMExtractor(pending.kemPrivate as MLKEMPrivateKeyParameters)
            .extractSecret(acceptance.kemCiphertext)
        val key = derive(xSecret, kemSecret, fullTranscript)
        xSecret.fill(0)
        kemSecret.fill(0)
        return key
    }
}
