package network.disaster.management

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Static guards for mesh hardening. These are source assertions, not runtime tests:
 * BLE/Wi-Fi behavior cannot be exercised in JVM unit tests. Each assertion fails if
 * the corresponding hardening is reverted.
 */
class MeshHardeningTest {

    private val root: File by lazy {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            if (File(dir, "settings.gradle.kts").exists()) return@lazy dir
            dir = dir.parentFile ?: return@lazy dir
        }
        dir
    }

    private fun src(relative: String): String = File(root, relative).readText()

    @Test
    fun testGattReassemblyIsBoundedAndRateLimited() {
        val ble = src("app/src/main/java/network/disaster/management/transport/BleMeshSupervisor.kt")
        assertTrue(ble.contains("MAX_GATT_TOTAL_CHUNKS"))
        assertTrue(ble.contains("MAX_GATT_ASSEMBLY_BYTES"))
        assertTrue(ble.contains("rateLimiter.allowPacket(device.address, \"GATT_CHUNK\")"))
        assertTrue(ble.contains("@Synchronized\n    private fun handleIncomingGattChunk"))
        assertTrue(ble.contains("if (assembly.totalBytes + chunkBytes.size > MAX_GATT_ASSEMBLY_BYTES) return"))
    }

    @Test
    fun testGattWriteFailuresAreReported() {
        val ble = src("app/src/main/java/network/disaster/management/transport/BleMeshSupervisor.kt")
        assertTrue(ble.contains("return@withContext false // do not report a failed send as delivered"))
    }

    @Test
    fun testWifiBeaconWaitsForActualBoundPort() {
        val wifi = src("app/src/main/java/network/disaster/management/transport/WifiMeshSupervisor.kt")
        assertTrue(wifi.contains("while (isActive && isRunning && tcpServerSocket == null"))
        assertTrue(wifi.contains("val beaconBytes = \"\$BEACON_MAGIC:\$myNodeId:\${getTcpListeningPort()}\""))
    }

    @Test
    fun testApkServerCapsConnectionsAndCanRetry() {
        val server = src("app/src/main/java/network/disaster/management/transport/ApkPropagationServer.kt")
        assertTrue(server.contains("Semaphore(16)"))
        assertTrue(server.contains("if (!clientSlots.tryAcquire())"))
        assertTrue("Bind failure must reset state so start() can retry",
            server.contains("isRunning = false\n                serverSocket = null"))
    }

    @Test
    fun testHostileDetectorIsWiredIntoIngress() {
        val router = src("app/src/main/java/network/disaster/management/routing/TriPoolRouter.kt")
        assertTrue("HostileActorDetector must be consulted on real ingress",
            router.contains("HostileActorDetector.shared") && router.contains("HOSTILE_INFILTRATOR"))
    }

    @Test
    fun testBlePermissionsAreCheckedInsideSupervisor() {
        val ble = src("app/src/main/java/network/disaster/management/transport/BleMeshSupervisor.kt")
        assertTrue("BLE supervisor must check runtime permissions itself",
            ble.contains("BLUETOOTH_ADVERTISE") && ble.contains("BLUETOOTH_SCAN") &&
                ble.contains("BLUETOOTH_CONNECT") && ble.contains("PERMISSION_GRANTED"))
    }

    @Test
    fun testMeshRestartAndPermissionFlags() {
        for (file in listOf("WifiMeshSupervisor", "BleMeshSupervisor", "WifiDirectMeshSupervisor")) {
            val text = src("app/src/main/java/network/disaster/management/transport/$file.kt")
            assertTrue("$file must recreate its job on restart", text.contains("if (job.isCancelled)"))
        }
        val wifi = src("app/src/main/java/network/disaster/management/transport/WifiMeshSupervisor.kt")
        val p2p = src("app/src/main/java/network/disaster/management/transport/WifiDirectMeshSupervisor.kt")
        assertTrue("Wi-Fi supervisor must check NEARBY_WIFI_DEVICES", wifi.contains("NEARBY_WIFI_DEVICES"))
        assertTrue("P2P supervisor must check NEARBY_WIFI_DEVICES", p2p.contains("NEARBY_WIFI_DEVICES"))

        val manifest = src("app/src/main/AndroidManifest.xml")
        assertTrue(manifest.contains("android:usesPermissionFlags=\"neverForLocation\""))
    }
}
