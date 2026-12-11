package network.disaster.management.transport

/**
 * High-performance 256-bit (32-byte) Bloom filter optimized for low-bandwidth BLE mesh exchanges.
 * Uses 3 non-cryptographic projections across the 32-byte bundle ID to summarize local inventory
 * in a single 32-byte wire payload.
 */
class BundleBloomFilter(val filterBytes: ByteArray = ByteArray(FILTER_SIZE_BYTES)) {

    companion object {
        const val FILTER_SIZE_BYTES = 32
        const val BIT_COUNT = 256

        fun fromBundleIds(bundleIds: List<ByteArray>): BundleBloomFilter {
            val bloom = BundleBloomFilter()
            for (id in bundleIds) {
                bloom.add(id)
            }
            return bloom
        }
    }

    fun add(bundleId: ByteArray) {
        val (h1, h2, h3) = computeIndices(bundleId)
        setBit(h1)
        setBit(h2)
        setBit(h3)
    }

    /**
     * Returns false if bundleId is definitely NOT in the filter (zero false negatives).
     * Returns true if bundleId might be in the filter.
     */
    fun mightContain(bundleId: ByteArray): Boolean {
        val (h1, h2, h3) = computeIndices(bundleId)
        return isBitSet(h1) && isBitSet(h2) && isBitSet(h3)
    }

    private fun setBit(bitIndex: Int) {
        val b = bitIndex and 0xFF
        val bytePos = b ushr 3
        val bitPos = b and 0x07
        filterBytes[bytePos] = (filterBytes[bytePos].toInt() or (1 shl bitPos)).toByte()
    }

    private fun isBitSet(bitIndex: Int): Boolean {
        val b = bitIndex and 0xFF
        val bytePos = b ushr 3
        val bitPos = b and 0x07
        return (filterBytes[bytePos].toInt() and (1 shl bitPos)) != 0
    }

    private fun computeIndices(bundleId: ByteArray): Triple<Int, Int, Int> {
        // FNV-1a and djb2 over ALL bytes. The previous implementation masked with
        // 0xFF, so only bytes 1, 3 and 5 contributed and the filter had a high
        // false-positive rate that silently hid missing bundles.
        var fnv = 2166136261L.toInt()
        var djb = 5381L
        for (byte in bundleId) {
            val value = byte.toInt() and 0xFF
            fnv = (fnv xor value) * 16777619
            djb = djb * 33 + value
        }
        val h1 = fnv and 0xFF
        val h2 = djb.toInt() and 0xFF
        val h3 = (h1 + h2) and 0xFF
        return Triple(h1, h2, h3)
    }
}
