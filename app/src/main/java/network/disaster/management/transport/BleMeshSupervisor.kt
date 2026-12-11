package network.disaster.management.transport

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import network.disaster.management.routing.TimeConsensusManager
import network.disaster.management.routing.TriPoolRouter
import network.disaster.management.storage.LowWearCryptoShredder
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class BleMeshSupervisor(
    private val context: Context,
    private val shredder: LowWearCryptoShredder,
    private val router: TriPoolRouter
) {
    companion object {
        private const val TAG = "BleMeshSupervisor"

        @Volatile
        var shared: BleMeshSupervisor? = null

        val MESH_SERVICE_UUID: UUID = UUID.fromString("0000FEAA-0000-1000-8000-00805F9B34FB")
        val CHAR_DATA_UUID: UUID = UUID.fromString("0000FEAB-0000-1000-8000-00805F9B34FB")
        val RFCOMM_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        const val MSG_INVENTORY_OFFER: Byte = 0x01
        const val MSG_INVENTORY_WANT: Byte = 0x02
        const val MSG_BUNDLE_PAYLOAD: Byte = 0x03
        const val MSG_BLOOM_SUMMARY: Byte = 0x04

        const val GATT_MAGIC: Short = 0xAA55.toShort()
        const val GATT_CHUNK_HEADER_SIZE = 11
        const val OP_GATT_BUNDLE: Byte = 0x01
        const val OP_GATT_BLOOM: Byte = 0x02

        const val MAX_GATT_TOTAL_CHUNKS = 64
        const val MAX_GATT_CHUNK_BYTES = 512
        const val MAX_GATT_ASSEMBLY_BYTES = 8192
        const val MAX_GATT_REASSEMBLY_ENTRIES = 64
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter
    private val transportSupervisor = ResilientTransportSupervisor()

    // Recreated in startMesh() so OFF/ON actually restarts all listeners.
    private var job = SupervisorJob()
    private var scope = CoroutineScope(Dispatchers.IO + job)

    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    @Volatile private var isRunning = false
    private var btStateReceiver: BroadcastReceiver? = null

    var isStealthMode: Boolean = false
        private set

    @SuppressLint("MissingPermission")
    fun setStealthMode(enabled: Boolean) {
        isStealthMode = enabled
        if (enabled) {
            try {
                advertiser?.stopAdvertising(advertiseCallback)
                Log.i(TAG, "RF RADIO SILENCE ENGAGED: BLE advertising halted. 0m RF footprint.")
            } catch (_: Throwable) {}
        } else {
            if (isRunning) {
                startAdvertising()
                Log.i(TAG, "ACTIVE MESH RESTORED: BLE advertising resumed.")
            }
        }
    }

    private val peerCooldownMap = ConcurrentHashMap<String, Long>()
    private val activeBleSockets = ConcurrentHashMap<String, BluetoothSocket>()
    private val activeGattClients = ConcurrentHashMap<String, Pair<BluetoothGatt, Int>>() // Address -> (Gatt, MTU)
    private val inboundGattDevices = ConcurrentHashMap<String, BluetoothDevice>() // Address -> Device
    private val rateLimiter = MeshRateLimiter(peerLimitPerSec = 20, channelLimitPerSec = 60)

    private var gattServer: BluetoothGattServer? = null
    private var rfcommServerSocket: BluetoothServerSocket? = null
    private var l2capServerSocket: BluetoothServerSocket? = null
    private var assignedL2capPsm: Int = 0

    private var scanJob: Job? = null
    private val gattSeqCounter = AtomicInteger(1)

    // Reassembly buffer for incoming GATT chunks: key = "${address}_${seqId}".
    // Peer-controlled counts/lengths are bounded to prevent remote memory exhaustion.
    private class GattAssembly(
        val seqId: Short,
        val opcode: Byte,
        val totalChunks: Int,
        val chunks: MutableMap<Int, ByteArray> = ConcurrentHashMap(),
        var totalBytes: Int = 0
    )
    private val reassemblyMap = ConcurrentHashMap<String, GattAssembly>()

    private val _blePeerCount = MutableStateFlow(0)
    val blePeerCount: StateFlow<Int> = _blePeerCount.asStateFlow()

    fun getActivePeerCount(): Int {
        val uniquePeers = mutableSetOf<String>()
        uniquePeers.addAll(activeBleSockets.keys)
        uniquePeers.addAll(activeGattClients.keys)
        uniquePeers.addAll(inboundGattDevices.keys)
        return uniquePeers.size
    }

    private fun updatePeerCount() {
        _blePeerCount.value = getActivePeerCount()
    }

    @SuppressLint("MissingPermission")
    fun startMesh() {
        if (bluetoothAdapter == null) return
        // Permissions are enforced here, not only by the Settings UI. @SuppressLint
        // elsewhere suppresses lint warnings, not runtime denials.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val required = listOf(
                android.Manifest.permission.BLUETOOTH_ADVERTISE,
                android.Manifest.permission.BLUETOOTH_SCAN,
                android.Manifest.permission.BLUETOOTH_CONNECT
            )
            if (required.any {
                androidx.core.content.ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
            }) {
                Log.w(TAG, "BLE permissions not granted; mesh not started")
                return
            }
        }
        registerBluetoothStateReceiver()

        if (!bluetoothAdapter.isEnabled) {
            Log.w(TAG, "Bluetooth is disabled; mesh will start automatically when enabled")
            return
        }

        if (isRunning && advertiser != null && scanner != null) return
        if (job.isCancelled) {
            job = SupervisorJob()
            scope = CoroutineScope(Dispatchers.IO + job)
        }
        isRunning = true
        shared = this

        try {
            advertiser = try { bluetoothAdapter.bluetoothLeAdvertiser } catch (_: Throwable) { null }
            scanner = try { bluetoothAdapter.bluetoothLeScanner } catch (_: Throwable) { null }

            startGattServer()
            startServerListeners()
            startAdvertising()
            startDutyCycledScanning()
            connectBondedDevices()
            Log.i(TAG, "Disaster BLE Mesh started (GATT + L2CAP + RFCOMM)")
        } catch (e: Throwable) {
            Log.e(TAG, "Error starting BLE mesh", e)
        }
    }

    private fun registerBluetoothStateReceiver() {
        if (btStateReceiver != null) return
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        btStateReceiver = object : BroadcastReceiver() {
            @SuppressLint("MissingPermission")
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (state == BluetoothAdapter.STATE_ON) {
                        Log.i(TAG, "Bluetooth enabled by user: auto-starting Disaster BLE Mesh")
                        startMesh()
                    }
                }
            }
        }
        try {
            context.registerReceiver(btStateReceiver, filter)
        } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    fun stopMesh() {
        isRunning = false
        if (shared === this) {
            shared = null
        }
        job.cancel()

        try {
            btStateReceiver?.let { context.unregisterReceiver(it) }
        } catch (_: Exception) {}
        btStateReceiver = null

        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Throwable) {}

        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Throwable) {}

        try {
            gattServer?.close()
        } catch (_: Throwable) {}
        // startGattServer() returns early when non-null; null it so restart works.
        gattServer = null
        advertiser = null
        scanner = null

        try {
            rfcommServerSocket?.close()
        } catch (_: Throwable) {}

        try {
            l2capServerSocket?.close()
        } catch (_: Throwable) {}

        for ((_, sock) in activeBleSockets) {
            try { sock.close() } catch (_: Exception) {}
        }
        activeBleSockets.clear()

        for ((_, gattPair) in activeGattClients) {
            try { gattPair.first.close() } catch (_: Exception) {}
        }
        activeGattClients.clear()
        inboundGattDevices.clear()
        updatePeerCount()
    }

    @SuppressLint("MissingPermission")
    private fun startGattServer() {
        if (gattServer != null) return
        try {
            val server = bluetoothManager?.openGattServer(context, gattServerCallback) ?: return
            val service = BluetoothGattService(MESH_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)

            val charData = BluetoothGattCharacteristic(
                CHAR_DATA_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or
                        BluetoothGattCharacteristic.PROPERTY_READ or
                        BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_WRITE or BluetoothGattCharacteristic.PERMISSION_READ
            )

            val cccd = BluetoothGattDescriptor(
                UUID.fromString("00002902-0000-1000-8000-00805F9B34FB"),
                BluetoothGattDescriptor.PERMISSION_WRITE or BluetoothGattDescriptor.PERMISSION_READ
            )
            charData.addDescriptor(cccd)

            service.addCharacteristic(charData)
            server.addService(service)
            gattServer = server
            Log.i(TAG, "GATT Server registered with service $MESH_SERVICE_UUID and characteristic $CHAR_DATA_UUID")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start GATT Server: ${e.message}")
        }
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            val addr = device.address ?: "UNKNOWN"
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "GATT Server: Inbound client connected from $addr")
                inboundGattDevices[addr] = device
                updatePeerCount()

                // Reverse connect GATT client to peer so communication is 100% symmetric in both directions
                scope.launch {
                    delay(300L)
                    if (!activeGattClients.containsKey(addr) && !activeBleSockets.containsKey(addr)) {
                        connectGattToPeer(device, addr)
                    }
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.i(TAG, "GATT Server: Inbound client disconnected from $addr")
                inboundGattDevices.remove(addr)
                updatePeerCount()
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (responseNeeded) {
                try {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                } catch (_: Exception) {}
            }
            value?.let { chunkData ->
                handleIncomingGattChunk(device, chunkData)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (responseNeeded) {
                try {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                } catch (_: Exception) {}
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startServerListeners() {
        // 1. Android 10+ (API 29+) L2CAP Connection-Oriented Channels (CoC)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val server = bluetoothAdapter?.listenUsingInsecureL2capChannel()
                l2capServerSocket = server
                assignedL2capPsm = server?.psm ?: 0
                Log.i(TAG, "L2CAP CoC Server listening on dynamic PSM: $assignedL2capPsm")

                scope.launch {
                    while (isActive && isRunning) {
                        val socket = try {
                            server?.accept() ?: break
                        } catch (_: Exception) {
                            break
                        }
                        val remoteAddress = try {
                            socket.remoteDevice?.address ?: "L2CAP_CLIENT_${System.currentTimeMillis()}"
                        } catch (_: Exception) {
                            "L2CAP_CLIENT_${System.currentTimeMillis()}"
                        }
                        launch {
                            handleConnectedSocket(socket, remoteAddress)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start L2CAP CoC listener", e)
            }
        }

        // 2. Bluetooth Classic RFCOMM fallback (for bonded devices)
        try {
            val server = bluetoothAdapter?.listenUsingInsecureRfcommWithServiceRecord(
                "DisasterMeshSync",
                RFCOMM_UUID
            )
            rfcommServerSocket = server
            scope.launch {
                while (isActive && isRunning) {
                    val socket = try {
                        server?.accept() ?: break
                    } catch (_: Exception) {
                        break
                    }
                    val remoteAddress = try {
                        socket.remoteDevice?.address ?: "RFCOMM_CLIENT_${System.currentTimeMillis()}"
                    } catch (_: Exception) {
                        "RFCOMM_CLIENT_${System.currentTimeMillis()}"
                    }
                    launch {
                        handleConnectedSocket(socket, remoteAddress)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start RFCOMM listener", e)
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectBondedDevices() {
        try {
            val bonded = bluetoothAdapter?.bondedDevices ?: return
            for (dev in bonded) {
                val addr = dev.address ?: continue
                if (!activeBleSockets.containsKey(addr)) {
                    scope.launch {
                        try {
                            val sock = dev.createInsecureRfcommSocketToServiceRecord(RFCOMM_UUID)
                            sock.connect()
                            handleConnectedSocket(sock, addr)
                        } catch (_: Exception) {}
                    }
                }
            }
        } catch (_: Throwable) {}
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertising() {
        try {
            val adv = advertiser ?: bluetoothAdapter?.bluetoothLeAdvertiser ?: return
            advertiser = adv

            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .build()

            // Primary advertisement data (Service UUID + short marker)
            val markerBytes = byteArrayOf(0xD1.toByte(), 0x5A.toByte())
            val data = AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addServiceUuid(ParcelUuid(MESH_SERVICE_UUID))
                .addServiceData(ParcelUuid(MESH_SERVICE_UUID), markerBytes)
                .build()

            // Scan response carries dynamic L2CAP PSM if available
            val scanResponseBuilder = AdvertiseData.Builder()
                .setIncludeDeviceName(false)

            var hasScanResponse = false
            if (assignedL2capPsm > 0) {
                val psmBytes = ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(assignedL2capPsm.toShort()).array()
                scanResponseBuilder.addServiceData(ParcelUuid(MESH_SERVICE_UUID), psmBytes)
                hasScanResponse = true
            }

            val scanResponse = if (hasScanResponse) scanResponseBuilder.build() else null

            adv.startAdvertising(settings, data, scanResponse, advertiseCallback)
            Log.i(TAG, "BLE advertising started with PSM $assignedL2capPsm")
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to start advertising with high power: ${e.message}; attempting fallback...")
            try {
                val adv = advertiser ?: return
                val settings = AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                    .setConnectable(true)
                    .build()
                val data = AdvertiseData.Builder()
                    .setIncludeDeviceName(false)
                    .addServiceUuid(ParcelUuid(MESH_SERVICE_UUID))
                    .build()
                adv.startAdvertising(settings, data, advertiseCallback)
            } catch (ex: Throwable) {
                Log.w(TAG, "Fallback advertising also failed: ${ex.message}")
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            Log.d(TAG, "BLE Advertisement active")
        }
        override fun onStartFailure(errorCode: Int) {
            Log.w(TAG, "BLE Advertisement start failed: errorCode=$errorCode")
        }
    }

    private fun buildScanFilters(): List<ScanFilter> {
        return listOf(
            ScanFilter.Builder().setServiceUuid(ParcelUuid(MESH_SERVICE_UUID)).build()
        )
    }

    @SuppressLint("MissingPermission")
    private fun startDutyCycledScanning() {
        scanJob?.cancel()
        scanJob = scope.launch {
            val filters = buildScanFilters()
            while (isActive && isRunning) {
                try {
                    val sc = scanner ?: bluetoothAdapter?.bluetoothLeScanner
                    if (sc != null && bluetoothAdapter?.isEnabled == true) {
                        val settings = ScanSettings.Builder()
                            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
                            .setReportDelay(0)
                            .build()

                        try {
                            sc.startScan(filters, settings, scanCallback)
                        } catch (_: Throwable) {
                            sc.startScan(null, settings, scanCallback)
                        }
                        delay(8000L) // 8s scan
                        try { sc.stopScan(scanCallback) } catch (_: Throwable) {}
                    }
                } catch (_: Throwable) {}
                delay(3000L) // 3s rest
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun triggerImmediateScanAndSync() {
        scope.launch {
            try {
                val sc = scanner ?: bluetoothAdapter?.bluetoothLeScanner ?: return@launch
                if (bluetoothAdapter?.isEnabled == true) {
                    val settings = ScanSettings.Builder()
                        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                        .setReportDelay(0)
                        .build()

                    val filters = buildScanFilters()
                    try {
                        sc.startScan(filters, settings, scanCallback)
                    } catch (_: Throwable) {
                        sc.startScan(null, settings, scanCallback)
                    }
                    delay(5000L)
                    try { sc.stopScan(scanCallback) } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val device = result?.device ?: return
            val scanRecord = result.scanRecord ?: return
            if (!isMeshAdvertisement(scanRecord)) return

            val psmData = scanRecord.getServiceData(ParcelUuid(MESH_SERVICE_UUID))
            val peerPsm = if (psmData != null && psmData.size >= 2) {
                ByteBuffer.wrap(psmData).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xFFFF
            } else {
                0
            }
            handleDiscoveredPeer(device, peerPsm)
        }
    }

    private fun isMeshAdvertisement(record: ScanRecord): Boolean {
        // 1. Service UUID matches MESH_SERVICE_UUID
        val uuids = record.serviceUuids
        if (uuids != null && uuids.any { it.uuid == MESH_SERVICE_UUID }) return true

        // 2. Service Data has MESH_SERVICE_UUID
        if (record.serviceData.keys.any { it.uuid == MESH_SERVICE_UUID }) return true

        // 3. Raw wire bytes check for 0xAA, 0xFE (16-bit prefix of MESH_SERVICE_UUID)
        val raw = record.bytes ?: return false
        for (i in 0 until raw.size - 1) {
            if (raw[i] == 0xAA.toByte() && raw[i + 1] == 0xFE.toByte()) {
                return true
            }
        }
        return false
    }

    @SuppressLint("MissingPermission")
    private fun handleDiscoveredPeer(device: BluetoothDevice, peerPsm: Int) {
        val address = try { device.address } catch (_: Throwable) { null } ?: return
        if (activeBleSockets.containsKey(address) || activeGattClients.containsKey(address) || inboundGattDevices.containsKey(address)) {
            return // Already connected
        }

        val lastSeen = peerCooldownMap[address] ?: 0L
        if (System.currentTimeMillis() - lastSeen < 4000L) {
            return
        }
        peerCooldownMap[address] = System.currentTimeMillis()

        scope.launch {
            // Priority 0: If bonded/paired, try RFCOMM socket directly.
            // bondState requires BLUETOOTH_CONNECT on API 31+; a denial must not kill
            // the whole discovery coroutine before GATT fallback runs.
            val bonded = try {
                device.bondState == BluetoothDevice.BOND_BONDED
            } catch (_: SecurityException) {
                false
            }
            if (bonded) {
                try {
                    val rfcomm = device.createInsecureRfcommSocketToServiceRecord(RFCOMM_UUID)
                    rfcomm.connect()
                    handleConnectedSocket(rfcomm, address)
                    return@launch
                } catch (_: Exception) {}
            }

            // Priority 1: If peer advertises an explicit L2CAP PSM, try L2CAP CoC
            if (peerPsm > 0) {
                val connection = transportSupervisor.connectWithFailover(context, device, peerPsm)
                if (connection != null) {
                    val (_, socket) = connection
                    handleConnectedSocket(socket, address)
                    return@launch
                }
            }

            // Priority 2: Universal Zero-Pairing BLE GATT Client connection
            connectGattToPeer(device, address)
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectGattToPeer(device: BluetoothDevice, address: String) {
        try {
            Log.i(TAG, "Connecting GATT client to peer $address...")
            val gattCallback = object : BluetoothGattCallback() {
                private var servicesDiscovered = false

                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        Log.i(TAG, "GATT Client connected to $address")
                        activeGattClients[address] = Pair(gatt, 23)
                        updatePeerCount()

                        val mtuRequested = try { gatt.requestMtu(512) } catch (_: Exception) { false }
                        if (!mtuRequested) {
                            try { gatt.discoverServices() } catch (_: Exception) {}
                        }

                        // Watchdog: fallback discoverServices after 1500ms
                        scope.launch {
                            delay(1500L)
                            if (!servicesDiscovered && activeGattClients.containsKey(address)) {
                                try { gatt.discoverServices() } catch (_: Exception) {}
                            }
                        }
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        Log.i(TAG, "GATT Client disconnected from $address")
                        activeGattClients.remove(address)
                        updatePeerCount()
                        try { gatt.close() } catch (_: Exception) {}
                    }
                }

                override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                    val negotiatedMtu = if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23
                    Log.i(TAG, "GATT MTU established: $negotiatedMtu for $address")
                    activeGattClients[address] = Pair(gatt, negotiatedMtu)
                    updatePeerCount()
                    try { gatt.discoverServices() } catch (_: Exception) {}
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        servicesDiscovered = true
                        Log.i(TAG, "GATT Services discovered on $address! Subscribing notifications & triggering sync")
                        enableGattNotifications(gatt)
                        scope.launch {
                            sendBloomSummaryGatt(gatt)
                        }
                    }
                }

                override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                    handleIncomingGattChunk(gatt.device, value)
                }

                @Deprecated("Deprecated in Java")
                override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                    characteristic.value?.let { handleIncomingGattChunk(gatt.device, it) }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(context, false, gattCallback)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to connect GATT to $address", e)
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableGattNotifications(gatt: BluetoothGatt) {
        try {
            val service = gatt.getService(MESH_SERVICE_UUID) ?: return
            val charData = service.getCharacteristic(CHAR_DATA_UUID) ?: return
            gatt.setCharacteristicNotification(charData, true)

            val cccd = charData.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805F9B34FB"))
            if (cccd != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    gatt.writeDescriptor(cccd)
                }
            }
        } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    private suspend fun sendGattData(gatt: BluetoothGatt, opcode: Byte, data: ByteArray): Boolean = withContext(Dispatchers.IO) {
        val service = gatt.getService(MESH_SERVICE_UUID) ?: return@withContext false
        val charData = service.getCharacteristic(CHAR_DATA_UUID) ?: return@withContext false

        val peerEntry = activeGattClients[gatt.device.address]
        val mtu = peerEntry?.second ?: 23
        // ATT payload is mtu-3 bytes; the frame includes an 11-byte header. A lower
        // bound of 12 used to emit 23-byte writes on a 20-byte ATT payload (default MTU).
        val maxChunkBody = (mtu - 3 - GATT_CHUNK_HEADER_SIZE).coerceIn(1, 480)
        val totalChunks = ((data.size + maxChunkBody - 1) / maxChunkBody).coerceAtLeast(1)
        val seqId = gattSeqCounter.incrementAndGet().toShort()

        for (i in 0 until totalChunks) {
            val start = i * maxChunkBody
            val end = minOf(start + maxChunkBody, data.size)
            val chunkLen = end - start

            val frame = ByteArray(GATT_CHUNK_HEADER_SIZE + chunkLen)
            val buf = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN)
            buf.putShort(GATT_MAGIC)
            buf.put(opcode)
            buf.putShort(seqId)
            buf.putShort(i.toShort())
            buf.putShort(totalChunks.toShort())
            buf.putShort(chunkLen.toShort())
            buf.put(data, start, chunkLen)

            val writeSuccess = writeGattChunk(gatt, charData, frame)
            if (!writeSuccess) {
                Log.w(TAG, "GATT write failed for chunk $i/$totalChunks to ${gatt.device.address}")
                return@withContext false // do not report a failed send as delivered
            }
            delay(12L) // 12ms pacing ensures BLE hardware buffers do not overflow
        }
        true
    }

    @SuppressLint("MissingPermission")
    private suspend fun sendGattServerNotification(device: BluetoothDevice, opcode: Byte, data: ByteArray): Boolean = withContext(Dispatchers.IO) {
        val server = gattServer ?: return@withContext false
        val service = server.getService(MESH_SERVICE_UUID) ?: return@withContext false
        val charData = service.getCharacteristic(CHAR_DATA_UUID) ?: return@withContext false

        val maxChunkBody = 20 - GATT_CHUNK_HEADER_SIZE
        val totalChunks = ((data.size + maxChunkBody - 1) / maxChunkBody).coerceAtLeast(1)
        val seqId = gattSeqCounter.incrementAndGet().toShort()

        for (i in 0 until totalChunks) {
            val start = i * maxChunkBody
            val end = minOf(start + maxChunkBody, data.size)
            val chunkLen = end - start

            val frame = ByteArray(GATT_CHUNK_HEADER_SIZE + chunkLen)
            val buf = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN)
            buf.putShort(GATT_MAGIC)
            buf.put(opcode)
            buf.putShort(seqId)
            buf.putShort(i.toShort())
            buf.putShort(totalChunks.toShort())
            buf.putShort(chunkLen.toShort())
            buf.put(data, start, chunkLen)

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    server.notifyCharacteristicChanged(device, charData, false, frame)
                } else {
                    charData.value = frame
                    server.notifyCharacteristicChanged(device, charData, false)
                }
            } catch (_: Exception) {}
            delay(15L)
        }
        true
    }

    @SuppressLint("MissingPermission")
    private fun writeGattChunk(gatt: BluetoothGatt, char: BluetoothGattCharacteristic, data: ByteArray): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val res = gatt.writeCharacteristic(char, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                res == BluetoothStatusCodes.SUCCESS
            } else {
                char.value = data
                char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                gatt.writeCharacteristic(char)
            }
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun sendBloomSummaryGatt(gatt: BluetoothGatt) {
        val localBundles = try {
            shredder.getAllBundleIds(80)
        } catch (_: Exception) {
            emptyList()
        }
        val bloom = BundleBloomFilter.fromBundleIds(localBundles)

        val payload = ByteBuffer.allocate(8 + 8 + BundleBloomFilter.FILTER_SIZE_BYTES).order(ByteOrder.BIG_ENDIAN)
        payload.putLong(TimeConsensusManager.shared.getConsensusTimeMs())
        payload.putLong(TimeConsensusManager.shared.tickLamport())
        payload.put(bloom.filterBytes)

        sendGattData(gatt, OP_GATT_BLOOM, payload.array())
    }

    @Synchronized
    private fun handleIncomingGattChunk(device: BluetoothDevice, data: ByteArray) {
        // This is an untrusted ingress path: apply the same rate limiting as the socket path
        // and validate every peer-controlled count before allocating anything.
        if (!rateLimiter.allowPacket(device.address, "GATT_CHUNK")) return
        if (data.size < GATT_CHUNK_HEADER_SIZE) return
        val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val magic = buf.short
        if (magic != GATT_MAGIC) return
        val opcode = buf.get()
        val seqId = buf.short
        val chunkIdx = buf.short.toInt() and 0xFFFF
        val totalChunks = buf.short.toInt() and 0xFFFF
        val chunkLen = buf.short.toInt() and 0xFFFF
        if (totalChunks <= 0 || totalChunks > MAX_GATT_TOTAL_CHUNKS) return
        if (chunkIdx < 0 || chunkIdx >= totalChunks) return
        if (chunkLen <= 0 || chunkLen > MAX_GATT_CHUNK_BYTES) return
        if (data.size < GATT_CHUNK_HEADER_SIZE + chunkLen) return

        val chunkBytes = ByteArray(chunkLen)
        buf.get(chunkBytes)

        val key = "${device.address}_$seqId"
        val existing = reassemblyMap[key]
        if (existing != null && (existing.totalChunks != totalChunks || existing.opcode != opcode)) return
        if (existing == null && reassemblyMap.size >= MAX_GATT_REASSEMBLY_ENTRIES) return

        val assembly = existing ?: GattAssembly(seqId, opcode, totalChunks).also {
            reassemblyMap[key] = it
        }
        if (assembly.chunks.containsKey(chunkIdx)) return // duplicate chunk, ignore
        if (assembly.totalBytes + chunkBytes.size > MAX_GATT_ASSEMBLY_BYTES) return
        assembly.chunks[chunkIdx] = chunkBytes
        assembly.totalBytes += chunkBytes.size

        if (assembly.chunks.size >= totalChunks) {
            // Synchronized method: no other callback can complete/remove this assembly.
            reassemblyMap.remove(key)
            val completeData = ByteArray(assembly.totalBytes)
            var offset = 0
            for (index in 0 until totalChunks) {
                val part = assembly.chunks[index] ?: return // missing chunk -> malformed sequence
                System.arraycopy(part, 0, completeData, offset, part.size)
                offset += part.size
            }

            when (opcode) {
                OP_GATT_BUNDLE -> {
                    val frame = if (completeData.size == 4096) completeData else completeData.copyOf(4096)
                    router.processIngressPacket(frame)
                    Log.i(TAG, "GATT: Ingress packet 4,096 bytes successfully delivered from ${device.address}")
                }
                OP_GATT_BLOOM -> handleIncomingGattBloom(device, completeData)
            }
        }
    }

    private fun handleIncomingGattBloom(device: BluetoothDevice, data: ByteArray) {
        if (data.size < 8 + 8 + BundleBloomFilter.FILTER_SIZE_BYTES) return
        val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val peerTime = buf.long
        val peerLamport = buf.long
        val filterBytes = ByteArray(BundleBloomFilter.FILTER_SIZE_BYTES)
        buf.get(filterBytes)

        TimeConsensusManager.shared.recordPeerTimestamp(peerTime)
        TimeConsensusManager.shared.witnessLamport(peerLamport)

        val peerBloom = BundleBloomFilter(filterBytes)
        val localBundles = shredder.getAllBundleIds(80)
        val toSend = localBundles.filter { !peerBloom.mightContain(it) }.take(10)

        // Send missing bundles back to peer over GATT
        scope.launch {
            val gattEntry = activeGattClients[device.address]
            if (gattEntry != null) {
                for (id in toSend) {
                    val bundleBytes = shredder.retrieveBundle(id)
                    if (bundleBytes != null) {
                        val frame = if (bundleBytes.size == 4096) bundleBytes else bundleBytes.copyOf(4096)
                        sendGattData(gattEntry.first, OP_GATT_BUNDLE, frame)
                    }
                }
            } else {
                for (id in toSend) {
                    val bundleBytes = shredder.retrieveBundle(id)
                    if (bundleBytes != null) {
                        val frame = if (bundleBytes.size == 4096) bundleBytes else bundleBytes.copyOf(4096)
                        sendGattServerNotification(device, OP_GATT_BUNDLE, frame)
                    }
                }
            }
        }
    }

    private suspend fun handleConnectedSocket(socket: BluetoothSocket, remoteAddress: String) = withContext(Dispatchers.IO) {
        val existing = activeBleSockets.put(remoteAddress, socket)
        if (existing != null && existing !== socket) {
            try { existing.close() } catch (_: Exception) {}
        }
        updatePeerCount()

        try {
            val input: InputStream = socket.inputStream

            // 1. Initial epidemic Bloom filter inventory sync
            performBloomSync(socket)

            // 2. Keep socket alive and stream live packets in both directions
            val readBuf = ByteArray(4096)
            while (isActive && isRunning && socket.isConnected) {
                val opByte = input.read()
                if (opByte == -1) break

                when (opByte.toByte()) {
                    MSG_BLOOM_SUMMARY -> {
                        handleBloomSummary(socket, input)
                    }
                    MSG_BUNDLE_PAYLOAD -> {
                        if (readExact(input, readBuf)) {
                            if (rateLimiter.allowPacket(remoteAddress, "BUNDLE")) {
                                router.processIngressPacket(readBuf.clone())
                            }
                        } else {
                            break
                        }
                    }
                    MSG_INVENTORY_OFFER -> {
                        handleLegacyInventoryOffer(socket, input)
                    }
                    MSG_INVENTORY_WANT -> {
                        handleLegacyInventoryWant(socket, input)
                    }
                    else -> {}
                }
            }
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
            activeBleSockets.remove(remoteAddress, socket)
            updatePeerCount()
        }
    }

    private fun writeFrameSafe(socket: BluetoothSocket, opcode: Byte, data: ByteArray): Boolean {
        return try {
            synchronized(socket) {
                if (socket.isConnected) {
                    val out: OutputStream = socket.outputStream
                    out.write(opcode.toInt())
                    out.write(data)
                    out.flush()
                    true
                } else false
            }
        } catch (_: Exception) {
            false
        }
    }

    fun broadcastPacket(packet: ByteArray) {
        if (isStealthMode) {
            Log.w(TAG, "RF RADIO SILENCE: Broadcast suppressed to prevent hostile SIGINT detection.")
            return
        }
        scope.launch {
            val frame = if (packet.size == 4096) packet else packet.copyOf(4096)
            var delivered = 0

            // 1. Push over active L2CAP/RFCOMM sockets
            for ((addr, socket) in activeBleSockets) {
                if (writeFrameSafe(socket, MSG_BUNDLE_PAYLOAD, frame)) {
                    delivered++
                } else {
                    activeBleSockets.remove(addr, socket)
                    try { socket.close() } catch (_: Exception) {}
                }
            }

            // 2. Push over active GATT Client connections
            for ((addr, gattPair) in activeGattClients) {
                try {
                    sendGattData(gattPair.first, OP_GATT_BUNDLE, frame)
                    delivered++
                } catch (e: Exception) {
                    activeGattClients.remove(addr)
                    try { gattPair.first.close() } catch (_: Exception) {}
                }
            }

            // 3. Push over active inbound GATT Server devices
            for ((addr, dev) in inboundGattDevices) {
                if (!activeGattClients.containsKey(addr)) {
                    try {
                        sendGattServerNotification(dev, OP_GATT_BUNDLE, frame)
                        delivered++
                    } catch (_: Exception) {}
                }
            }

            updatePeerCount()

            if (delivered == 0) {
                triggerImmediateScanAndSync()
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun burstTransmit(packet: ByteArray, burstDurationMs: Long = 150L) {
        scope.launch {
            try {
                if (isStealthMode) {
                    startAdvertising()
                }
                val frame = if (packet.size == 4096) packet else packet.copyOf(4096)
                for ((_, socket) in activeBleSockets) {
                    writeFrameSafe(socket, MSG_BUNDLE_PAYLOAD, frame)
                }
                for ((_, gattPair) in activeGattClients) {
                    try { sendGattData(gattPair.first, OP_GATT_BUNDLE, frame) } catch (_: Exception) {}
                }
                for ((addr, dev) in inboundGattDevices) {
                    if (!activeGattClients.containsKey(addr)) {
                        try { sendGattServerNotification(dev, OP_GATT_BUNDLE, frame) } catch (_: Exception) {}
                    }
                }
                delay(burstDurationMs)
            } finally {
                if (isStealthMode) {
                    try { advertiser?.stopAdvertising(advertiseCallback) } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun performBloomSync(socket: BluetoothSocket) {
        val localBundles = shredder.getAllBundleIds(80)
        val bloom = BundleBloomFilter.fromBundleIds(localBundles)

        val payload = ByteBuffer.allocate(8 + 8 + BundleBloomFilter.FILTER_SIZE_BYTES).order(ByteOrder.BIG_ENDIAN)
        payload.putLong(TimeConsensusManager.shared.getConsensusTimeMs())
        payload.putLong(TimeConsensusManager.shared.tickLamport())
        payload.put(bloom.filterBytes)

        writeFrameSafe(socket, MSG_BLOOM_SUMMARY, payload.array())
    }

    private fun handleBloomSummary(socket: BluetoothSocket, input: InputStream) {
        val summaryBytes = ByteArray(8 + 8 + BundleBloomFilter.FILTER_SIZE_BYTES)
        if (!readExact(input, summaryBytes)) return

        val buf = ByteBuffer.wrap(summaryBytes).order(ByteOrder.BIG_ENDIAN)
        val peerTime = buf.long
        val peerLamport = buf.long
        val filterBytes = ByteArray(BundleBloomFilter.FILTER_SIZE_BYTES)
        buf.get(filterBytes)

        TimeConsensusManager.shared.recordPeerTimestamp(peerTime)
        TimeConsensusManager.shared.witnessLamport(peerLamport)

        val peerBloom = BundleBloomFilter(filterBytes)
        val localBundles = shredder.getAllBundleIds(80)
        val toSend = localBundles.filter { !peerBloom.mightContain(it) }.take(15)

        for (id in toSend) {
            val bundleBytes = shredder.retrieveBundle(id)
            if (bundleBytes != null) {
                val frame = if (bundleBytes.size == 4096) bundleBytes else bundleBytes.copyOf(4096)
                writeFrameSafe(socket, MSG_BUNDLE_PAYLOAD, frame)
            }
        }
    }

    private fun handleLegacyInventoryOffer(socket: BluetoothSocket, input: InputStream) {
        val countBuf = ByteArray(4)
        if (!readExact(input, countBuf)) return
        val peerCount = ByteBuffer.wrap(countBuf).int.coerceIn(0, 100)

        val wantedList = mutableListOf<ByteArray>()
        for (i in 0 until peerCount) {
            val bundleId = ByteArray(32)
            if (!readExact(input, bundleId)) return
            if (shredder.retrieveBundle(bundleId) == null) {
                wantedList.add(bundleId)
            }
        }

        val wantBuf = ByteBuffer.allocate(4 + wantedList.size * 32).order(ByteOrder.BIG_ENDIAN)
        wantBuf.putInt(wantedList.size)
        for (id in wantedList) {
            val id32 = if (id.size == 32) id else id.copyOf(32)
            wantBuf.put(id32)
        }
        writeFrameSafe(socket, MSG_INVENTORY_WANT, wantBuf.array())
    }

    private fun handleLegacyInventoryWant(socket: BluetoothSocket, input: InputStream) {
        val countBuf = ByteArray(4)
        if (!readExact(input, countBuf)) return
        val wantCount = ByteBuffer.wrap(countBuf).int.coerceIn(0, 100)

        for (i in 0 until wantCount) {
            val reqId = ByteArray(32)
            if (!readExact(input, reqId)) return
            val bundleBytes = shredder.retrieveBundle(reqId)
            if (bundleBytes != null) {
                val frame = if (bundleBytes.size == 4096) bundleBytes else bundleBytes.copyOf(4096)
                writeFrameSafe(socket, MSG_BUNDLE_PAYLOAD, frame)
            }
        }
    }

    private fun readExact(input: InputStream, buffer: ByteArray): Boolean {
        var total = 0
        while (total < buffer.size) {
            val count = input.read(buffer, total, buffer.size - total)
            if (count == -1) return false
            total += count
        }
        return true
    }
}
