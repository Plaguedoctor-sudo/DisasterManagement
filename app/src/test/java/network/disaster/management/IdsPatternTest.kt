package network.disaster.management

import network.disaster.management.security.ActiveAdversaryDefense
import org.junit.Assert.assertTrue
import org.junit.Test

/** The hardened IDS must catch SQL comment markers and shell chaining it previously missed. */
class IdsPatternTest {

    @Test
    fun testSqlCommentMarkersAreDetected() {
        for (payload in listOf("admin' --", "1'/*", "UNION SELECT", "OR 1=1")) {
            val result = ActiveAdversaryDefense.inspectPayload(payload)
            assertTrue("Expected SQLi detection for: $payload", result.isThreat && result.threatCategory == "SQL_INJECTION")
        }
    }

    @Test
    fun testShellChainingIsDetected() {
        for (payload in listOf("file.txt && id", "file.txt\nwhoami", "\$(id)")) {
            val result = ActiveAdversaryDefense.inspectPayload(payload)
            assertTrue("Expected RCE detection for: $payload", result.isThreat)
        }
    }
}
