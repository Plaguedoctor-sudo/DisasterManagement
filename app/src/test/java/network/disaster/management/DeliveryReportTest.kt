package network.disaster.management

import network.disaster.management.transport.BroadcastReport
import network.disaster.management.transport.TransportAttempt
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Delivery reporting must never claim confirmed delivery without a receipt. */
class DeliveryReportTest {

    @Test
    fun testReportDistinguishesAttemptFromDelivery() {
        val report = BroadcastReport(listOf(
            TransportAttempt("BLE mesh", 2, null),
            TransportAttempt("Wi-Fi mesh", 0, null),
            TransportAttempt("Wi-Fi Direct", 0, "supervisor unavailable")
        ))
        assertTrue(report.anyAttempted)
        assertTrue(report.describe().contains("delivery unconfirmed"))
        assertTrue(report.describe().contains("no peers"))
        assertTrue(report.describe().contains("failed"))
    }

    @Test
    fun testNoPeersIsNotSuccess() {
        val report = BroadcastReport(listOf(TransportAttempt("BLE mesh", 0, null)))
        assertFalse(report.anyAttempted)
    }
}
