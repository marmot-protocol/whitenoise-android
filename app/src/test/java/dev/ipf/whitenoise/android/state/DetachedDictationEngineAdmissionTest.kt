package dev.ipf.whitenoise.android.state

import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.ACCOUNT
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.GROUP
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.key
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTargetValidation
import dev.ipf.whitenoise.android.translation.TranslationEngine
import dev.ipf.whitenoise.android.translation.TranslationEngineIdentity
import dev.ipf.whitenoise.android.translation.TranslationPreferences
import dev.ipf.whitenoise.android.translation.TranslationTrust
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowKeyguardManager
import kotlin.coroutines.CoroutineContext

/** The detached translator setup can finish while the same App Lock probe is still pending. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [ScriptedBiometricManagerShadow::class])
internal class DetachedDictationEngineAdmissionTest : ComposerExpansionDestructiveLifecycleFixture() {
    /** Verified grace lets the pending setup submit once and send the translation. */
    @Test
    fun detachedEngineReadyDuringCredentialProbeWaitsForVerifiedGrace() = checkEngineReadiness(verified = true)

    /** An indeterminate credential check ends Send and keeps the original off the translator. */
    @Test
    fun detachedEngineReadyDuringIndeterminateProbeRetainsWords() = checkEngineReadiness(verified = false)

    private fun checkEngineReadiness(verified: Boolean) =
        runWithMainLoop {
            val dispatcher = HeldProbeDispatcher()
            val app = fixture(attachConversationController = false, appLockPersistenceDispatcher = dispatcher).appState
            val context = ApplicationProvider.getApplicationContext<Context>()
            TranslationPreferences(context).acceptProviderNotice()
            val choice = context.capturedDictationTranslationChoice()
            val enteredSetup = CompletableDeferred<Unit>()
            val finishSetup = CompletableDeferred<Unit>()
            val engine = RecordingEngine()
            val sent = mutableListOf<String>()
            val fixture =
                ConversationDictationControllerHarness().fixture(
                    draft = TextFieldValue(""),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    detachedTranslation = { target, selected ->
                        app.dictation.detachedDictationTranslation(
                            target.copy(accountRef = ACCOUNT_REF, groupIdHex = GROUP_ID),
                            selected,
                        ) {
                            enteredSetup.complete(Unit)
                            finishSetup.await()
                            engine
                        }
                    },
                    translationAppLock = app.dictation.translationAppLock,
                    sendTranscriptIfOriginUnchanged = { request ->
                        request.beginDispatch().also { if (it) sent += request.payload }
                    },
                )
            try {
                startWithUnlockedApp(app)
                val controller = fixture.controller
                val original = "original words"
                assertTrue(controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""), outgoingTranslation = choice))
                controller.send()
                fixture.platform.listener.onResult(original)
                withTimeout(5_000) { enteredSetup.await() }

                dispatcher.hold = true
                app.suppression = app.suppression.onBackground()
                app.appLock.onAppBackgrounded()
                assertTrue(app.appLock.hasPendingBackgroundGrace())
                finishSetup.complete(Unit)
                yield()
                assertTrue(controller.state is ConversationDictationState.Processing)
                assertTrue(engine.words.isEmpty())
                assertTrue(sent.isEmpty())

                if (!verified) setIndeterminateCredentials(context)
                dispatcher.release()
                withTimeout(5_000) { while (controller.state !is ConversationDictationState.Idle) yield() }
                assertEquals(if (verified) listOf(original) else emptyList<String>(), engine.words)
                assertEquals(if (verified) listOf("translated words") else emptyList<String>(), sent)
                assertEquals(if (verified) "" else original, fixture.drafts.getValue(key()).text)
            } finally {
                finishSetup.complete(Unit)
                dispatcher.release()
                ScriptedBiometricManagerShadow.overrideStatus = null
            }
        }

    private suspend fun startWithUnlockedApp(app: WhiteNoiseAppState) {
        ScriptedBiometricManagerShadow.overrideStatus = BiometricManager.BIOMETRIC_SUCCESS
        app.suppression = app.suppression.onForeground()
        app.appLock.onAppForegrounded()
        app.appLock.updateDelay(AppLockDelay.OneMinute)
        app.appLock.updateRequired(true)
        withTimeout(5_000) { while (!app.appLock.screenVisible) yield() }
        app.appLock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
    }

    private fun setIndeterminateCredentials(context: Context) {
        ScriptedBiometricManagerShadow.overrideStatus = BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        Shadow.extract<ShadowKeyguardManager>(keyguard).setIsDeviceSecure(false)
    }

    private class HeldProbeDispatcher : CoroutineDispatcher() {
        var hold = false
        private val waiting = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (hold) waiting.addLast(block) else block.run()
        }

        fun release() {
            hold = false
            while (waiting.isNotEmpty()) waiting.removeFirst().run()
        }
    }

    private class RecordingEngine : TranslationEngine {
        override val identity = TranslationEngineIdentity("test.translator", "test", 1L)
        override val trust = TranslationTrust.LOCAL
        val words = mutableListOf<String>()

        override suspend fun translate(
            text: String,
            source: String,
            target: String,
        ): String {
            words += text
            return "translated words"
        }
    }
}
