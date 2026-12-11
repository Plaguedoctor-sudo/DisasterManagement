package network.disaster.management

import network.disaster.management.map.ActorClassification
import network.disaster.management.model.FeedMessage
import network.disaster.management.model.MessageType
import network.disaster.management.security.HostileActorDetector
import network.disaster.management.security.SsrfProtectionValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Numeric/encoded SSRF literals and repeated-message trust dedup. */
class SsrfAndHostileTest {

    @Test
    fun testSsrfNumericAndMappedLoopbackAreRejected() {
        val validator = SsrfProtectionValidator
        assertFalse(validator.validateEndpointUrl("http://2852039166/").isValid)
        assertFalse(validator.validateEndpointUrl("http://127.1/").isValid)
        assertFalse(validator.validateEndpointUrl("http://[::ffff:127.0.0.1]/").isValid)
    }

    @Test
    fun testRepeatedIdenticalProbeDoesNotEscalateTrustForever() {
        val detector = HostileActorDetector()
        val base = 1_700_000_000_000L
        var last = detector.analyzeMessage(
            FeedMessage("m0", "g", "ProbePeer", "SEND EXACT GPS", MessageType.TEXT, timestamp = base),
            emptyList()
        )
        for (i in 1..5) {
            last = detector.analyzeMessage(
                FeedMessage("m$i", "g", "ProbePeer", "SEND EXACT GPS", MessageType.TEXT, timestamp = base + i * 1000L),
                emptyList()
            )
        }
        assertEquals("Trust must be decremented once for a repeated anomaly", 45, last.trustScore)
        assertEquals(ActorClassification.SUSPICIOUS_ACTOR, last.classification)
    }
}
