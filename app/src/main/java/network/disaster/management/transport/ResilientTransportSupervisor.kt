package network.disaster.management.transport

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.media.AudioRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

data class TransportAttempt(val transport: String, val peers: Int, val error: String?)

/**
 * Reports what was attempted, NOT what was delivered. There is no ACK/receipt
 * protocol yet, so "peers" is the number of live links at send time. Callers
 * must not describe this as confirmed delivery.
 */
data class BroadcastReport(val attempts: List<TransportAttempt>) {
    val totalPeers: Int get() = attempts.sumOf { it.peers }
    val anyAttempted: Boolean get() = attempts.any { it.peers > 0 && it.error == null }
    fun describe(): String = if (attempts.isEmpty()) {
        "no transports available"
    } else {
        attempts.joinToString(", ") { a ->
            when {
                a.error != null -> "${a.transport}: failed (${a.error})"
                a.peers == 0 -> "${a.transport}: no peers"
                else -> "${a.transport}: sent to ${a.peers} peer(s), delivery unconfirmed"
            }
        }
    }
}

class ResilientTransportSupervisor {
    companion object {
        val RFCOMM_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        fun broadcastEverywhere(packet: ByteArray): BroadcastReport {
            val attempts = mutableListOf<TransportAttempt>()

            fun attempt(name: String, peers: Int, send: () -> Unit) {
                val error = try {
                    send()
                    null
                } catch (e: Throwable) {
                    e.message ?: e::class.simpleName
                }
                attempts.add(TransportAttempt(name, peers, error))
            }

            attempt("Wi-Fi mesh", WifiMeshSupervisor.shared?.getActivePeerCount() ?: 0) {
                WifiMeshSupervisor.shared?.broadcastPacket(packet)
                    ?: throw IllegalStateException("supervisor unavailable")
            }
            attempt("Wi-Fi Direct", WifiDirectMeshSupervisor.shared?.getActivePeerCount() ?: 0) {
                WifiDirectMeshSupervisor.shared?.broadcastPacket(packet)
                    ?: throw IllegalStateException("supervisor unavailable")
            }
            attempt("BLE mesh", BleMeshSupervisor.shared?.getActivePeerCount() ?: 0) {
                BleMeshSupervisor.shared?.broadcastPacket(packet)
                    ?: throw IllegalStateException("supervisor unavailable")
            }
            return BroadcastReport(attempts)
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    suspend fun connectWithFailover(context: android.content.Context, device: BluetoothDevice, psm: Int): Pair<String, BluetoothSocket>? = withContext(Dispatchers.IO) {
        val hasBtConnect = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else {
            androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }

        if (!hasBtConnect) {
            return@withContext null
        }

        // 1. Attempt L2CAP Connection-Oriented Channel if dynamic PSM is provided (Android 10+)
        if (psm > 0 && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            var l2cap: BluetoothSocket? = null
            try {
                l2cap = device.createInsecureL2capChannel(psm)
                l2cap.connect()
                return@withContext Pair("L2CAP", l2cap)
            } catch (_: Exception) {
                try { l2cap?.close() } catch (_: Exception) {}
            }
        }

        // 2. Fallback to RFCOMM socket
        var rfcomm: BluetoothSocket? = null
        try {
            rfcomm = device.createInsecureRfcommSocketToServiceRecord(RFCOMM_UUID)
            rfcomm.connect()
            Pair("RFCOMM", rfcomm)
        } catch (_: Exception) {
            try { rfcomm?.close() } catch (_: Exception) {}
            null
        }
    }

    suspend fun transmitPacket(socket: BluetoothSocket, data: ByteArray): Boolean = withContext(Dispatchers.IO) {
        try {
            val out: OutputStream = socket.outputStream
            out.write(data)
            out.flush()
            true
        } catch (_: Exception) {
            false
        }
    }

    suspend fun receiveExact(socket: BluetoothSocket, buffer: ByteArray): Boolean = withContext(Dispatchers.IO) {
        try {
            val input: InputStream = socket.inputStream
            var readTotal = 0
            while (readTotal < buffer.size) {
                val count = input.read(buffer, readTotal, buffer.size - readTotal)
                if (count == -1) return@withContext false
                readTotal += count
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun executeAcousticSafe(recorder: AudioRecord, fallbackAction: () -> Unit) {
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                fallbackAction()
                return
            }
            recorder.startRecording()
        } catch (_: Exception) {
            fallbackAction()
        }
    }
}
