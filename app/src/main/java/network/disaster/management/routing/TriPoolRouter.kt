package network.disaster.management.routing

import network.disaster.management.crypto.EnvelopeFormat
import network.disaster.management.crypto.EmergencyBeaconAuth
import network.disaster.management.storage.LowWearCryptoShredder
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

interface BundleStorageVault {
    fun storeBundleWithSubkey(bundleId: ByteArray, poolType: String, payload: ByteArray): Boolean

    /** Group secret keys known to this install. Never hardcoded or shipped. */
    fun getGroupSecretKeys(): List<ByteArray> = emptyList()

    /** Group IDs that may accept incoming messages. */
    fun getGroupIds(): List<String> = emptyList()
}

class TriPoolRouter(
    private val shredder: BundleStorageVault,
    private val localRecipientTag: ByteArray,
    // Test seams: production leaves these at their defaults. They let JVM tests exercise
    // the ingress decode path without an Android SQLite database.
    private val messageSink: ((network.disaster.management.model.FeedMessage) -> Unit)? = null,
    private val groupKeyProvider: () -> List<ByteArray> = { shredder.getGroupSecretKeys() },
    private val groupIdProvider: () -> List<String> = { shredder.getGroupIds() },
    private val minimumPoWDifficulty: Int = 2,
    /** Production supplies the consensus-time TTL check; tests can inject a fixed clock. */
    private val ttlValidator: (creationEpoch: Long, ttlExpiry: Long) -> Boolean = { _, _ -> true },
    /** Trust anchor: Ed25519 public keys of paired devices (plus this device). */
    private val trustedSigners: () -> List<ByteArray> = { emptyList() }
) {
    enum class RouteVerdict { ACCEPTED_POOL_A, ACCEPTED_POOL_B, ACCEPTED_POOL_C, DROPPED }

    /** Bounded replay cache: a packet ID is only accepted once within the replay window. */
    private val seenBundles = ConcurrentHashMap<String, Long>()

    private fun isReplay(bundleId: ByteArray): Boolean {
        val key = bundleId.joinToString("") { "%02X".format(it) }
        val now = System.currentTimeMillis()
        if (seenBundles.size > MAX_REPLAY_ENTRIES) {
            seenBundles.entries.removeIf { now - it.value >= REPLAY_WINDOW_MS }
        }
        val previous = seenBundles.putIfAbsent(key, now) ?: return false
        if (now - previous < REPLAY_WINDOW_MS) return true
        seenBundles[key] = now
        return false
    }

    private companion object {
        const val REPLAY_WINDOW_MS = 10 * 60 * 1000L
        const val MAX_REPLAY_ENTRIES = 1024
    }

    fun processIngressPacket(raw: ByteArray): RouteVerdict {
        if (raw.size < 16) return RouteVerdict.DROPPED

        val isEmergencyEnvelope = (raw[0] == 0xD7.toByte() && raw[1] == EnvelopeFormat.PROTO_VERSION_EMERGENCY)
        val isTier1Envelope = (raw.size >= 4 &&
                raw[0] == (EnvelopeFormat.MAGIC_HEADER.toInt() ushr 8).toByte() &&
                raw[1] == (EnvelopeFormat.MAGIC_HEADER.toInt() and 0xFF).toByte() &&
                raw[2] == EnvelopeFormat.PROTO_VERSION_TIER1)

        val flags = when {
            isEmergencyEnvelope -> raw[2]
            isTier1Envelope -> raw[3]
            else -> raw[3]
        }

        val isEmergency = isEmergencyEnvelope || ((flags.toInt() and EnvelopeFormat.FLAG_EMERGENCY.toInt()) != 0)
        val isChunk = (flags.toInt() and EnvelopeFormat.FLAG_FILE_CHUNK.toInt()) != 0
        val isNoRelay = (flags.toInt() and EnvelopeFormat.FLAG_NO_RELAY.toInt()) != 0

        if (isNoRelay) {
            if (raw.size < 0x50) return RouteVerdict.DROPPED
            val tag = ByteArray(16)
            System.arraycopy(raw, 0x40, tag, 0, 16)
            if (!tag.contentEquals(localRecipientTag)) return RouteVerdict.DROPPED
        }

        val bundleId = ByteArray(32)
        if (isEmergencyEnvelope) {
            if (raw.size >= 16) {
                System.arraycopy(raw, 8, bundleId, 0, 8)
            }
        } else if (raw.size >= 0x40) {
            System.arraycopy(raw, 0x20, bundleId, 0, 32)
        } else {
            System.arraycopy(raw, 0x08, bundleId, 0, minOf(8, raw.size - 8))
        }

        // Consensus TTL binds packets to a valid off-grid time window. Without this,
        // a captured packet can be replayed indefinitely within the bundle-ID window.
        if (isTier1Envelope) {
            val env = EnvelopeFormat.deserializeTier1(raw)
            if (env != null && !ttlValidator(env.creationEpoch, env.ttlExpiry)) return RouteVerdict.DROPPED
        }

        if (isReplay(bundleId)) return RouteVerdict.DROPPED

        // A failed vault write must never be reported as an accepted bundle.
        fun stored(pool: String, payload: ByteArray, verdict: RouteVerdict): RouteVerdict =
            if (shredder.storeBundleWithSubkey(bundleId, pool, payload)) verdict else RouteVerdict.DROPPED

        val verdict = when {
            isEmergency -> {
                // Apply PoW verification to emergency traffic (previously bypassed)
                if (verifyPoW(raw)) {
                    val uniformPayload = if (raw.size < EnvelopeFormat.TIER_S_SIZE) raw.copyOf(EnvelopeFormat.TIER_S_SIZE) else raw
                    stored("POOL_A", uniformPayload, RouteVerdict.ACCEPTED_POOL_A)
                } else RouteVerdict.DROPPED
            }
            isChunk -> {
                // Apply PoW verification to chunk traffic (previously bypassed)
                if (verifyPoW(raw)) stored("POOL_C", raw, RouteVerdict.ACCEPTED_POOL_C)
                else RouteVerdict.DROPPED
            }
            else -> {
                if (verifyPoW(raw)) stored("POOL_B", raw, RouteVerdict.ACCEPTED_POOL_B)
                else RouteVerdict.DROPPED
            }
        }

        if (verdict != RouteVerdict.DROPPED) {
            tryIngressUnpack(raw, bundleId, isEmergency, isChunk)
        }

        return verdict
    }

    private fun tryIngressUnpack(raw: ByteArray, bundleId: ByteArray, isEmergency: Boolean, isChunk: Boolean) {
        val db = shredder as? LowWearCryptoShredder
        if (isChunk && db == null) return
        val emit: (network.disaster.management.model.FeedMessage) -> Unit =
            messageSink ?: { msg -> db?.insertMessage(msg) }
        try {
            if (isEmergency) {
                val emEnv = EnvelopeFormat.deserializeEmergency(raw)
                if (emEnv != null) {
                    // A real MAC replaces the old random tag. A beacon that cannot be
                    // authenticated with a known group key must never be rendered as an alert.
                    val beaconKeys = groupKeyProvider()
                    val groupAuthenticated = beaconKeys.any { key -> EmergencyBeaconAuth.verify(key, emEnv) }
                    val identityAuthenticated = trustedSigners().any { pub ->
                        EmergencyBeaconAuth.verifyIdentitySignature(emEnv, pub)
                    }
                    if (!groupAuthenticated && !identityAuthenticated) return

                    val content = String(emEnv.ciphertext, Charsets.UTF_8).trim()
                    if (content.isNotEmpty()) {
                        val hexId = "EMG_" + emEnv.shortBundleId.joinToString("") { "%02X".format(it) }
                        val msg = network.disaster.management.model.FeedMessage(
                            id = hexId,
                            groupId = "GROUP_PUBLIC_BROADCAST",
                            senderName = "EMERGENCY BEACON",
                            content = content,
                            type = network.disaster.management.model.MessageType.EMERGENCY,
                            timestamp = System.currentTimeMillis(),
                            isEmergency = true
                        )
                        emit(msg)
                    }
                    return
                }
                // A Tier-1 envelope carrying FLAG_EMERGENCY (proto 0x04) is not an
                // EmergencyEnvelope. Fall through to the Tier-1 decrypt path below
                // instead of dropping the message. This was a life-safety bug:
                // group "NEED IMMEDIATE EVACUATION / AID" alerts never reached recipients.
            }

            if (isChunk) {
                val bodyOffset = 1216
                if (raw.size >= bodyOffset + 30) {
                    val inner = raw.copyOfRange(bodyOffset, raw.size)
                    val chunkEngine = network.disaster.management.storage.MediaChunkingEngine(null, db)
                    val header = chunkEngine.parseChunkHeader(inner)
                    if (header != null) {
                        db?.saveFileChunk(header.fileId, header.chunkIndex, header.totalChunks, header.data)
                    }
                }
                return
            }

            val env = EnvelopeFormat.deserializeTier1(raw) ?: return
            val engine = network.disaster.management.crypto.HybridEngine()
            val candidateKeys = groupKeyProvider()

            // A single versioned AAD replaces the old guess-based list. Metadata tampering
            // now invalidates the AEAD tag instead of being silently accepted.
            val aad = EnvelopeFormat.buildTier1Aad(env)

            var decryptedBytes: ByteArray? = null
            val actualCiphertext = if (env.bucketLength in 1..2864 && env.bucketLength <= env.encryptedBody.size) {
                env.encryptedBody.copyOf(env.bucketLength)
            } else {
                env.encryptedBody
            }
            for (key in candidateKeys) {
                val res = engine.decryptPayloadTier1(key, env.nonce, aad, actualCiphertext, env.macTag)
                if (res != null) {
                    decryptedBytes = res
                    break
                }
            }

            if (decryptedBytes != null) {
                val rawStr = String(decryptedBytes, Charsets.UTF_8)
                val text = rawStr.substringBefore('\u0000').trim()
                if (text.startsWith("{") && text.endsWith("}")) {
                    try {
                        val json = org.json.JSONObject(text)
                        val msg = network.disaster.management.model.FeedMessage(
                            // IDs are generated locally from the envelope bundle ID. A peer
                            // must not be able to choose a local row ID or inject into an
                            // arbitrary channel by claiming its groupId.
                            id = "MSG_" + bundleId.take(8).joinToString("") { "%02X".format(it) },
                            groupId = json.optString("groupId", "GROUP_PUBLIC_BROADCAST").let { claimed ->
                                if (claimed in groupIdProvider()) claimed else "GROUP_PUBLIC_BROADCAST"
                            },
                            senderName = json.optString("senderName", "Mesh Peer"),
                            content = json.getString("content"),
                            type = try { network.disaster.management.model.MessageType.valueOf(json.optString("type", "TEXT")) } catch (_: Exception) { network.disaster.management.model.MessageType.TEXT },
                            fileName = if (json.has("fileName")) json.getString("fileName") else null,
                            fileSize = json.optLong("fileSize", 0L),
                            mimeType = if (json.has("mimeType")) json.getString("mimeType") else null,
                            timestamp = json.optLong("timestamp", System.currentTimeMillis()),
                            isEmergency = json.optBoolean("isEmergency", false),
                            replyToId = if (json.has("replyToId") && !json.isNull("replyToId")) json.getString("replyToId") else null,
                            replyToSender = if (json.has("replyToSender") && !json.isNull("replyToSender")) json.getString("replyToSender") else null,
                            replyToText = if (json.has("replyToText") && !json.isNull("replyToText")) json.getString("replyToText") else null,
                            targetPeer = if (json.has("targetPeer") && !json.isNull("targetPeer")) json.getString("targetPeer") else null,
                            fileId = if (json.has("fileId") && !json.isNull("fileId")) json.getString("fileId") else null
                        )
                        // Hostile-actor heuristics now run on real ingress. A peer classified
                        // HOSTILE_INFILTRATOR cannot inject into the local feed.
                        val trust = network.disaster.management.security.HostileActorDetector.shared
                            .analyzeMessage(msg, emptyList())
                        if (trust.classification == network.disaster.management.map.ActorClassification.HOSTILE_INFILTRATOR) {
                            return
                        }
                        emit(msg)

                        // Process friend request lifecycle states automatically (DB-backed only)
                        if (db != null) {
                            when (msg.type) {
                                network.disaster.management.model.MessageType.FRIEND_REQUEST -> {
                                    val existing = db.getContact(msg.senderName)
                                    if (existing == null || !existing.isFriend) {
                                        db.saveContact(
                                            network.disaster.management.model.CivilianContact(
                                                peerId = msg.senderName,
                                                displayName = msg.senderName,
                                                isFriend = false,
                                                trustScore = 75,
                                                trustBadge = "PENDING_REQUEST",
                                                notes = "Incoming Friend Request",
                                                friendStatus = "PENDING_RECEIVED"
                                            )
                                        )
                                    }
                                }
                                network.disaster.management.model.MessageType.FRIEND_ACCEPT -> {
                                    // A remote packet cannot grant itself friendship or trust.
                                    // Acceptance must be an explicit local user action, backed
                                    // by an authenticated proof of the peer's identity key.
                                    // The message is still shown in the feed as information.
                                }
                                network.disaster.management.model.MessageType.FRIEND_REJECT -> {
                                    db.updateFriendStatus(msg.senderName, "REJECTED", isFriend = false)
                                }
                                else -> {}
                            }
                        }
                    } catch (_: Exception) {
                        val hexId = "MSG_" + bundleId.take(8).joinToString("") { "%02X".format(it) }
                        val msg = network.disaster.management.model.FeedMessage(
                            id = hexId,
                            groupId = "GROUP_PUBLIC_BROADCAST",
                            senderName = "Mesh Peer",
                            content = text,
                            type = network.disaster.management.model.MessageType.TEXT,
                            timestamp = env.creationEpoch,
                            isEmergency = false
                        )
                        emit(msg)
                    }
                } else if (text.isNotBlank()) {
                    val hexId = "MSG_" + bundleId.take(8).joinToString("") { "%02X".format(it) }
                    val msg = network.disaster.management.model.FeedMessage(
                        id = hexId,
                        groupId = "GROUP_PUBLIC_BROADCAST",
                        senderName = "Mesh Peer",
                        content = text,
                        type = network.disaster.management.model.MessageType.TEXT,
                        timestamp = env.creationEpoch,
                        isEmergency = false
                    )
                    emit(msg)
                }
            }
        } catch (_: Exception) {}
    }


    fun verifyPoW(raw: ByteArray): Boolean {
        if (raw.size < 0x20) return false
        val buf = ByteBuffer.wrap(raw)
        val claimed = buf.getInt(0x018)
        // The claimed difficulty must meet local policy; a packet cannot weaken its own
        // proof. The proof covers the WHOLE envelope (previously only the first 32 bytes
        // were hashed, so the payload could change without invalidating it).
        if (claimed < minimumPoWDifficulty || claimed > 32) return false
        val diff = claimed

        val md = MessageDigest.getInstance("SHA-256")
        md.update(raw, 0, raw.size)
        val d = md.digest()

        var leadingZeros = 0
        for (b in d) {
            val v = b.toInt() and 0xFF
            if (v == 0) leadingZeros += 8
            else {
                leadingZeros += Integer.numberOfLeadingZeros(v) - 24
                break
            }
        }
        return leadingZeros >= diff
    }
}
