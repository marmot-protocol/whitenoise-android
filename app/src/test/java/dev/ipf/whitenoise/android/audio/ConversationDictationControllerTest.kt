package dev.ipf.whitenoise.android.audio

import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.ui.conversation.composer.dictationFailureAction
import dev.ipf.whitenoise.android.ui.conversation.composer.dictationFailureRecovery
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@Suppress("LargeClass") // Kept from ConversationDictationControllerTest: these cases share one controller harness.
class ConversationDictationControllerTest : ConversationDictationControllerHarness() {
    @Test
    fun firstUseDisclosureAndPermissionAreExplicitGates() {
        val acceptedProviders = mutableSetOf<DictationDisclosureIdentity>()
        var disclosureMarked = false
        val platform =
            FakePlatform(
                hasPermission = false,
                providerPackage = "org.thirdparty",
                providerSignerSha256 = "aa".repeat(32),
            )
        val controller =
            disclosureController(platform, accepted = acceptedProviders, onMarked = { disclosureMarked = true })

        controller.requestStart(ACCOUNT, GROUP, TextFieldValue("", TextRange.Zero))
        val disclosure = controller.state as ConversationDictationState.DisclosureRequired
        assertEquals(DictationDisclosureIdentity("org.thirdparty", "aa".repeat(32)), disclosure.disclosureIdentity)
        assertFalse(platform.session.started)

        controller.acceptDisclosure()
        assertTrue(disclosureMarked)
        assertTrue(DictationDisclosureIdentity("org.thirdparty", "aa".repeat(32)) in acceptedProviders)
        assertTrue(controller.state is ConversationDictationState.PermissionRequired)
        assertEquals(1L, controller.permissionRequestId)

        platform.hasPermission = true
        controller.onPermissionResult(true)
        assertTrue(controller.state is ConversationDictationState.Starting)
        assertTrue(platform.session.started)
    }

    @Test
    fun acceptedDisclosureCannotApproveAReplacementSession() {
        val platform = FakePlatform(providerPackage = "org.thirdparty", providerSignerSha256 = "aa".repeat(32))
        val accepted = mutableSetOf<DictationDisclosureIdentity>()
        val value = TextFieldValue("Keep")
        val controller = disclosureController(platform, value, accepted, writeError = "Consent must not write")
        controller.requestStart(ACCOUNT, GROUP, value)
        val old = controller.state as ConversationDictationState.DisclosureRequired
        controller.cancel()
        controller.requestStart(ACCOUNT, GROUP, value)
        val replacement = controller.state
        controller.acceptDisclosure(old)
        assertTrue(accepted.isEmpty())
        assertTrue(controller.state === replacement)
        assertFalse(platform.session.started)
    }

    @Test
    fun verifiedOfflineProviderNeedsNoDisclosureButAnUnverifiedOneDoes() {
        val platform =
            FakePlatform(
                providerPackage = OFFLINE_SPEECH_TO_TEXT_PACKAGE,
                providerSignerSha256 = OFFLINE_SPEECH_TO_TEXT_SIGNER,
                verifiedOffline = true,
            )
        val externalAccepted = mutableSetOf<DictationDisclosureIdentity>()
        val controller = disclosureController(platform, accepted = externalAccepted)

        controller.requestStart(ACCOUNT, GROUP, TextFieldValue())
        assertFalse(controller.state is ConversationDictationState.DisclosureRequired)

        controller.cancel()
        platform.verifiedOffline = false
        platform.providerSignerSha256 = "bb".repeat(32)
        controller.requestStart(ACCOUNT, GROUP, TextFieldValue())
        val pending = controller.state as ConversationDictationState.DisclosureRequired
        assertFalse(pending.usesOfflineSpeechToText)
        val unverified = DictationDisclosureIdentity(OFFLINE_SPEECH_TO_TEXT_PACKAGE, "bb".repeat(32))
        assertEquals(unverified, pending.disclosureIdentity)
        controller.acceptDisclosure()
        assertTrue(unverified in externalAccepted)
    }

    /** A missing runtime grant must reach Android before provider discovery can fail closed. */
    @Test
    fun runtimePermissionRequestPrecedesProviderDiscovery() {
        val platform = FakePlatform(hasPermission = false, configured = true, available = false)
        val f = fixture(platform = platform)
        f.start()

        assertTrue(f.controller.state is ConversationDictationState.PermissionRequired)
        assertEquals(1L, f.controller.permissionRequestId)
        assertEquals(0, platform.recognitionAvailabilityChecks)
        assertFalse(platform.session.started)
    }

    /** Native mode fails visibly without silently opening an external provider surface. */
    @Test
    fun unresolvedRecognitionServiceFailsWithoutLaunchingProviderActivity() {
        val platform = FakePlatform(hasPermission = false, configured = false, available = false)
        val f = fixture(platform = platform)
        f.start()

        f.assertFailed(reason = ConversationDictationFailure.ProviderUnavailable)
        assertEquals(0L, f.controller.providerActivityRequestId)
        assertEquals(0L, f.controller.permissionRequestId)
        assertFalse(platform.session.started)
    }

    /** Known privacy or app-op denial must win over an otherwise available Activity-only fallback. */
    @Test
    fun missingSelectedServiceDoesNotBypassKnownMicrophoneDenial() {
        listOf(
            ConversationDictationMicrophoneAccess.MicrophoneMuted to ConversationDictationFailure.MicrophoneMuted,
            ConversationDictationMicrophoneAccess.AppOpDenied to
                ConversationDictationFailure.PermissionPermanentlyDenied,
        ).forEach { (access, failure) ->
            val platform =
                FakePlatform(
                    hasPermission = true,
                    configured = false,
                    available = false,
                    microphoneAccessOverride = access,
                )
            val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
            f.start()

            assertBlockedStartState(f, failure)
            assertEquals("Keep", f.text)

            platform.grantMicrophone()
            f.controller.retry()
            assertBlockedStartState(f, ConversationDictationFailure.ProviderUnavailable)
        }
    }

    /** A missing service still fails deterministically when Android has no compatible provider Activity. */
    @Test
    fun missingServiceAndActivityFailsWithoutRuntimePermission() {
        val platform =
            FakePlatform(hasPermission = false, configured = false, available = false, activityAvailable = false)
        val f = fixture(platform = platform)
        f.start()

        f.assertFailed(reason = ConversationDictationFailure.ProviderUnavailable)
        assertEquals(0L, f.controller.permissionRequestId)
        assertEquals(0, platform.recognitionAvailabilityChecks)
        assertFalse(platform.session.started)
    }

    /** Permission launch ownership is one-shot and stale callbacks cannot revive a cancelled request. */
    @Test
    fun permissionLaunchIsClaimedOnceAndCancelledCallbacksAreIgnored() {
        val platform = FakePlatform(hasPermission = false)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()
        val requestId = f.controller.permissionRequestId

        assertTrue(f.controller.beginPermissionRequest(requestId))
        assertFalse(f.controller.beginPermissionRequest(requestId))
        f.controller.cancel()
        platform.hasPermission = true
        f.controller.onPermissionResult(true)

        assertTrue(f.isIdle)
        assertFalse(platform.session.started)
    }

    /** A settings-owned app-op denial fails closed instead of looping the runtime permission dialog. */
    @Test
    fun appOpDenialIsActionableWithoutRequestingRuntimePermission() {
        val platform = FakePlatform(microphoneAccessOverride = ConversationDictationMicrophoneAccess.AppOpDenied)
        val f = fixture(platform = platform)
        f.start()

        f.assertFailed(reason = ConversationDictationFailure.PermissionPermanentlyDenied)
        assertEquals(0L, f.controller.permissionRequestId)
        assertEquals(0, platform.recognitionAvailabilityChecks)
        assertFalse(platform.session.started)
    }

    @Test
    fun ignoredOrPolicyDeniedNativeAttemptStaysBlockedAndCancelRejectsLaterGrant() {
        val platform =
            FakePlatform(
                nativeUnblockSupported = true,
                microphoneAccessOverride = ConversationDictationMicrophoneAccess.AppOpDenied,
            )
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()
        assertEquals(1, platform.nativeRequests)
        f.assertFailed(reason = ConversationDictationFailure.PermissionPermanentlyDenied)
        platform.nativeChanged?.invoke()
        assertFalse(platform.session.started)
        assertEquals(0, platform.recognitionAvailabilityChecks)
        val stale = platform.nativeChanged
        f.controller.onMicrophoneHostPaused()
        f.controller.onMicrophoneHostResumed()
        assertEquals(1, platform.nativeCleanup)
        platform.grantMicrophone()
        stale?.invoke()
        f.controller.onMicrophoneHostResumed()
        assertFalse(platform.session.started)
        assertEquals(TextFieldValue("Keep"), f.drafts.getValue(key()))
    }

    @Test
    fun nativeMicrophonePromptStartsOnceAfterRealGrantAndResumePreservingEditedDraft() {
        val platform =
            FakePlatform(
                nativeUnblockSupported = true,
                microphoneAccessOverride = ConversationDictationMicrophoneAccess.AppOpDenied,
            )
        val f = fixture(draft = draftOf("Keep ", atEnd = true), platform = platform)
        f.start()
        assertEquals(1, platform.nativeRequests)
        assertFalse(platform.session.started)
        f.controller.onMicrophoneHostResumed()
        assertEquals(0, platform.nativeCleanup)
        f.controller.onMicrophoneHostPaused()
        val edited = TextFieldValue("New draft ", TextRange(4))
        f.edit(key(), edited)
        platform.grantMicrophone()
        platform.nativeChanged?.invoke()
        assertFalse(platform.session.started)
        f.controller.onMicrophoneHostResumed()
        assertTrue(platform.session.started)
        assertEquals(edited, f.drafts.getValue(key()))
        val session = f.controller.state.sessionId
        platform.nativeChanged?.invoke()
        f.controller.onMicrophoneHostResumed()
        assertEquals(session, f.controller.state.sessionId)
        assertEquals(1, platform.nativeCleanup)
        f.controller.cancel()
    }

    @Test
    fun nullNativeRegistrationAfterGrantStartsRequestedCaptureExactlyOnce() {
        val platform = mutedPlatform(nativeUnblockSupported = true)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        platform.onNativeRegistration = { platform.grantMicrophone() }

        f.start()
        assertTrue(platform.session.started)
        assertTrue(f.isStarting)
        assertNull(f.controller.microphoneSettingsRecovery)
        assertNull(platform.nativeChanged)
        f.controller.onMicrophoneHostResumed()
        f.controller.onAppForegrounded()
        assertEquals(1, platform.sessions.size)
        assertEquals(2, platform.captureSessionsStarted)
        assertEquals(1, platform.session.startCalls)
        assertEquals(TextFieldValue("Keep"), f.drafts.getValue(key()))
        f.controller.cancel()
    }

    @Test
    fun nullNativeRegistrationWithoutGrantDiscardsRecovery() {
        val platform = mutedPlatform(nativeUnblockSupported = true)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        platform.onNativeRegistration = {}

        f.start()
        f.assertFailed(reason = ConversationDictationFailure.MicrophoneMuted)
        assertNull(f.controller.microphoneSettingsRecovery)
        platform.grantMicrophone()
        f.controller.onAppForegrounded()
        assertFalse(platform.session.started)
        assertEquals(1, platform.captureSessionsStarted)
        assertTrue(platform.sessions.isEmpty())
    }

    @Test
    fun nullNativeRegistrationGrantWaitsForUnlockAndRespectsCancellationOrOriginChange() {
        for (endRecovery in listOf("unlock", "cancel", "origin")) {
            var locked = false
            val platform = mutedPlatform(nativeUnblockSupported = true)
            val f = fixture(draft = TextFieldValue("Keep"), platform = platform, appLocked = { locked })
            platform.onNativeRegistration = {
                platform.grantMicrophone()
                locked = true
            }
            f.start()

            assertFalse(platform.session.started)
            assertNotNull(f.controller.microphoneSettingsRecovery)
            when (endRecovery) {
                "cancel" -> f.controller.cancel()
                "origin" -> f.controller.onMicrophoneOriginChanged("another-account", GROUP)
            }
            locked = false
            f.foregroundAndResume()
            val unlocked = endRecovery == "unlock"
            assertEquals(unlocked, platform.session.started)
            assertEquals(if (unlocked) 2 else 1, platform.captureSessionsStarted)
            assertEquals(if (unlocked) 1 else 0, platform.sessions.size)
            assertEquals(if (unlocked) 1 else 0, platform.sessions.sumOf { it.startCalls })
            assertNull(f.controller.microphoneSettingsRecovery)
            f.controller.cancel()
        }
    }

    @Test
    fun runtimePermissionGrantDispatchesNativeUnblockWithoutStartingCapture() {
        val platform = FakePlatform(nativeUnblockSupported = true, hasPermission = false)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()
        assertTrue(f.controller.beginPermissionRequest(f.controller.permissionRequestId))
        platform.hasPermission = true
        platform.microphoneAccessOverride = ConversationDictationMicrophoneAccess.MicrophoneMuted
        f.controller.onPermissionResult(true)
        assertEquals(1, platform.nativeRequests)
        f.assertFailed(reason = ConversationDictationFailure.MicrophoneMuted)
        assertFalse(platform.session.started)
        f.controller.cancel()
        assertEquals(1, platform.nativeCleanup)
    }

    @Test
    fun nativeDispatchWaitsForResumedHostAfterRuntimePermission() {
        val platform = FakePlatform(nativeUnblockSupported = true, hasPermission = false)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()
        f.controller.microphoneHostReady = { false }
        platform.hasPermission = true
        platform.microphoneAccessOverride = ConversationDictationMicrophoneAccess.MicrophoneMuted
        f.controller.onPermissionResult(true)
        assertEquals(0, platform.nativeRequests)
        assertFalse(platform.session.started)
        f.controller.microphoneHostReady = { true }
        f.controller.onMicrophoneHostResumed()
        f.controller.onMicrophoneHostResumed()
        assertEquals(1, platform.nativeRequests)
        f.controller.cancel()
    }

    @Test
    fun nativeGrantCannotCaptureWhenProfileObscuresOriginOrAfterDeadline() {
        val platform = mutedPlatform(nativeUnblockSupported = true)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()
        f.controller.microphoneHostReady = { false }
        platform.grantMicrophone()
        val stale = platform.nativeChanged
        stale?.invoke()
        assertFalse(platform.session.started)
        f.scheduler.advanceBy(30_000L)
        assertEquals(1, platform.nativeCleanup)
        f.controller.microphoneHostReady = { true }
        stale?.invoke()
        f.controller.onMicrophoneHostResumed()
        f.controller.onAppForegrounded()
        assertFalse(platform.session.started)
    }

    @Test
    fun nativeCancelWhileLockedConsumesRecoveryBeforeUnrelatedUnmute() {
        var locked = false
        val platform = mutedPlatform(nativeUnblockSupported = true)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform, appLocked = { locked })
        f.start()
        f.controller.onMicrophoneHostPaused()
        locked = true
        f.controller.onMicrophoneHostResumed()
        assertEquals(1, platform.nativeCleanup)
        platform.grantMicrophone()
        locked = false
        platform.nativeChanged?.invoke()
        f.controller.onAppForegrounded()
        assertFalse(platform.session.started)
    }

    @Test
    fun nativeGrantWaitsForUnlockAndCancelledRequestCannotCapture() {
        var locked = false
        val platform = mutedPlatform(nativeUnblockSupported = true)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform, appLocked = { locked })
        f.start()
        val stale = platform.nativeChanged
        f.controller.onMicrophoneHostPaused()
        platform.grantMicrophone()
        locked = true
        f.controller.onMicrophoneHostResumed()
        assertFalse(platform.session.started)
        f.controller.cancel()
        locked = false
        stale?.invoke()
        f.controller.onAppForegrounded()
        assertFalse(platform.session.started)
        assertEquals(1, platform.nativeCleanup)
    }

    @Test
    fun nativeReminderCleansUpOnBackgroundAndReplacementRejectsOldCallback() {
        val platform = mutedPlatform(nativeUnblockSupported = true)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()
        val stale = platform.nativeChanged
        f.controller.onAppBackgrounded()
        assertEquals(1, platform.nativeCleanup)
        f.start()
        assertEquals(2, platform.nativeRequests)
        platform.grantMicrophone()
        stale?.invoke()
        assertFalse(platform.session.started)
        f.controller.cancel()
        assertEquals(2, platform.nativeCleanup)
    }

    @Test
    fun directReplacementReleasesNativeReminderBeforeStartingNewCapture() {
        val platform = mutedPlatform(nativeUnblockSupported = true)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()
        val stale = platform.nativeChanged
        platform.grantMicrophone()
        assertTrue(f.start())
        assertEquals(1, platform.nativeCleanup)
        assertTrue(platform.session.started)
        val replacement = f.controller.state.sessionId
        stale?.invoke()
        f.controller.onMicrophoneHostResumed()
        assertEquals(replacement, f.controller.state.sessionId)
        f.controller.cancel()
    }

    @Test
    fun nativeReminderCannotOutliveOriginSwitchOrTimeout() {
        listOf(
            ConversationDictationMicrophoneAccess.MicrophoneMuted,
            ConversationDictationMicrophoneAccess.AppOpDenied,
        ).forEach { access ->
            for (originChanged in listOf(true, false)) {
                val platform = FakePlatform(nativeUnblockSupported = true, microphoneAccessOverride = access)
                val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
                f.start()
                if (originChanged) {
                    f.controller.onMicrophoneOriginChanged("another-account", GROUP)
                } else {
                    f.scheduler.advanceBy(30_000L)
                }
                assertEquals(1, platform.nativeCleanup)
                platform.grantMicrophone()
                platform.nativeChanged?.invoke()
                f.controller.onMicrophoneHostResumed()
                assertFalse(platform.session.started)
            }
        }
    }

    @Test
    fun staleSettingsActionCannotLaunchOrArmAReplacementFailure() {
        for (replaceDuringLaunch in listOf(false, true)) {
            val platform = FakePlatform(microphoneAccessOverride = ConversationDictationMicrophoneAccess.AppOpDenied)
            val f = fixture(draft = TextFieldValue("Keep "), platform = platform)
            f.start()
            val displayed = f.failed

            fun replaceFailure() {
                f.controller.dismissFailure()
                f.start()
            }
            var launches = 0
            val context =
                settingsLaunchContext {
                    launches += 1
                    if (replaceDuringLaunch) replaceFailure()
                }
            val action =
                dictationFailureAction(displayed, f.controller, dictationFailureRecovery(displayed.reason), context)
            if (!replaceDuringLaunch) replaceFailure()
            action()
            assertEquals(if (replaceDuringLaunch) 1 else 0, launches)
            val replacement = f.controller.state
            assertTrue(replacement !== displayed)
            f.controller.onAppBackgrounded()
            platform.grantMicrophone()
            f.controller.onAppForegrounded()
            assertTrue(f.controller.state === replacement)
            assertFalse(platform.session.started)
            assertEquals("Keep ", f.text)
        }
    }

    @Test
    fun currentSettingsActionArmsRecoveryOnlyAfterSuccessfulLaunch() {
        for (launchSucceeds in listOf(false, true)) {
            val platform = FakePlatform(microphoneAccessOverride = ConversationDictationMicrophoneAccess.AppOpDenied)
            val f = fixture(draft = TextFieldValue("Keep "), platform = platform)
            f.start()
            val displayed = f.failed
            var launches = 0
            val context =
                settingsLaunchContext {
                    launches += 1
                    if (!launchSucceeds) error("Settings unavailable")
                }
            dictationFailureAction(displayed, f.controller, dictationFailureRecovery(displayed.reason), context)()
            assertEquals(1, launches)
            f.controller.onAppBackgrounded()
            platform.grantMicrophone()
            f.controller.onAppForegrounded()
            assertEquals(launchSucceeds, platform.session.started)
            if (!launchSucceeds) assertTrue(f.controller.state === displayed)
            f.controller.cancel()
        }
    }

    @Test
    fun settingsReturnWaitsForResumedVisibleHostBeforeStartingOnce() {
        val f = startSettingsRecovery()
        f.controller.onMicrophoneHostPaused()
        f.controller.microphoneHostReady = { false }
        f.platform.grantMicrophone()
        f.controller.onAppForegrounded()
        assertFalse(f.platform.session.started)
        f.controller.microphoneHostReady = { true }
        f.controller.onMicrophoneHostResumed()
        assertTrue(f.platform.session.started)
        val started = f.controller.state.sessionId
        f.controller.onMicrophoneHostResumed()
        assertEquals(started, f.controller.state.sessionId)
        f.controller.cancel()
    }

    @Test
    fun settingsGrantedProfileReturnCannotCaptureAfterDismissHomeAndResume() {
        val f = startSettingsRecovery(pauseAndBackground = true)
        f.platform.grantMicrophone()
        f.controller.microphoneOriginValid = { false }
        f.controller.microphoneHostReady = { false }
        f.foregroundAndResume()
        assertFalse(f.platform.session.started)
        assertNull(f.controller.microphoneSettingsRecovery)
        f.controller.microphoneOriginValid = { true }
        f.controller.microphoneHostReady = { true }
        f.controller.onMicrophoneHostPaused()
        f.controller.onAppBackgrounded()
        f.scheduler.advanceBy(1_000L)
        f.foregroundAndResume()
        assertFalse(f.platform.session.started)
    }

    @Test
    fun settingsGrantedLockedReturnCannotSurviveAnotherHomeExcursion() {
        var locked = false
        val f = startSettingsRecovery(pauseAndBackground = true, appLocked = { locked })
        f.platform.grantMicrophone()
        locked = true
        f.foregroundAndResume()
        assertFalse(f.platform.session.started)
        assertNotNull(f.controller.microphoneSettingsRecovery)
        f.controller.onMicrophoneHostPaused()
        f.controller.onAppBackgrounded()
        locked = false
        f.foregroundAndResume()
        assertFalse(f.platform.session.started)
        assertNull(f.controller.microphoneSettingsRecovery)
    }

    @Test
    fun inboundRouteRevokesRecoveryBeforeComposeChangesOriginalConversation() {
        val f = startSettingsRecovery()
        f.controller.onMicrophoneHostPaused()
        f.platform.grantMicrophone()
        f.controller.onAppForegrounded()
        f.controller.clearMicrophoneRecovery()
        f.controller.onMicrophoneHostResumed()
        assertFalse(f.platform.session.started)
        assertNull(f.controller.microphoneSettingsRecovery)
    }

    @Test
    fun settingsRecoveryCannotOutliveNotificationOriginSwitchOrTimeout() {
        for (originChanged in listOf(true, false)) {
            val f = startSettingsRecovery()
            f.controller.onMicrophoneHostPaused()
            f.controller.microphoneHostReady = { false }
            f.platform.grantMicrophone()
            f.controller.onAppForegrounded()
            assertFalse(f.platform.session.started)
            if (originChanged) {
                f.controller.onMicrophoneOriginChanged(ACCOUNT, "notification-chat")
            } else {
                f.scheduler.advanceBy(30_000L)
            }
            f.controller.microphoneHostReady = { true }
            f.controller.onMicrophoneHostResumed()
            f.controller.onAppForegrounded()
            assertFalse(f.platform.session.started)
            assertEquals(TextFieldValue("Keep"), f.drafts.getValue(key()))
        }
    }

    /** Elapsed authorization expires even while the Handler timeout cannot run during device sleep. */
    @Test
    fun settingsRecoveryChecksElapsedExpiryBeforeCaptureAndAfterUnlock() {
        for (lockedReturn in listOf(false, true)) {
            for (elapsed in listOf(29_999L, 30_000L, 30_001L)) {
                var locked = false
                val draft = TextFieldValue("Keep", TextRange(2))
                val f = startSettingsRecovery(draft = draft, pauseAndBackground = true, appLocked = { locked })
                f.platform.grantMicrophone()
                if (lockedReturn) {
                    locked = true
                    f.foregroundAndResume()
                    assertFalse(f.platform.session.started)
                    assertNotNull(f.controller.microphoneSettingsRecovery)
                }
                f.scheduler.sleepWithoutDispatch(elapsed)
                locked = false
                f.foregroundAndResume()
                assertEquals(elapsed < 30_000L, f.platform.session.started)
                assertNull(f.controller.microphoneSettingsRecovery)
                assertEquals(draft, f.drafts.getValue(key()))
            }
        }
    }

    @Test
    fun returningFromMicrophoneSettingsStartsOnceOnlyAfterAccessIsRestored() {
        val f = startSettingsRecovery(draft = draftOf("Keep ", atEnd = true))
        f.controller.onAppBackgrounded()
        assertFalse(f.platform.session.started)
        val currentDraft = draftOf("Keep updated ", atEnd = true)
        f.edit(key(), currentDraft)
        f.platform.grantMicrophone()
        f.controller.onAppForegrounded()
        assertTrue(f.platform.session.started)
        assertEquals(currentDraft, f.drafts.getValue(key()))
        val startedSession = f.controller.state.sessionId
        f.controller.onAppForegrounded()
        assertEquals(startedSession, f.controller.state.sessionId)
        f.controller.stop()
        f.onResult("recovered words")
        assertEquals("Keep updated recovered words", f.text)
        assertEquals(TextRange("Keep updated recovered words".length), f.drafts.getValue(key()).selection)
        assertEquals(1, f.writes)
    }

    @Test
    fun returningWithMicrophoneStillBlockedNeverStartsAndConsumesRecovery() {
        val f = startSettingsRecovery(draft = TextFieldValue("Keep "))
        f.controller.onAppBackgrounded()
        f.controller.onAppForegrounded()
        assertFalse(f.platform.session.started)
        assertTrue(f.isFailed)
        f.platform.grantMicrophone()
        f.controller.onAppForegrounded()
        assertFalse(f.platform.session.started)
        assertEquals("Keep ", f.text)
    }

    @Test
    fun microphoneSettingsRecoveryWaitsForAppUnlockBeforeCapture() {
        var locked = false
        val f = startSettingsRecovery(draft = TextFieldValue(""), appLocked = { locked })
        f.controller.onAppBackgrounded()
        locked = true
        f.platform.grantMicrophone()
        f.controller.onAppForegrounded()
        assertFalse(f.platform.session.started)
        locked = false
        f.controller.onAppForegrounded()
        assertTrue(f.platform.session.started)
        f.controller.cancel()
    }

    @Test
    fun dismissingMicrophoneRecoveryPreventsAutomaticCaptureOnReturn() {
        val f = startSettingsRecovery(draft = TextFieldValue("Keep "))
        f.controller.dismissFailure()
        f.platform.grantMicrophone()
        f.controller.onAppForegrounded()
        assertFalse(f.platform.session.started)
        assertTrue(f.isIdle)
    }

    @Test
    fun restoringPermanentPermissionResumesTheRequestedDictation() {
        val platform = FakePlatform(microphoneAccessOverride = ConversationDictationMicrophoneAccess.AppOpDenied)
        val f = fixture(platform = platform)
        f.start()
        f.controller.resumeAfterMicrophoneSettings()
        f.controller.onAppBackgrounded()
        platform.grantMicrophone()
        f.controller.onAppForegrounded()
        assertTrue(platform.session.started)
        f.controller.cancel()
    }

    @Test
    fun mutedMicrophoneExplainsSystemPrivacyWithoutStartingSilentCapture() {
        val f = fixture(draft = draftOf("Keep ", atEnd = true), platform = mutedPlatform())
        f.start()

        assertBlockedStartState(f, ConversationDictationFailure.MicrophoneMuted)
        assertEquals("Keep ", f.text)
        f.platform.grantMicrophone()
        f.controller.retry()
        assertTrue(f.platform.session.started)
        f.controller.stop()
        f.onResult("recovered words")
        assertEquals("Keep recovered words", f.text)
        assertEquals(1, f.writes)
    }

    @Test
    fun providerActivityPathUsesProviderUiWithoutAppPermissionOrMicrophoneLease() {
        var microphoneAcquireCalls = 0
        val platform = FakePlatform(hasPermission = false)
        val f =
            fixture(
                draft = draftOf("Hello ", atEnd = true),
                platform = platform,
                tryAcquireMicrophone = {
                    microphoneAcquireCalls += 1
                    true
                },
            )
        assertTrue(f.startProviderActivity(launch = false))
        assertTrue(f.controller.state is ConversationDictationState.ProviderActivityRequired)
        assertEquals(1L, f.controller.providerActivityRequestId)
        assertEquals(0, microphoneAcquireCalls)
        assertFalse(f.controller.ownsMicrophone)
        assertFalse(platform.session.started)

        assertTrue(f.controller.beginProviderActivityLaunch(1L))
        f.controller.onProviderActivityResult("provider words")
        f.assertIdle("Hello provider words", expectedWrites = 1)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerActivityValidationFailureRetainsCompletedResult() =
        runTest {
            val f =
                fixture(
                    draft = draftOf("Keep", atEnd = true),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.DefinitelyRemoved },
                    targetValidationScope = this,
                )
            f.startProviderActivity()
            f.controller.onProviderActivityResult("recover me")
            advanceUntilIdle()

            assertEquals(0, f.writes)
            f.assertFailed(retained = "recover me", expectedText = "Keep")
        }

    private fun FakePlatform.grantMicrophone() {
        microphoneAccessOverride = ConversationDictationMicrophoneAccess.Granted
    }

    private fun Fixture.foregroundAndResume() {
        controller.onAppForegrounded()
        controller.onMicrophoneHostResumed()
    }

    private fun startSettingsRecovery(
        draft: TextFieldValue = TextFieldValue("Keep"),
        pauseAndBackground: Boolean = false,
        appLocked: () -> Boolean = { false },
    ): Fixture =
        fixture(draft = draft, platform = mutedPlatform(), appLocked = appLocked).apply {
            start()
            controller.resumeAfterMicrophoneSettings()
            if (pauseAndBackground) {
                controller.onMicrophoneHostPaused()
                controller.onAppBackgrounded()
            }
        }

    private fun settingsLaunchContext(onStartActivity: () -> Unit): ContextWrapper =
        object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun startActivity(intent: Intent) = onStartActivity()
        }
}
