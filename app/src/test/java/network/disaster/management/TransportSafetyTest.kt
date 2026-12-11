package network.disaster.management

import network.disaster.management.storage.SafePaths
import network.disaster.management.transport.optical.FountainQrCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Malformed optical input must not hang; remote filenames must not escape media dirs. */
class TransportSafetyTest {

    @Test(timeout = 2000)
    fun testMalformedFountainDegreeIsRejected() {
        val codec = FountainQrCodec()
        val raw = java.nio.ByteBuffer.allocate(5 + FountainQrCodec.CHUNK_SIZE)
            .putInt(1)
            .put(255.toByte())
            .put(ByteArray(FountainQrCodec.CHUNK_SIZE))
            .array()
        assertNull("A crafted degree must be rejected, not loop forever", codec.deserializeFromQr(raw))
        assertFalse(FountainQrCodec.LTDecoder().addDroplet(
            FountainQrCodec.Droplet(1, 255, ByteArray(FountainQrCodec.CHUNK_SIZE))
        ))
        try {
            FountainQrCodec.getDropletBlocks(1, 255)
            throw AssertionError("Invalid degree must throw")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun testSafeFilenameHandling() {
        assertEquals("x", SafePaths.basename("../../shared_prefs/x"))
        assertEquals("x", SafePaths.basename("..\\..\\x"))
        assertNull(SafePaths.basename(".."))
        assertNull(SafePaths.basename(null))

        val dir = File(System.getProperty("java.io.tmpdir"), "dm_safe_paths")
        val escaped = SafePaths.resolveInside(dir, "../../etc/passwd")
        assertTrue(escaped == null || escaped.canonicalPath.startsWith(dir.canonicalPath + File.separator))
    }
}
