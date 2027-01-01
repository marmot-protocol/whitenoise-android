package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.hardware.biometrics.BiometricManager
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.ACCOUNT
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.GROUP
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness.Companion.key
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.audio.ConversationDictationTargetValidation
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslation
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslationChoice
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslationProvider
import dev.ipf.whitenoise.android.translation.ComposerTranslationState
import dev.ipf.whitenoise.android.translation.TranslationPreferences
import dev.ipf.whitenoise.android.translation.TranslationProvider
import dev.ipf.whitenoise.android.translation.translationProviderInstallation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager

/** A queued or in-flight dictation keeps the selected provider and installation from the original Send. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
internal class DictationProviderMembershipWaitTest : ComposerExpansionDestructiveLifecycleFixture() {
    /** A provider switch during membership validation stops the queued Send and preserves the original words. */
    @Test
    fun changingProviderDuringMembershipValidationKeepsDetachedDictationLocal() =
        runTest {
            checkMembershipWait { _, context ->
                TranslationPreferences(context).selectProvider(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR)
            }
        }

    /** Unlocking before membership returns cannot authorize a translated Send chosen before App Lock. */
    @Test
    fun lockingAndUnlockingDuringMembershipValidationKeepsDetachedDictationLocal() =
        runTest {
            checkMembershipWait(checkFreshSend = true) { app, context ->
                Shadow
                    .extract<ShadowBiometricManager>(context.getSystemService(BiometricManager::class.java))
                    .setCanAuthenticate(true)
                app.suppression = app.suppression.onForeground()
                app.appLock.onAppForegrounded()
                app.appLock.updateRequired(true)
                assertTrue(app.appLock.screenVisible)
                app.appLock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
                assertNotNull(app.dictation.unlockedDictationTranslationGeneration())
            }
        }

    private suspend fun TestScope.checkMembershipWait(
        checkFreshSend: Boolean = false,
        whileWaiting: (WhiteNoiseAppState, Context) -> Unit,
    ) {
        val app = fixture(attachConversationController = false).appState
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = TranslationPreferences(context)
        preferences.acceptProviderNotice()
        preferences.selectProvider(TranslationProvider.OFFLINE_TRANSLATOR)
        val choice = captureComposerChoice(context, preferences)
        val membership = CompletableDeferred<ConversationDictationTargetValidation>()
        val enteredMembership = CompletableDeferred<Unit>()
        val translated = mutableListOf<String>()
        val sent = mutableListOf<String>()

        fun newController() =
            ConversationDictationControllerHarness().fixture(
                draft = TextFieldValue(""),
                targetValidator = { _, _ ->
                    enteredMembership.complete(Unit)
                    membership.await()
                },
                targetValidationScope = this,
                detachedTranslation = { target, selected ->
                    app.dictation
                        .detachedDictationTranslation(
                            target.copy(accountRef = ACCOUNT_REF, groupIdHex = GROUP_ID),
                            selected,
                        )?.let { authority ->
                            ConversationDictationTranslation(authority.choice, authority.currentEpoch) { text ->
                                translated += text
                                "translated"
                            }
                        }
                },
                translationLockGeneration = app.dictation::unlockedDictationTranslationGeneration,
                sendTranscriptIfOriginUnchanged = { request ->
                    request.beginDispatch().also { if (it) sent += request.payload }
                },
            )

        val queued = newController()
        assertTrue(queued.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""), outgoingTranslation = choice))
        queued.controller.send()
        queued.platform.listener.onResult("original words")
        runCurrent()
        assertTrue(enteredMembership.isCompleted)
        val recordingBeforeUnlock = if (checkFreshSend) newController() else null
        recordingBeforeUnlock?.let {
            assertTrue(it.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""), outgoingTranslation = choice))
        }
        whileWaiting(app, context)
        membership.complete(ConversationDictationTargetValidation.Available)
        advanceUntilIdle()

        assertTrue("The translator must receive no text from the invalidated Send", translated.isEmpty())
        assertTrue(sent.isEmpty())
        assertEquals("original words", queued.drafts.getValue(key()).text)

        if (recordingBeforeUnlock != null) {
            recordingBeforeUnlock.controller.send()
            recordingBeforeUnlock.platform.listener.onResult("new words")
            advanceUntilIdle()
            assertEquals(listOf("new words"), translated)
            assertEquals(listOf("translated"), sent)
        }
    }

    /** Switching away and back still retires a detached request started before the first switch. */
    @Test
    fun switchingProvidersAndBackInvalidatesDetachedDictation() {
        val appState = fixture(attachConversationController = false).appState
        val target =
            ConversationDictationTarget(
                accountRef = ACCOUNT_REF,
                groupIdHex = GROUP_ID,
                capturedDraft = TextFieldValue(""),
                capturedDraftRevision = 0L,
                mode = ConversationDictationMode.InApp,
            )
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = TranslationPreferences(context)
        preferences.acceptProviderNotice()
        preferences.selectProvider(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR)
        val choice = context.capturedDictationTranslationChoice()
        val original = checkNotNull(appState.dictation.detachedDictationTranslation(target, choice))
        assertTrue(original.currentEpoch() != null)
        preferences.selectProvider(TranslationProvider.OFFLINE_TRANSLATOR)
        assertNull(original.currentEpoch())
        preferences.selectProvider(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR)
        assertNull(original.currentEpoch())
        assertNull(appState.dictation.detachedDictationTranslation(target, choice)?.currentEpoch())
        val newChoice = context.capturedDictationTranslationChoice()
        assertTrue(appState.dictation.detachedDictationTranslation(target, newChoice)?.currentEpoch() != null)
    }

    /** Reinstalling the same version changes the installation captured at dictation start. */
    @Test
    fun replacingTheProviderInvalidatesDetachedDictationEvenAtTheSameVersion() {
        val appState = fixture(attachConversationController = false).appState
        val context = ApplicationProvider.getApplicationContext<Context>()
        val provider = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
        val preferences = TranslationPreferences(context)
        preferences.acceptProviderNotice()
        preferences.selectProvider(provider)
        val target =
            ConversationDictationTarget(
                accountRef = ACCOUNT_REF,
                groupIdHex = GROUP_ID,
                capturedDraft = TextFieldValue(""),
                capturedDraftRevision = 0L,
                mode = ConversationDictationMode.InApp,
            )
        val info =
            PackageInfo().apply {
                packageName = provider.packageName
                setLongVersionCode(23L)
                firstInstallTime = 100L
                lastUpdateTime = 100L
                applicationInfo = ApplicationInfo().apply { packageName = provider.packageName }
            }
        val packages = shadowOf(context.packageManager)
        packages.installPackage(info)
        val choice = context.capturedDictationTranslationChoice()
        val original = checkNotNull(appState.dictation.detachedDictationTranslation(target, choice))
        assertTrue(original.currentEpoch() != null)
        info.lastUpdateTime = 200L
        packages.installPackage(info)
        assertNull(original.currentEpoch())
        assertNull(appState.dictation.detachedDictationTranslation(target, choice)?.currentEpoch())
        val newChoice = context.capturedDictationTranslationChoice()
        assertTrue(appState.dictation.detachedDictationTranslation(target, newChoice)?.currentEpoch() != null)
    }

    private fun CoroutineScope.captureComposerChoice(
        context: Context,
        preferences: TranslationPreferences,
    ): ConversationDictationTranslationChoice {
        val composer =
            ComposerTranslationState(
                scope = this,
                engine = { error("The detached composer must not translate") },
                ownerCurrent = { true },
                initialTarget = "de",
                providerInstallation = context::translationProviderInstallation,
                providerSelection = preferences::providerSelection,
            )
        composer.toggle()
        return checkNotNull(composer.dictationTranslation { true }).choice
    }
}

/** Captures the provider ID, selection revision and installed build for a test dictation. */
internal fun Context.capturedDictationTranslationChoice(): ConversationDictationTranslationChoice {
    val selection = TranslationPreferences(this).providerSelection()
    val provider =
        ConversationDictationTranslationProvider(selection, translationProviderInstallation(selection.provider))
    return ConversationDictationTranslationChoice("de", provider = provider)
}
