package network.disaster.management

import network.disaster.management.security.NetworkQuarantineManager
import network.disaster.management.transport.BundleBloomFilter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/** Bloom filtering must use the whole bundle ID and quarantine must normalize keys consistently. */
class BloomAndQuarantineTest {

    private val random = SecureRandom()

    @Test
    fun testNoFalseNegativesAndBoundedFalsePositives() {
        val ids = List(80) { ByteArray(32).also { random.nextBytes(it) } }
        val bloom = BundleBloomFilter.fromBundleIds(ids)

        for (id in ids) {
            assertTrue("A present bundle must never be reported missing", bloom.mightContain(id))
        }

        var falsePositives = 0
        repeat(10_000) {
            val absent = ByteArray(32).also { random.nextBytes(it) }
            if (bloom.mightContain(absent)) falsePositives++
        }
        // A 256-bit filter with 3 hashes and 80 entries has ~22% expected FP rate;
        // the old hash made it worse by ignoring most of the ID. Keep the honest bound.
        assertTrue("FP rate $falsePositives/10000 exceeds the documented bound",
            falsePositives < 3500)
    }

    @Test
    fun testAllIdBytesContributeToHash() {
        val a = ByteArray(32) { 0x01 }
        val b = ByteArray(32) { 0x01 }.also { it[1] = 0x02 }
        val bloom = BundleBloomFilter.fromBundleIds(listOf(a))
        assertFalse("Differing IDs must not be conflated", bloom.mightContain(b))
    }

    @Test
    fun testQuarantineKeysAreNormalizedOnWriteAndRead() {
        val manager = NetworkQuarantineManager
        manager.clearAll()
        manager.quarantineIp("::ffff:10.0.0.5", "hostile probe")
        assertTrue(manager.isQuarantined("10.0.0.5"))
        assertTrue(manager.isQuarantined("///10.0.0.5"))
        manager.releaseIp("///10.0.0.5")
        assertFalse(manager.isQuarantined("10.0.0.5"))
    }
}
