package network.disaster.management

import network.disaster.management.localai.LocalAirGapManager
import network.disaster.management.localai.OnDeviceTacticalAdvisor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** START triage must be a sign-based rule engine, and air-gap status must be checked, not asserted. */
class LocalAdvisorTest {

    private val advisor = OnDeviceTacticalAdvisor()

    @Test
    fun testStartTriageGoldenVectors() {
        assertEquals("RED", advisor.triageStart(false, 32, true, true).priorityCode)
        assertEquals("RED", advisor.triageStart(false, 16, true, true, severeHemorrhage = true).priorityCode)
        assertEquals("GREEN", advisor.triageStart(true, 16, true, true).priorityCode)
        assertEquals("YELLOW", advisor.triageStart(false, 16, true, true).priorityCode)
        assertEquals("BLACK", advisor.triageStart(false, 0, false, false).priorityCode)
    }

    @Test
    fun testProseContainingOkInsideAnotherWordIsNotGreen() {
        val result = advisor.triageDistress("I am looking at a book")
        assertFalse("Substring 'ok' in 'look' must not produce a GREEN triage", result.priorityCode == "GREEN")
    }

    @Test
    fun testAirGapAuditReflectsWanCapability() {
        assertTrue(LocalAirGapManager.auditAirGapStatus(false).isAirGapped)
        assertFalse("INTERNET permission/WAN must not be reported as air-gapped",
            LocalAirGapManager.auditAirGapStatus(true).isAirGapped)
    }
}
