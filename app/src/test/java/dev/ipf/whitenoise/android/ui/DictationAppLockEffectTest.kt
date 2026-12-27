package dev.ipf.whitenoise.android.ui

import android.app.Application
import android.hardware.biometrics.BiometricManager
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness
import dev.ipf.whitenoise.android.audio.canRetryComposerAudio
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.stateBAccount
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowLooper

/** What the app does to a dictation when its real lock screen shows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DictationAppLockEffectTest : ConversationDictationControllerHarness() {
    @get:Rule val composeRule = createComposeRule()

    /** A failed dictation still offers its recording once the app is unlocked. */
    @Test
    fun aWaitingRecordingSurvivesTheLockScreen() =
        runTest {
            val context: Application = RuntimeEnvironment.getApplication()
            val biometrics = context.getSystemService(BiometricManager::class.java)
            Shadow.extract<ShadowBiometricManager>(biometrics).setCanAuthenticate(true)
            val app =
                NotificationBootstrapTestFixture(
                    context = context,
                    emitStartupNotification = false,
                    accounts = listOf(stateBAccount("account-a", "self")),
                )
            app.bootstrap()
            val f = fixture(draft = TextFieldValue(""))
            assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")))
            f.platform.tracksCallerAudioDisposal = true
            f.platform.pendingCallerAudio = true
            f.controller.interruptForAudioFocusLoss()
            assertTrue(f.controller.canRetryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP)))
            val visible = mutableStateOf(true)
            val lock = app.appState.appLock
            try {
                composeRule.setContent {
                    if (visible.value) {
                        ConversationDictationMicrophoneEffects(app.appState, f.controller, f.controller.state)
                    }
                }
                composeRule.runOnIdle {
                    app.appState.setAppInForeground(true)
                    lock.updateRequired(true)
                }
                composeRule.waitUntil(LOCK_TIMEOUT_MILLIS) {
                    shadowOf(Looper.getMainLooper()).idle()
                    lock.screenVisible
                }
                composeRule.waitForIdle()
                composeRule.runOnIdle {
                    lock.markUnlockSucceeded()
                    f.controller.onAppForegrounded()
                }

                assertTrue("the lock destroyed the recording", f.platform.pendingCallerAudio)
                val access = f.controller.composerAccess(ACCOUNT, GROUP)
                assertTrue(f.controller.canRetryComposerAudio(access))
            } finally {
                composeRule.runOnIdle {
                    lock.updateRequired(false)
                    app.appState.setAppInForeground(false)
                    visible.value = false
                }
                composeRule.waitForIdle()
                ShadowLooper.idleMainLooper()
                app.close()
            }
        }

    private companion object {
        const val LOCK_TIMEOUT_MILLIS = 5_000L
    }
}
