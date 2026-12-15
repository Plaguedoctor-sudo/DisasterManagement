package network.disaster.management

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Lightweight instrumented test. It does not launch MainActivity: starting the full
 * app under instrumentation currently ANRs on this device (foreground service +
 * startup self-tests), which is itself an open reliability issue.
 *
 * Run with: ./gradlew connectedAndroidTest
 *
 * This is NOT a two-device mesh test. Real peer discovery, acoustic transfer, optical
 * QR decode and Keystore behavior require a written two-device field trial.
 */
@RunWith(AndroidJUnit4::class)
class DeviceSmokeTest {

    @Test
    fun appPackageAndResourcesAreAvailable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("network.disaster.management", context.packageName)
        assertTrue(context.getString(R.string.app_name).isNotEmpty())
    }
}
