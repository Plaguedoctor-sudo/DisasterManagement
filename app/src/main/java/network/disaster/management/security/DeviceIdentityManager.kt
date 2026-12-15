package network.disaster.management.security

import android.content.Context
import android.util.Base64
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import java.security.SecureRandom

/**
 * A stable per-install Ed25519 identity. This is the trust anchor for signed SOS
 * beacons. Keys are stored in app-private SharedPreferences, NOT the Android
 * Keystore (Ed25519 is not supported there on all devices) — so this is a software
 * identity, not hardware-bound. Pair a peer by QR to learn its public key.
 */
object DeviceIdentityManager {
    data class DeviceIdentity(val publicKey: ByteArray, val privateKey: ByteArray)

    private const val PREFS = "dm_device_identity"
    private const val KEY_PUB = "ed25519_pub"
    private const val KEY_PRIV = "ed25519_priv"

    @Synchronized
    fun getOrCreate(context: Context): DeviceIdentity {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pub = prefs.getString(KEY_PUB, null)
        val priv = prefs.getString(KEY_PRIV, null)
        if (pub != null && priv != null) {
            return DeviceIdentity(decode(pub), decode(priv))
        }
        val gen = Ed25519KeyPairGenerator()
        gen.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val pair = gen.generateKeyPair()
        val identity = DeviceIdentity(
            publicKey = (pair.public as Ed25519PublicKeyParameters).encoded,
            privateKey = (pair.private as Ed25519PrivateKeyParameters).encoded
        )
        prefs.edit()
            .putString(KEY_PUB, encode(identity.publicKey))
            .putString(KEY_PRIV, encode(identity.privateKey))
            .commit()
        return identity
    }

    private fun encode(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun decode(value: String): ByteArray =
        Base64.decode(value, Base64.NO_WRAP)
}
