package network.disaster.management

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards against documentation/code drift: the values advertised in README/PROJECT_STATUS
 * are checked against the constants in source. Changing a documented constant must break
 * this test until the documentation is updated too.
 */
class DocumentationClaimsTest {

    private val repoRoot: File by lazy {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            if (File(dir, "settings.gradle.kts").exists()) return@lazy dir
            dir = dir.parentFile ?: return@lazy dir
        }
        dir
    }

    private fun source(relativePath: String): String =
        File(repoRoot, relativePath).readText()

    @Test
    fun testInvariantSizeMatchesDocumentation() {
        val envelope = source("app/src/main/java/network/disaster/management/crypto/EnvelopeFormat.kt")
        assertTrue("EnvelopeFormat must define the 4096-byte tier-S size",
            envelope.contains("TIER_S_SIZE = 4096"))

        val readme = source("README.md")
        assertTrue("README must advertise the 4,096-byte invariant",
            readme.contains("4,096-byte"))
    }

    @Test
    fun testPoolLimitsMatchDocumentation() {
        val shredder = source("app/src/main/java/network/disaster/management/storage/LowWearCryptoShredder.kt")
        assertTrue(shredder.contains("POOL_A_LIMIT_BYTES = 50L * 1024L * 1024L"))
        assertTrue(shredder.contains("POOL_B_LIMIT_BYTES = 250L * 1024L * 1024L"))
        assertTrue(shredder.contains("POOL_C_LIMIT_BYTES = 200L * 1024L * 1024L"))

        val status = source("PROJECT_STATUS.md")
        assertTrue("Documented pool limits must match code",
            status.contains("50/250/200 MB") ||
                (status.contains("50 MB") && status.contains("250 MB") && status.contains("200 MB")))
    }

    @Test
    fun testTransportConstantsMatchDocumentation() {
        val wifi = source("app/src/main/java/network/disaster/management/transport/WifiMeshSupervisor.kt")
        assertTrue(wifi.contains("DISCOVERY_UDP_PORT = 42424"))
        assertTrue(wifi.contains("SYNC_TCP_PORT = 42425"))

        val modem = source("app/src/main/java/network/disaster/management/transport/acoustic/FastFskModem.kt")
        assertTrue(modem.contains("FREQ_MARK = 18500.0"))
        assertTrue(modem.contains("FREQ_SPACE = 19500.0"))
    }

    @Test
    fun testManifestAndDocsMatchReality() {
        val manifest = source("app/src/main/AndroidManifest.xml")
        assertTrue("Play-restricted USE_EXACT_ALARM must not be declared",
            !manifest.contains("USE_EXACT_ALARM"))

        val readme = source("README.md")
        val status = source("PROJECT_STATUS.md")
        assertTrue("README must lead with the safety warning",
            readme.contains("Do not rely on it to keep anyone alive"))
        assertTrue("README must state what does not work",
            readme.contains("What does NOT work / was not true"))
        assertTrue("PROJECT_STATUS must be an honest rewrite",
            status.contains("Honest Project Status") && status.contains("What the old document claimed"))

        val allLayouts = File(repoRoot, "app/src/main/res/layout").walkTopDown()
            .filter { it.isFile && it.extension == "xml" }
            .joinToString("\n") { it.readText() }
        for (stale in listOf(
            "Zero-RF Air-Gapped", "Air-Gapped Media", "STRICT AIR-GAP &amp; DATA SOVEREIGNTY",
            "Verify Air-Gap Attestation", "AUDIT AIR-GAP INTEGRITY", "HARDWARE SECURITY AUDIT",
            "Zero WAN / Cloud Egress Enforced"
        )) {
            assertTrue("Stale overstated layout string still present: $stale", !allLayouts.contains(stale))
        }

        val selfTest = source("app/src/main/java/network/disaster/management/crypto/FipsCryptographicSelfTest.kt")
        assertTrue("Self-tests must not claim FIPS 140-3 validation",
            !selfTest.contains("FIPS 140-3 KAT FAILURE"))
        val advisor = source("app/src/main/java/network/disaster/management/localai/OnDeviceTacticalAdvisor.kt")
        assertTrue("Advisor must not claim to be an AI", !advisor.contains("100% Strictly On-Device"))
        assertTrue("README must not advertise a peeling decoder as implemented",
            !readme.contains("reconstructed via CameraX peeling decoder"))
    }

    @Test
    fun testUiDoesNotClaimUnverifiedAirGapOrUnknownLocation() {
        val layout = source("app/src/main/res/layout/activity_main.xml")
        assertTrue("Layout must not claim a 100% air gap", !layout.contains("100% AIR-GAPPED"))
        assertTrue("Layout must not claim strict air-gap enforcement",
            !layout.contains("STRICT ON-DEVICE AIR-GAP"))
        assertTrue("Layout must not claim a neural engine", !layout.contains("On-Device Neural"))
        assertTrue("Layout must not advertise removed DNS tunneling",
            !layout.contains("DNS Port 53 Tunneling"))

        val optical = source("app/src/main/res/layout/activity_optical_fountain.xml")
        assertTrue("Optical UI must not claim a peeling decoder", !optical.contains("peeling"))
        assertTrue("Optical UI must not claim Gaussian peeling",
            !source("app/src/main/java/network/disaster/management/ui/OpticalFountainActivity.kt").contains("Peeling decoder"))
        assertTrue("Layout must not claim keys are mlock-pinned",
            !layout.contains("pinned in RAM via C11 mlock"))

        val settings = source("app/src/main/res/layout/activity_settings.xml")
        assertTrue("Settings must not claim a verified air gap",
            !settings.contains("STRICT AIR-GAP ENFORCED"))
        assertTrue("Settings must not claim WAN egress is permanently neutralized",
            !settings.contains("Permanently neutralized"))

        val legal = source("app/src/main/java/network/disaster/management/legal/LegalDocumentRepository.kt")
        assertTrue("Legal text must not claim authenticated end-to-end transport",
            !legal.contains("authenticated end-to-end payload encapsulation"))

        val adapter = source("app/src/main/java/network/disaster/management/ui/MessageAdapter.kt")
        assertTrue("Unknown locations must not be labelled mandatory distress locations",
            adapter.contains("LOCATION UNAVAILABLE") && adapter.contains("hasVerifiedCoordinates"))
    }

    @Test
    fun testQrPairingIsWiredIntoApp() {
        val layout = source("app/src/main/res/layout/activity_main.xml")
        assertTrue("Pairing button must exist", layout.contains("@+id/btnPairQr"))

        val main = source("app/src/main/java/network/disaster/management/MainActivity.kt")
        assertTrue("Pairing must be startable from UI", main.contains("PairingManager.beginPairing"))
        assertTrue("Pairing result must install a channel key", main.contains("applyPairedChannelKey"))
        assertTrue("Paired identity must be trusted", main.contains("PairingManager.trustedPeerIdentity"))

        val shredder = source("app/src/main/java/network/disaster/management/storage/LowWearCryptoShredder.kt")
        assertTrue("Group key must be replaceable after pairing", shredder.contains("fun updateGroupKey"))

        val pairing = source("app/src/main/java/network/disaster/management/security/PairingManager.kt")
        assertTrue("Pairing must use the tested handshake", pairing.contains("PeerKeyAgreement"))
    }

    @Test
    fun testProtocolAndVersionClaimsMatchCode() {
        val protocol = source("app/src/main/java/network/disaster/management/crypto/PeerKeyAgreement.kt")
        assertTrue("Protocol must bind the full transcript",
            protocol.contains("transcript") && protocol.contains("Ed25519Signer") &&
                protocol.contains("MLKEM") && protocol.contains("X25519"))
        val readme = source("README.md")
        assertTrue("README must disclose unconfirmed delivery",
            readme.contains("delivery unconfirmed"))
        assertTrue("README must disclose unwired pairing",
            readme.contains("not wired into the QR pairing UI"))
        val gradle = source("app/build.gradle.kts")
        assertTrue("Version must be bumped", gradle.contains("versionCode = 4"))
    }

    @Test
    fun testWiringFixesArePresent() {
        val chat = source("app/src/main/java/network/disaster/management/ui/GroupChatActivity.kt")
        assertTrue("Group UI must not claim a Kyber/X25519 handshake",
            !chat.contains("Kyber768/X25519"))

        val main = source("app/src/main/java/network/disaster/management/MainActivity.kt")
        assertTrue("Distress toast must disclose a failed local write",
            main.contains("WARNING: local feed write failed"))
        assertTrue("Acoustic transmission must not abort the distress path",
            main.contains("Acoustic burst unavailable"))
        assertTrue("Microphone switch must persist its state",
            main.contains("acoustic_enabled"))

        val service = source("app/src/main/java/network/disaster/management/transport/MeshForegroundService.kt")
        assertTrue("Foreground service must honour the acoustic switch",
            service.contains("acoustic_enabled"))

        assertTrue("Decorative policy radios must be removed",
            !source("app/src/main/res/layout/activity_main.xml").contains("rgPolicy"))
    }

    @Test
    fun testReleaseBuildUsesR8AndEnforcesCitadelReadOnly() {
        val gradle = source("app/build.gradle.kts")
        assertTrue("Release minification must be enabled", gradle.contains("isMinifyEnabled = true"))
        assertTrue("Minification must not be disabled", !gradle.contains("isMinifyEnabled = false"))

        val shredder = source("app/src/main/java/network/disaster/management/storage/LowWearCryptoShredder.kt")
        assertTrue("DEFCON 1 read-only flag must be enforced on vault writes",
            shredder.contains("requireWritable()") && shredder.contains("isReadOnlyEnclave"))

        val server = source("app/src/main/java/network/disaster/management/transport/ApkPropagationServer.kt")
        assertTrue("Anti-botnet limiter must be wired into the HTTP server",
            server.contains("antiBotnetLimiter") && server.contains("recordFailedAttempt"))
    }

    @Test
    fun testNoLegacyHardcodedDatabasePassphrase() {
        val shredder = source("app/src/main/java/network/disaster/management/storage/LowWearCryptoShredder.kt")
        assertTrue("Legacy shipped DB passphrase must be removed",
            !shredder.contains("disaster_secure_vault_key"))
    }

    @Test
    fun testMediaChunkFormulaMatchesEnginePayloadSize() {
        val groupChat = source("app/src/main/java/network/disaster/management/ui/GroupChatActivity.kt")
        val main = source("app/src/main/java/network/disaster/management/MainActivity.kt")
        assertTrue("Chunk count must use the engine payload size, not 4000",
            !groupChat.contains("+ 3999") && !main.contains("+ 3999"))
    }

    @Test
    fun testPanicPurgeConfigurationIsConsistent() {
        val manifest = source("app/src/main/AndroidManifest.xml")
        val receiver = source("app/src/main/java/network/disaster/management/routing/EmergencyShutdownReceiver.kt")
        val action = "network.disaster.management.action.PANIC_PURGE"
        assertTrue("Manifest and receiver must agree on the panic action",
            manifest.contains(action) && receiver.contains(action))
        assertTrue("Obsolete MAINTENANCE_PURGE action must be removed",
            !manifest.contains("MAINTENANCE_PURGE"))

        val shredder = source("app/src/main/java/network/disaster/management/storage/LowWearCryptoShredder.kt")
        assertTrue("Panic purge must wipe plaintext media",
            shredder.contains("mesh_media") && shredder.contains("received_media") &&
                shredder.contains("voice_memos") && shredder.contains("disaster_user_identity"))
    }

    @Test
    fun testNoShippedGroupKeysRemainInProduction() {
        val offenders = File(repoRoot, "app/src/main/java").walkTopDown()
            .onFail { _, _ -> Unit }
            .filter { it.isFile && it.extension == "kt" }
            .filter {
                try {
                    val text = it.readText()
                    text.contains("ByteArray(32) { 0x01 }") ||
                        text.contains("ByteArray(32) { 0x02 }") ||
                        text.contains("ByteArray(32) { 0x03 }")
                } catch (_: Exception) {
                    false
                }
            }
            .map { it.relativeTo(repoRoot).path }
            .toList()
        assertTrue("Shipped group key literals found in: $offenders", offenders.isEmpty())
    }

    @Test
    fun testNoHardcodedReleasePasswordsRemain() {
        val suspicious = repoRoot.walkTopDown()
            .onFail { _, _ -> Unit }
            .filter { it.isFile && !it.path.contains("${File.separator}.git${File.separator}") }
            .filter { !it.name.contains("DocumentationClaimsTest") } // the assertion itself contains the secret string
            .filter { it.extension in setOf("kt", "kts", "yml", "yaml", "properties", "xml") }
            .filter {
                try {
                    it.readText().contains("DisasterManagement2026!")
                } catch (_: Exception) {
                    false
                }
            }
            .map { it.relativeTo(repoRoot).path }
            .toList()

        assertTrue("Hardcoded release password found in: $suspicious", suspicious.isEmpty())
    }
}
