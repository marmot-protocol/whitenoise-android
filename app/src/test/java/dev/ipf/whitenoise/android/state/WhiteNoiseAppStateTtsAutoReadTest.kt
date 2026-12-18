package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import java.util.Locale
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WhiteNoiseAppStateTtsAutoReadTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val appPreferences =
        context.getSharedPreferences("WhiteNoiseAppStateTtsAutoReadTest", Context.MODE_PRIVATE)
    private val accountRef = "account-a"
    private val groupA = "group-a"
    private val groupB = "group-b"

    @Before
    fun clearPreferences() {
        context
            .getSharedPreferences(TtsAutoReadPreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        appPreferences.edit().clear().commit()
    }

    /** A chat follows the device default until it has its own choice, and again once that choice is cleared. */
    @Test
    fun isConversationAutoReadUsesResolvedPreferenceState() {
        val appState = testAppState()
        appState.saveTtsAutoReadDeviceDefault(true)
        assertTrue(appState.isConversationAutoRead(groupA))
        appState.saveTtsAutoReadInChat(groupA, false)
        assertFalse(appState.isConversationAutoRead(groupA))
        appState.saveTtsAutoReadInChat(groupA, null)
        assertTrue(appState.isConversationAutoRead(groupA))
    }

    /** Turning a chat Off stops only the auto-read session that chat owns. */
    @Test
    fun disablingOwnedAutoReadSessionStopsOnlyThatSession() {
        val appState = testAppState()
        val engine = FakeSessionEngine()
        appState.ttsController.attachEngine(engine)
        appState.saveTtsAutoReadInChat(groupA, true)
        assertTrue(
            appState.speakAloudAutoRead(groupA, listOf(TtsSpeakableEntry("s", "Sender", "Hello from A.")), Locale.US),
        )
        assertTrue(appState.ownsTtsAutoReadSession(groupA))
        appState.saveTtsAutoReadInChat(groupB, false)
        assertTrue(appState.ownsTtsAutoReadSession(groupA))
        assertTrue(appState.ttsController.state.value is TtsState.Speaking)
        appState.saveTtsAutoReadInChat(groupA, false)
        assertFalse(appState.ownsTtsAutoReadSession(groupA))
        assertTrue(appState.ttsController.state.value is TtsState.Idle)
    }

    @Test
    fun speakAloudAutoReadStartsAtRequestedSentenceAndKeepsSessionOwnership() {
        val appState = testAppState()
        val engine = FakeSessionEngine()
        appState.ttsController.attachEngine(engine)
        assertTrue(
            appState.speakAloudAutoRead(
                groupIdHex = groupA,
                entries = listOf(TtsSpeakableEntry("s", "Sender", "First. Second. Third.")),
                locale = Locale.US,
                startSentenceIndex = 1,
            ),
        )
        assertEquals(listOf("Sender: Second.", "Third."), engine.spoken.map { it.text })
        assertTrue(appState.ownsTtsAutoReadSession(groupA))
    }

    /** Turning a chat Off leaves speech the person started by hand playing. */
    @Test
    fun disablingAutoReadDoesNotStopManualSpeech() {
        val appState = testAppState()
        val engine = FakeSessionEngine()
        appState.ttsController.attachEngine(engine)
        assertTrue(appState.speakAloud(listOf(TtsSpeakableEntry("s", "Sender", "Manual playback.")), Locale.US))
        assertFalse(appState.ownsTtsAutoReadSession(groupA))
        appState.saveTtsAutoReadInChat(groupA, false)
        assertTrue(appState.ttsController.state.value is TtsState.Speaking)
    }

    @Test
    fun taskRemovalStopsManualSpeech() {
        val appState = testAppState()
        appState.ttsController.attachEngine(FakeSessionEngine())
        assertTrue(appState.speakAloud(listOf(TtsSpeakableEntry("s", "Sender", "Private playback.")), Locale.US))
        appState.onTaskRemoved()
        assertTrue(appState.ttsController.state.value is TtsState.Idle)
    }

    @Test
    fun immediateAppLockBoundaryStopsBackgroundSpeech() {
        enableDeviceCredential()
        val appState = testAppState()
        appState.appLock.updateRequired(true)
        completeCurrentAppUnlock(appState)
        appState.ttsController.attachEngine(FakeSessionEngine())
        assertTrue(appState.speakAloud(listOf(TtsSpeakableEntry("s", "Sender", "Private playback.")), Locale.US))
        appState.setAppInForeground(false)
        assertTrue(appState.ttsController.state.value is TtsState.Idle)
    }

    @Test
    fun delayedAppLockBoundaryStopsSpeechOnlyWhenTheDelayExpires() {
        enableDeviceCredential()
        val appState = testAppState()
        appState.appLock.updateDelay(AppLockDelay.OneMinute)
        appState.appLock.updateRequired(true)
        completeCurrentAppUnlock(appState)
        appState.ttsController.attachEngine(FakeSessionEngine())
        assertTrue(appState.speakAloud(listOf(TtsSpeakableEntry("s", "Sender", "Private playback.")), Locale.US))
        appState.setAppInForeground(false)
        shadowOf(Looper.getMainLooper()).idleFor(59, TimeUnit.SECONDS)
        assertTrue(appState.ttsController.state.value is TtsState.Speaking)
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        assertTrue(appState.ttsController.state.value is TtsState.Idle)
    }

    @Test
    fun showingTheAppLockStopsActiveSpeech() {
        enableDeviceCredential()
        val appState = testAppState()
        appState.appLock.updateRequired(true)
        completeCurrentAppUnlock(appState)
        appState.ttsController.attachEngine(FakeSessionEngine())
        assertTrue(appState.speakAloud(listOf(TtsSpeakableEntry("s", "Sender", "Private playback.")), Locale.US))
        appState.appLock.requestUnlock()
        assertTrue(appState.appLock.screenVisible)
        assertTrue(appState.ttsController.state.value is TtsState.Idle)
    }

    @Test
    fun duplicateForegroundEvaluationKeepsTheCurrentUnlockSession() {
        enableDeviceCredential()
        val appState = testAppState()
        appState.appLock.updateRequired(true)
        val sessionId = requireNotNull(appState.appLock.sessions.activeSessionId)
        appState.setAppInForeground(false)
        appState.setAppInForeground(true)
        appState.appLock.maybeShowForForeground()
        assertEquals(sessionId, appState.appLock.sessions.activeSessionId)
        assertEquals(sessionId, appState.appLock.promptRequestId)
        assertTrue(appState.appLock.screenVisible)
    }

    @Test
    fun staleAndDuplicateTerminalCallbacksCannotUnlockANewerSession() {
        enableDeviceCredential()
        val appState = testAppState()
        appState.appLock.updateRequired(true)
        val firstSessionId = requireNotNull(appState.appLock.sessions.activeSessionId)
        assertTrue(appState.appLock.sessions.attachHost(firstSessionId, hostId = 10, replaceExistingHost = false))
        assertTrue(appState.terminateAppUnlock(firstSessionId, hostId = 10))
        appState.appLock.requestUnlock()
        val secondSessionId = requireNotNull(appState.appLock.sessions.activeSessionId)
        assertTrue(appState.appLock.sessions.attachHost(secondSessionId, hostId = 20, replaceExistingHost = false))
        assertFalse(
            appState.completeAppUnlock(
                sessionId = firstSessionId,
                hostId = 10,
                foregroundReturnExpiresAtElapsedRealtime = null,
                dismissRetainedVisibleConversation = false,
            ),
        )
        assertTrue(appState.appLock.screenVisible)
        assertEquals(secondSessionId, appState.appLock.sessions.activeSessionId)
        assertTrue(
            appState.completeAppUnlock(
                sessionId = secondSessionId,
                hostId = 20,
                foregroundReturnExpiresAtElapsedRealtime = null,
                dismissRetainedVisibleConversation = false,
            ),
        )
        assertFalse(
            appState.completeAppUnlock(
                sessionId = secondSessionId,
                hostId = 20,
                foregroundReturnExpiresAtElapsedRealtime = null,
                dismissRetainedVisibleConversation = false,
            ),
        )
        assertFalse(appState.appLock.screenVisible)
    }

    @Test
    fun successfulPromptLifecycleReturnBypassesExactlyOneForegroundRelock() {
        enableDeviceCredential()
        val appState = testAppState()
        val sessionId = appState.unlockThroughPrompt(returnExpiresAt = 5_000L)
        assertTrue(appState.appLock.sessions.consumeForegroundReturn(nowElapsedRealtime = 4_999L))
        assertFalse(appState.appLock.screenVisible)
        assertEquals(null, appState.appLock.sessions.activeSessionId)
        appState.appLock.maybeShowForForeground()
        assertTrue(appState.appLock.screenVisible)
        assertEquals(sessionId + 1L, appState.appLock.sessions.activeSessionId)
    }

    @Test
    fun resumedPromptHostClearsAnAlreadyHandledForegroundReturn() {
        enableDeviceCredential()
        val appState = testAppState()
        val sessionId = appState.unlockThroughPrompt(returnExpiresAt = 5_000L)
        appState.appLock.sessions.clearForegroundReturn()
        appState.appLock.maybeShowForForeground()
        assertTrue(appState.appLock.screenVisible)
        assertEquals(sessionId + 1L, appState.appLock.sessions.activeSessionId)
    }

    @Test
    fun expiredPromptLifecycleReturnCannotBypassALaterForegroundLock() {
        enableDeviceCredential()
        val appState = testAppState()
        val sessionId = appState.unlockThroughPrompt(returnExpiresAt = 5_000L)
        assertFalse(appState.appLock.sessions.consumeForegroundReturn(nowElapsedRealtime = 5_001L))
        appState.appLock.maybeShowForForeground()
        assertTrue(appState.appLock.screenVisible)
        assertEquals(sessionId + 1L, appState.appLock.sessions.activeSessionId)
    }

    @Test
    fun realBackgroundCycleInvalidatesPromptLifecycleReturn() {
        enableDeviceCredential()
        val appState = testAppState()
        val sessionId = appState.unlockThroughPrompt(returnExpiresAt = Long.MAX_VALUE)
        appState.setAppInForeground(false)
        appState.setAppInForeground(true)
        assertTrue(appState.appLock.screenVisible)
        assertEquals(sessionId + 1L, appState.appLock.sessions.activeSessionId)
    }

    @Test
    fun explicitRetryCannotReplaceAnActivePlatformPrompt() {
        enableDeviceCredential()
        val appState = testAppState()
        appState.appLock.updateRequired(true)
        val activeSessionId = requireNotNull(appState.appLock.sessions.activeSessionId)
        assertTrue(appState.appLock.sessions.attachHost(activeSessionId, hostId = 10, replaceExistingHost = false))
        appState.appLock.requestUnlock()
        assertEquals(activeSessionId, appState.appLock.sessions.activeSessionId)
        assertTrue(
            appState.completeAppUnlock(
                sessionId = activeSessionId,
                hostId = 10,
                foregroundReturnExpiresAtElapsedRealtime = null,
                dismissRetainedVisibleConversation = false,
            ),
        )
        assertFalse(appState.appLock.screenVisible)
    }

    @Test
    fun terminalPromptErrorKeepsTheProtectedScreenAndRequiresANewRetrySession() {
        enableDeviceCredential()
        val appState = testAppState()
        appState.appLock.updateRequired(true)
        val failedSessionId = requireNotNull(appState.appLock.sessions.activeSessionId)
        assertTrue(appState.appLock.sessions.attachHost(failedSessionId, hostId = 10, replaceExistingHost = false))
        assertTrue(appState.terminateAppUnlock(failedSessionId, hostId = 10))
        assertTrue(appState.appLock.screenVisible)
        assertEquals(null, appState.appLock.sessions.activeSessionId)
        assertTrue(appState.appLock.unlockError != null)
        appState.appLock.requestUnlock()
        assertEquals(failedSessionId + 1L, appState.appLock.sessions.activeSessionId)
        assertEquals(null, appState.appLock.unlockError)
    }

    /** Turning another chat Off keeps this chat's auto-read session. */
    @Test
    fun disablingAnotherChatDoesNotStopOwnedAutoReadSession() {
        val appState = testAppState()
        val engine = FakeSessionEngine()
        appState.ttsController.attachEngine(engine)
        appState.saveTtsAutoReadInChat(groupA, true)
        assertTrue(
            appState.speakAloudAutoRead(groupA, listOf(TtsSpeakableEntry("s", "Sender", "Hello from A.")), Locale.US),
        )
        appState.saveTtsAutoReadInChat(groupB, false)
        assertTrue(appState.ownsTtsAutoReadSession(groupA))
    }

    /** A device default of Off keeps reading a chat that is On by its own choice. */
    @Test
    fun globalDefaultOffKeepsExplicitOnOwnedSession() {
        val appState = testAppState()
        val engine = FakeSessionEngine()
        appState.ttsController.attachEngine(engine)
        appState.saveTtsAutoReadInChat(groupA, true)
        assertTrue(
            appState.speakAloudAutoRead(groupA, listOf(TtsSpeakableEntry("s", "Sender", "Explicitly on.")), Locale.US),
        )
        appState.saveTtsAutoReadDeviceDefault(false)
        assertTrue(appState.ownsTtsAutoReadSession(groupA))
        assertTrue(appState.ttsController.state.value is TtsState.Speaking)
    }

    /** Clearing a chat's On choice under a device default of Off stops its session. */
    @Test
    fun clearingOverrideStopsOwnedSessionWhenGlobalDefaultIsOff() {
        val appState = testAppState()
        val engine = FakeSessionEngine()
        appState.ttsController.attachEngine(engine)
        appState.saveTtsAutoReadInChat(groupA, true)
        assertTrue(
            appState.speakAloudAutoRead(
                groupA,
                listOf(TtsSpeakableEntry("s", "Sender", "No longer inherited on.")),
                Locale.US,
            ),
        )
        appState.saveTtsAutoReadInChat(groupA, null)
        assertFalse(appState.ownsTtsAutoReadSession(groupA))
        assertTrue(appState.ttsController.state.value is TtsState.Idle)
    }

    /** Turning the device default On without a speech engine starts nothing. */
    @Test
    fun enablingGlobalDefaultWithoutEngineDoesNotStartSpeech() {
        val appState = testAppState()
        appState.saveTtsAutoReadDeviceDefault(true)
        assertTrue(appState.isConversationAutoRead(groupA))
        assertFalse(appState.ownsTtsAutoReadSession(groupA))
        assertTrue(appState.ttsController.state.value is TtsState.Idle)
    }

    /** Turning the device default Off stops a session that inherited On. */
    @Test
    fun globalDefaultOffStopsInheritedOwnedSession() {
        val appState = testAppState()
        val engine = FakeSessionEngine()
        appState.ttsController.attachEngine(engine)
        appState.saveTtsAutoReadDeviceDefault(true)
        assertTrue(
            appState.speakAloudAutoRead(groupA, listOf(TtsSpeakableEntry("s", "Sender", "Inherited on.")), Locale.US),
        )
        appState.saveTtsAutoReadDeviceDefault(false)
        assertFalse(appState.ownsTtsAutoReadSession(groupA))
    }

    /** After an account switch, the new account does not own the previous account's session. */
    @Test
    fun switchedAccountDoesNotOwnPreviousAccountsAutoReadSession() {
        val appState = testAppStateWithTwoAccounts(activeAccountRef = accountRef)
        val engine = FakeSessionEngine()
        appState.ttsController.attachEngine(engine)
        appState.saveTtsAutoReadInChat(groupA, true)
        assertTrue(
            appState.speakAloudAutoRead(
                groupA,
                listOf(TtsSpeakableEntry("s", "Sender", "Owned on account A.")),
                Locale.US,
            ),
        )
        assertTrue(appState.ownsTtsAutoReadSession(groupA))
        runBlocking { appState.setActiveAccount("account-b") }
        assertFalse(appState.ownsTtsAutoReadSession(groupA))
    }

    /** Manual playback takes the session from auto-read, and the next auto-read takes it back. */
    @Test
    fun speakAloudClearsAutoReadOwnershipWhileSpeakAloudAutoReadClaimsIt() {
        val appState = testAppState()
        val engine = FakeSessionEngine()
        appState.ttsController.attachEngine(engine)
        appState.saveTtsAutoReadInChat(groupA, true)
        assertTrue(
            appState.speakAloudAutoRead(groupA, listOf(TtsSpeakableEntry("auto", "Sender", "Auto-read.")), Locale.US),
        )
        assertTrue(appState.ownsTtsAutoReadSession(groupA))
        assertTrue(appState.speakAloud(listOf(TtsSpeakableEntry("manual", "Sender", "Manual playback.")), Locale.US))
        assertFalse(appState.ownsTtsAutoReadSession(groupA))
        assertTrue(
            appState.speakAloudAutoRead(
                groupA,
                listOf(TtsSpeakableEntry("auto-2", "Sender", "Auto-read again.")),
                Locale.US,
            ),
        )
        assertTrue(appState.ownsTtsAutoReadSession(groupA))
    }

    @Test
    fun removingOwningAccountStopsManualAndPausedSpeech() {
        listOf(false, true).forEach { pauseBeforeRemoval ->
            val appState = testAppState()
            appState.ttsController.attachEngine(FakeSessionEngine())
            assertTrue(
                appState.speakAloud(listOf(TtsSpeakableEntry("manual", "Sender", "Private account text.")), Locale.US),
            )
            if (pauseBeforeRemoval) {
                appState.ttsController.pause()
                assertTrue(appState.ttsController.state.value is TtsState.Paused)
            }
            appState.stopTtsForRemovedAccount(accountRef)
            assertTrue(appState.ttsController.state.value is TtsState.Idle)
        }
    }

    @Test
    fun removingOwningAccountStopsAutoReadSpeech() {
        val appState = testAppState()
        appState.ttsController.attachEngine(FakeSessionEngine())
        assertTrue(
            appState.speakAloudAutoRead(
                groupA,
                listOf(TtsSpeakableEntry("auto", "Sender", "Private auto-read text.")),
                Locale.US,
            ),
        )
        appState.stopTtsForRemovedAccount(accountRef)
        assertFalse(appState.ownsTtsAutoReadSession(groupA))
        assertTrue(appState.ttsController.state.value is TtsState.Idle)
    }

    @Test
    fun removingAnotherAccountDoesNotStopOwnedManualSpeech() {
        val appState = testAppStateWithTwoAccounts(activeAccountRef = accountRef)
        appState.ttsController.attachEngine(FakeSessionEngine())
        assertTrue(appState.speakAloud(listOf(TtsSpeakableEntry("manual", "Sender", "Account A text.")), Locale.US))
        appState.stopTtsForRemovedAccount("account-b")
        assertTrue(appState.ttsController.state.value is TtsState.Speaking)
    }

    /** Builds an app state with one active account wired to the test preferences. */
    private fun testAppState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(StateBNoDrafts),
            accountIdHexResolver = { null },
            accounts =
                listOf(stateBAccount(accountRef, "id-a")),
            activeAccountRef = accountRef,
            preferences = appPreferences,
            appLockPersistenceDispatcher = Dispatchers.Unconfined,
        )

    private fun enableDeviceCredential() {
        Shadow
            .extract<ShadowBiometricManager>(
                context.getSystemService(android.hardware.biometrics.BiometricManager::class.java),
            ).setCanAuthenticate(true)
    }

    private fun completeCurrentAppUnlock(appState: WhiteNoiseAppState) {
        val sessionId = requireNotNull(appState.appLock.sessions.activeSessionId)
        check(appState.appLock.sessions.attachHost(sessionId, hostId = 1, replaceExistingHost = false))
        check(
            appState.completeAppUnlock(
                sessionId = sessionId,
                hostId = 1,
                foregroundReturnExpiresAtElapsedRealtime = null,
            ),
        )
    }

    /** Locks, unlocks through host 10's prompt with a foreground-return window, and returns the session. */
    private fun WhiteNoiseAppState.unlockThroughPrompt(returnExpiresAt: Long): Long {
        appLock.updateRequired(true)
        val sessionId = requireNotNull(appLock.sessions.activeSessionId)
        assertTrue(appLock.sessions.attachHost(sessionId, hostId = 10, replaceExistingHost = false))
        assertTrue(completeAppUnlock(sessionId, 10, returnExpiresAt, dismissRetainedVisibleConversation = false))
        return sessionId
    }

    private fun WhiteNoiseAppState.completeAppUnlock(
        sessionId: Long,
        hostId: Long,
        foregroundReturnExpiresAtElapsedRealtime: Long?,
        dismissRetainedVisibleConversation: Boolean = true,
    ): Boolean {
        if (!appLock.sessions.complete(sessionId, hostId, foregroundReturnExpiresAtElapsedRealtime)) return false
        appLock.markUnlockSucceeded(dismissRetainedVisibleConversation = dismissRetainedVisibleConversation)
        return true
    }

    private fun WhiteNoiseAppState.terminateAppUnlock(
        sessionId: Long,
        hostId: Long,
    ): Boolean {
        if (!appLock.sessions.terminate(sessionId, hostId)) return false
        appLock.markUnlockFailed()
        return true
    }

    /** Builds an app state holding two accounts with the given one active. */
    private fun testAppStateWithTwoAccounts(activeAccountRef: String): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(StateBNoDrafts),
            accountIdHexResolver = { null },
            accounts =
                listOf(stateBAccount(accountRef, "id-a"), stateBAccount("account-b", "id-b")),
            activeAccountRef = activeAccountRef,
            preferences = appPreferences,
        )
}
