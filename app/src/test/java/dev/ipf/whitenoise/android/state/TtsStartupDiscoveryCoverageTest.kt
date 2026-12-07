package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTextToSpeech

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TtsStartupDiscoveryCoverageTest {
    /** Creating the app state and bootstrapping to Ready leave text-to-speech undiscovered and unbound. */
    @Test
    fun startupDoesNotDiscoverTts() =
        runBlocking {
            val fixture =
                NotificationBootstrapTestFixture(
                    context = ApplicationProvider.getApplicationContext(),
                    accounts = listOf(AccountSummaryFfi("self", "11".repeat(32), true, false, false, true, false)),
                    emitStartupNotification = false,
                    localDisplayName = null,
                    onUserProfile = { null },
                )
            try {
                fixture.bootstrap()

                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertNull("startup must not open a speech engine", ShadowTextToSpeech.getLastTextToSpeechInstance())
                assertFalse(fixture.appState.readAloud.ttsDiscoveryComplete)
            } finally {
                fixture.close()
            }
        }
}
