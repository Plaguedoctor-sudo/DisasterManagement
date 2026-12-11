package network.disaster.management

import network.disaster.management.crypto.NativeMemoryLock
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * JVM unit tests exercise the non-native fallback (System.loadLibrary fails here).
 * They verify that an unknown address is no longer silently treated as a zero key.
 */
class NativeMemoryLockTest {

    @Test
    fun testFallbackRoundTripAndStrictAddressValidation() {
        val lock = NativeMemoryLock()
        val address = lock.allocateLockedMemory(64)
        assertNotEquals(0L, address)

        val secret = ByteArray(32) { (it + 1).toByte() }
        lock.writeLockedBytes(address, secret, secret.size)
        assertArrayEquals(secret, lock.readLockedBytes(address, secret.size))

        lock.wipeAndFree(address, 64)
        try {
            lock.readLockedBytes(address, 32)
            throw AssertionError("Reading a freed address must fail instead of returning a zero key")
        } catch (expected: IllegalStateException) {
            // expected
        }
    }

    @Test(expected = IllegalStateException::class)
    fun testUnknownAddressIsRejected() {
        val lock = NativeMemoryLock()
        lock.writeLockedBytes(42L, ByteArray(4), 4)
    }
}
