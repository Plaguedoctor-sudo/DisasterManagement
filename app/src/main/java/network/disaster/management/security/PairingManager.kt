package network.disaster.management.security

import android.content.Context
import network.disaster.management.crypto.PeerKeyAgreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import java.security.MessageDigest

/**
 * QR-driven pairing on top of [PeerKeyAgreement].
 *
 * Device A: beginPairing() -> shows INIT QR.
 * Device B: respondToInitiation(INIT QR) -> shows ACCEPT QR.
 * Device A: finishPairing(ACCEPT QR).
 * Both sides store the same session key and the peer's trusted identity; [channelKey]
 * is the symmetric key used by the existing group envelope encryption.
 */
object PairingManager {
    const val PREFIX_INIT = "DISASTER_PAIR_INIT:"
    const val PREFIX_ACC = "DISASTER_PAIR_ACC:"

    private const val PREFS = "dm_pairing_prefs"
    private const val KEY_PEER_ID = "paired_identity"
    private const val KEY_SESSION = "paired_session"

    private var local: PeerKeyAgreement? = null
    private var pending: PeerKeyAgreement.PendingInitiation? = null

    class PairingException(message: String) : SecurityException(message)

    private fun encode(data: ByteArray): String =
        java.util.Base64.getEncoder().withoutPadding().encodeToString(data)

    private fun decode(value: String): ByteArray =
        java.util.Base64.getDecoder().decode(value)

    fun encodeInitiation(init: PeerKeyAgreement.Initiation): String =
        PREFIX_INIT + encode(init.serialize())

    fun parseInitiation(qr: String): PeerKeyAgreement.Initiation {
        if (!qr.startsWith(PREFIX_INIT)) throw PairingException("Not a pairing initiation QR")
        return PeerKeyAgreement.Initiation.parse(decode(qr.removePrefix(PREFIX_INIT)))
    }

    fun encodeAcceptance(acceptance: PeerKeyAgreement.Acceptance): String =
        PREFIX_ACC + encode(acceptance.serialize())

    fun parseAcceptance(qr: String): PeerKeyAgreement.Acceptance {
        if (!qr.startsWith(PREFIX_ACC)) throw PairingException("Not a pairing acceptance QR")
        return PeerKeyAgreement.Acceptance.parse(decode(qr.removePrefix(PREFIX_ACC)))
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun localAgreement(context: Context): PeerKeyAgreement {
        val existing = local
        if (existing != null) return existing
        val id = DeviceIdentityManager.getOrCreate(context)
        return PeerKeyAgreement(id.privateKey, id.publicKey).also { local = it }
    }

    @Synchronized
    fun beginPairing(context: Context, sessionId: ByteArray = ByteArray(16).also {
        java.security.SecureRandom().nextBytes(it)
    }): String {
        val agreement = localAgreement(context)
        val started = agreement.initiate(sessionId)
        pending = started
        return PREFIX_INIT + encode(started.initiation.serialize())
    }

    @Synchronized
    fun respondToInitiation(context: Context, qr: String): String {
        if (!qr.startsWith(PREFIX_INIT)) throw PairingException("Not a pairing initiation QR")
        val initiation = parseInitiation(qr)
        val (acceptance, key) = localAgreement(context).respond(initiation)
        store(context, initiation.identityPub, key)
        return PREFIX_ACC + encode(acceptance.serialize())
    }

    @Synchronized
    fun finishPairing(context: Context, qr: String) {
        if (!qr.startsWith(PREFIX_ACC)) throw PairingException("Not a pairing acceptance QR")
        val started = pending ?: throw PairingException("No pairing in progress")
        val acceptance = parseAcceptance(qr)
        val key = localAgreement(context).finish(started, acceptance, acceptance.identityPub)
        store(context, acceptance.identityPub, key)
        pending = null
    }

    private fun store(context: Context, identityPub: ByteArray, sessionKey: ByteArray) {
        prefs(context).edit()
            .putString(KEY_PEER_ID, encode(identityPub))
            .putString(KEY_SESSION, encode(sessionKey))
            .commit()
        sessionKey.fill(0)
    }

    fun trustedPeerIdentity(context: Context): ByteArray? {
        val value = prefs(context).getString(KEY_PEER_ID, null) ?: return null
        return try { decode(value) } catch (_: Exception) { null }
    }

    /** Derives the channel key used by the existing ChaCha20-Poly1305 group envelopes. */
    fun channelKey(context: Context): ByteArray? {
        val value = prefs(context).getString(KEY_SESSION, null) ?: return null
        val session = try { decode(value) } catch (_: Exception) { return null }
        val hkdf = HKDFBytesGenerator(SHA256Digest())
        hkdf.init(HKDFParameters(session, null, "DM-CHANNEL-KEY-V1".toByteArray(Charsets.UTF_8)))
        val key = ByteArray(32)
        hkdf.generateBytes(key, 0, 32)
        return key
    }

    fun peerFingerprint(identityPub: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(identityPub)
            .take(4).joinToString("") { "%02X".format(it) }
}
