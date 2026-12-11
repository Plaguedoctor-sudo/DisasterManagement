package network.disaster.management.localai

import android.content.Context
import android.content.pm.PackageManager

object LocalAirGapManager {

    data class AirGapAuditResult(
        val isAirGapped: Boolean,
        val policyTitle: String,
        val networkPolicySummary: String,
        val storagePolicySummary: String,
        val intelligenceSummary: String,
        val physicalMeshSummary: String,
        val auditTimestamp: Long = System.currentTimeMillis()
    )

    fun auditAirGapStatus(context: Context): AirGapAuditResult =
        auditAirGapStatus(isInternetPermissionGranted(context))

    /** Pure overload so the audit can be tested without an Android device. */
    fun auditAirGapStatus(wanCapabilityPresent: Boolean): AirGapAuditResult {
        val gapped = !wanCapabilityPresent
        return AirGapAuditResult(
            isAirGapped = gapped,
            policyTitle = if (gapped) "STRICT AIR-GAP ENFORCEMENT PROTOCOL" else "AIR-GAP NOT VERIFIED",
            networkPolicySummary = if (gapped) {
                "No outbound WAN capability detected. Local RF transports only."
            } else {
                "INTERNET permission and/or a WAN transport is present. Outbound sockets are possible; " +
                    "this installation is NOT provably air-gapped."
            },
            storagePolicySummary = "SQLCipher encrypted local database with Hardware KeyStore master key; no remote replication.",
            intelligenceSummary = "On-device deterministic triage engine; no external API calls from that component.",
            physicalMeshSummary = "Peer-to-peer RF only: BLE, Wi-Fi Direct/P2P, local LAN, acoustic and optical transports."
        )
    }

    private fun isInternetPermissionGranted(context: Context): Boolean = try {
        context.packageManager.checkPermission(
            android.Manifest.permission.INTERNET,
            context.packageName
        ) == PackageManager.PERMISSION_GRANTED
    } catch (_: Exception) {
        // Fail closed: if we cannot verify, do not claim an air gap.
        true
    }
}
