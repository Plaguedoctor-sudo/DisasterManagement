package network.disaster.management

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented smoke test. Run with a real device/emulator:
 *   ./gradlew connectedAndroidTest
 *
 * This is NOT a two-device mesh test. Real peer discovery, acoustic transfer,
 * optical QR decode and Keystore behaviour still require a written two-device
 * field trial with two physical handsets.
 */
@RunWith(AndroidJUnit4::class)
class DeviceSmokeTest {

    @Test
    fun mainActivityRendersMacroActions() {
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withId(R.id.btnQuickSafe)).check(matches(isDisplayed()))
            onView(withId(R.id.btnQuickTrapped)).check(matches(isDisplayed()))
            onView(withId(R.id.btnEmergencySosBig)).check(matches(isDisplayed()))
        }
    }
}
