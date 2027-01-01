package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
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

/** A queued or in-flight dictation keeps the selected provider and installation from the original Send. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
internal class DictationProviderMembershipWaitTest : ComposerExpansionDestructiveLifecycleFixture() {
    /** A provider switch during membership validation stops the queued Send and preserves the original words. */
    @Test
    fun changingProviderDuringMembershipValidationKeepsDetachedDictationLocal() =
        runTest {
            val app = fixture(attachConversationController = false).appState
            val context = ApplicationProvider.getApplicationContext<Context>()
            val preferences = TranslationPreferences(context)
            preferences.acceptProviderNotice()
            preferences.selectProvider(TranslationProvider.OFFLINE_TRANSLATOR)
            val choice = captureComposerChoice(context, preferences)
            assertEquals(TranslationProvider.OFFLINE_TRANSLATOR, choice.provider?.selection?.provider)
            val originalTarget =
                ConversationDictationTarget(
                    accountRef = ACCOUNT_REF,
                    groupIdHex = GROUP_ID,
                    capturedDraft = TextFieldValue(""),
                    capturedDraftRevision = 0L,
                    mode = ConversationDictationMode.InApp,
                )
            val membership = CompletableDeferred<ConversationDictationTargetValidation>()
            val enteredMembership = CompletableDeferred<Unit>()
            val translated = mutableListOf<String>()
            val sent = mutableListOf<String>()
            val controller =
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
                    sendTranscriptIfOriginUnchanged = { request ->
                        request.beginDispatch().also { if (it) sent += request.payload }
                    },
                )
            assertTrue(
                controller.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""), outgoingTranslation = choice),
            )
            controller.controller.send()
            controller.platform.listener.onResult("original words")
            runCurrent()
            assertTrue(enteredMembership.isCompleted)
            assertNotNull(app.dictation.detachedDictationTranslation(originalTarget, choice)?.currentEpoch())
            preferences.selectProvider(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR)
            membership.complete(ConversationDictationTargetValidation.Available)
            advanceUntilIdle()

            assertTrue("The replacement provider must receive no text", translated.isEmpty())
            assertTrue(sent.isEmpty())
            assertEquals("original words", controller.drafts.getValue(key()).text)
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
