package dev.ipf.whitenoise.android.state

import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackSource
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.notifications.NotificationActionKind
import dev.ipf.whitenoise.android.notifications.NotificationActionTarget
import dev.ipf.whitenoise.android.notifications.NotificationGroupChild
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import dev.ipf.whitenoise.android.notifications.actionSignatureFor
import dev.ipf.whitenoise.android.notifications.dismissNotificationGroupGenerations
import dev.ipf.whitenoise.android.notifications.isValidAction
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceRecordingReview
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceReviewClip
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceReviewPlayback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import java.io.File
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class VoicePlaybackAndTtsLockBoundaryTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        VoicePlaybackController.stop()
        VoicePlaybackController.clearDurationCache()
        setDeviceLocked(false)
    }

    @After
    fun tearDown() {
        VoicePlaybackController.stop()
        VoicePlaybackController.clearDurationCache()
        setDeviceLocked(false)
    }

    @Test
    fun clearCrossAccountCachesStopsVoicePlaybackAndClearsDurationCache() {
        val appState = newAppState()
        val cachedFile = File(tempFolder.root, "account-a-voice.m4a")
        seedVoicePlayback("account-a", cachedFile)

        appState.clearCrossAccountCachesForTest()

        assertNull(VoicePlaybackController.state.value.key)
        assertNull(VoicePlaybackController.cachedDurationForTest(cachedFile))
    }

    @Test
    fun onTaskRemovedStopsVoicePlaybackAndClearsDurationCache() {
        val appState = newAppState()
        val cachedFile = File(tempFolder.root, "task-removed-voice.m4a")
        seedVoicePlayback("account-a", cachedFile)

        appState.onTaskRemoved()

        assertNull(VoicePlaybackController.state.value.key)
        assertNull(VoicePlaybackController.cachedDurationForTest(cachedFile))
    }

    @Test
    fun appLockStopsVoicePlaybackAndClearsDurationCacheOnRealAppState() {
        Shadow
            .extract<ShadowBiometricManager>(context.getSystemService(BiometricManager::class.java))
            .setCanAuthenticate(true)
        val appState = newAppState()
        val cachedFile = File(tempFolder.root, "app-lock-voice.m4a")
        seedVoicePlayback("account-a", cachedFile)
        assertEquals(4_200, VoicePlaybackController.cachedDurationForTest(cachedFile))

        appState.appLock.updateRequired(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(appState.appLock.enforceBackgroundAudioLockBoundary())

        assertNull(VoicePlaybackController.state.value.key)
        assertNull(VoicePlaybackController.cachedDurationForTest(cachedFile))
    }

    @Test
    fun stopRemovedAccountAudioStopsOwnedOrUnownedVoiceAndClearsDurationCache() {
        val appState = newAppState()
        val fileA = File(tempFolder.root, "account-a.m4a")
        val fileB = File(tempFolder.root, "account-b.m4a")

        seedVoicePlayback("account-a", fileA)
        appState.stopRemovedAccountAudio("account-a")
        assertNull(VoicePlaybackController.state.value.key)
        assertNull(VoicePlaybackController.cachedDurationForTest(fileA))

        seedVoicePlayback(null, fileA)
        appState.stopRemovedAccountAudio("account-a")
        assertNull(VoicePlaybackController.state.value.key)
        assertNull(VoicePlaybackController.cachedDurationForTest(fileA))

        seedVoicePlayback("account-b", fileB)
        appState.stopRemovedAccountAudio("account-a")
        assertEquals("voice-key", VoicePlaybackController.state.value.key)
        assertNull(VoicePlaybackController.cachedDurationForTest(fileB))
    }

    /** A pending background probe denies new audio work and preserves active playback up to the deadline. */
    @Test
    fun appLockPreservesPlaybackWhileValidatingGraceAndEnforcesMonotonicExpiry() =
        runTest {
            val harness = newMonotonicLockHarness(StandardTestDispatcher(testScheduler))
            val lock = harness.lock
            lock.updateRequired(true)
            testScheduler.runCurrent()
            lock.updateDelay(AppLockDelay.OneMinute)
            lock.onAppForegrounded(nowMillis = 10_000L)
            lock.markUnlockSucceeded(nowMillis = 10_000L, nowElapsedRealtime = harness.nowElapsed)
            val stopsAfterShowScreen = harness.ttsStops
            assertEquals(stopsAfterShowScreen, harness.voiceStops)

            harness.inForeground = false
            lock.onAppBackgrounded(nowMillis = 10_000L, nowElapsedRealtime = harness.nowElapsed)
            lock.scheduleTtsStopAtLockBoundary(harness.nowElapsed)
            assertFalse(lock.enforceBackgroundAudioLockBoundary(harness.nowElapsed))
            assertEquals(stopsAfterShowScreen, harness.ttsStops)
            assertEquals(stopsAfterShowScreen, harness.voiceStops)

            testScheduler.runCurrent()
            assertTrue(lock.enforceBackgroundAudioLockBoundary(harness.nowElapsed))
            assertEquals(stopsAfterShowScreen, harness.ttsStops)

            // Simulate CPU deep sleep: monotonic elapsedRealtime jumps +65s while coroutine delay is frozen.
            harness.nowElapsed += 65_000L
            assertFalse(lock.enforceBackgroundAudioLockBoundary())
            assertEquals(stopsAfterShowScreen + 1, harness.ttsStops)
            assertEquals(stopsAfterShowScreen + 1, harness.voiceStops)
        }

    @Test
    fun appLockBoundaryStopsTtsAndVoiceImmediatelyAndOnMonotonicLoopWake() =
        runTest {
            val harness = newMonotonicLockHarness(StandardTestDispatcher(testScheduler))
            val lock = harness.lock
            lock.updateRequired(true)
            testScheduler.runCurrent()
            lock.onAppForegrounded(nowMillis = 10_000L)
            lock.markUnlockSucceeded(nowMillis = 10_000L, nowElapsedRealtime = harness.nowElapsed)
            lock.updateDelay(AppLockDelay.Immediately)
            harness.inForeground = false
            lock.onAppBackgrounded(nowMillis = 10_000L, nowElapsedRealtime = harness.nowElapsed)
            val beforeImmediate = harness.ttsStops
            lock.scheduleTtsStopAtLockBoundary(harness.nowElapsed)
            assertEquals(beforeImmediate + 1, harness.ttsStops)
            assertEquals(beforeImmediate + 1, harness.voiceStops)

            harness.inForeground = true
            lock.onAppForegrounded(nowMillis = 11_000L)
            lock.markUnlockSucceeded(nowMillis = 11_000L, nowElapsedRealtime = harness.nowElapsed)
            lock.updateDelay(AppLockDelay.OneMinute)
            harness.inForeground = false
            lock.onAppBackgrounded(nowMillis = 11_000L, nowElapsedRealtime = harness.nowElapsed)
            testScheduler.runCurrent()
            val beforeLoop = harness.ttsStops
            lock.scheduleTtsStopAtLockBoundary(harness.nowElapsed)
            harness.nowElapsed += 61_000L
            advanceTimeBy(5_001L)
            runCurrent()
            assertEquals(beforeLoop + 1, harness.ttsStops)
            assertEquals(beforeLoop + 1, harness.voiceStops)
        }

    @Test
    fun appLockWithoutDeviceCredentialKeepsForegroundAudioAlive() =
        runTest {
            val harness = newMonotonicLockHarness(StandardTestDispatcher(testScheduler))
            val lock = harness.lock
            lock.updateRequired(true)
            testScheduler.runCurrent()
            Shadow
                .extract<ShadowBiometricManager>(context.getSystemService(BiometricManager::class.java))
                .setCanAuthenticate(false)
            lock.refreshCredentialAvailability()
            testScheduler.runCurrent()
            assertTrue(lock.required)
            assertFalse(lock.credentialAvailable)

            val ttsStopsBefore = harness.ttsStops
            val voiceStopsBefore = harness.voiceStops
            assertTrue(lock.enforceBackgroundAudioLockBoundary(harness.nowElapsed))
            lock.scheduleTtsStopAtLockBoundary(harness.nowElapsed)
            assertEquals(ttsStopsBefore, harness.ttsStops)
            assertEquals(voiceStopsBefore, harness.voiceStops)
        }

    @Test
    fun ttsHistoryPagerRefusesDecryptedHistoryWhenDeviceLockedOrAppLockExpired() =
        runBlocking {
            Shadow
                .extract<ShadowBiometricManager>(context.getSystemService(BiometricManager::class.java))
                .setCanAuthenticate(true)
            val appState = newAppState()
            val group = testGroupRecord()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group,
                    accountRefOverride = "account-a",
                )
            appState.attachConversationController(controller)
            try {
                val pager = appState.ttsHistoryPagerFor("account-a", group.groupIdHex)
                assertNotNull(pager)

                setDeviceLocked(true)
                assertNull(appState.ttsHistoryPagerFor("account-a", group.groupIdHex))
                assertFalse(requireNotNull(pager).hasMoreBefore)
                assertFalse(pager.hasMoreAfter)
                assertTrue(pager.timelineRecords().isEmpty())
                assertFalse(pager.loadOlder())
                assertFalse(pager.loadNewer())
                assertFalse(pager.ensureLoaded("m1", 1uL))
                setDeviceLocked(false)

                appState.ttsController.attachEngine(FakeSessionEngine())
                assertTrue(appState.speakAloud(listOf(TtsSpeakableEntry("m1", "Maya", "Private text.")), Locale.US))
                assertTrue(appState.ttsController.state.value is TtsState.Speaking)
                appState.appLock.updateRequired(true)
                shadowOf(Looper.getMainLooper()).idle()
                assertNull(appState.ttsHistoryPagerFor("account-a", group.groupIdHex))
                assertTrue(appState.ttsController.state.value is TtsState.Idle)
            } finally {
                appState.detachConversationController(controller)
                controller.onCleared()
            }
        }

    @Test
    fun voiceRecordingReviewStampsAccountAndGroupOntoReviewClips() =
        runTest {
            val file = tempFolder.newFile("draft.m4a").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val played = mutableListOf<VoiceReviewClip>()
            val review =
                VoiceRecordingReview(
                    scope = this,
                    ownerIsCurrent = { true },
                    send = { _, _, _, accepted -> accepted(true) },
                    accountRef = "account-a",
                    groupIdHex = "group-a",
                    playback =
                        object : VoiceReviewPlayback {
                            override suspend fun play(clip: VoiceReviewClip): Boolean {
                                played += clip
                                return true
                            }

                            override fun pause(key: String) = Unit

                            override fun stop(key: String) = Unit

                            override fun isPlaying(key: String): Boolean = false
                        },
                )

            assertTrue(review.adopt(file, 1_500L))
            val clip = requireNotNull(review.clip)
            assertEquals("account-a", clip.accountRef)
            assertEquals("group-a", clip.groupIdHex)
            review.togglePlayback(clip)
            runCurrent()
            assertEquals(listOf(clip), played)
            review.detach()
        }

    @Test
    fun dismissingNotificationGroupRevokesActionTokenWithoutBreakingShortcutTapToken() =
        runBlocking {
            val tokens = NotificationTapTokens.create(context)
            val tag = "account-a|group-dismiss-test"
            val target =
                NotificationActionTarget(
                    target =
                        NotificationTarget(
                            "account-a",
                            "group-dismiss-test",
                            "msg-1",
                            NotificationTargetKind.MESSAGE,
                        ),
                    notificationTag = tag,
                    notificationId = 1001,
                )
            val shortcutToken = tokens.tokenFor(tag, "account-a")
            val actionSignature = tokens.actionSignatureFor(NotificationActionKind.REPLY, target)
            assertTrue(tokens.isValid(tag, shortcutToken))
            assertTrue(tokens.isValidAction(NotificationActionKind.REPLY, target, false, null, actionSignature))

            dismissNotificationGroupGenerations(
                context = context,
                children = listOf(NotificationGroupChild(tag, 1001, "gen-1")),
                read = { emptyArray() },
                request = {},
            )

            assertFalse(tokens.isValidAction(NotificationActionKind.REPLY, target, false, null, actionSignature))
            assertTrue(tokens.isValid(tag, shortcutToken))
            tokens.remove(tag)
        }

    private fun setDeviceLocked(locked: Boolean) {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        shadowOf(keyguard).setIsDeviceLocked(locked)
    }

    @Suppress("UNCHECKED_CAST")
    private fun seedVoicePlayback(
        accountRef: String?,
        cachedFile: File,
    ) {
        VoicePlaybackController.seedDurationCacheForTest(cachedFile, 4_200)
        val field = VoicePlaybackController::class.java.getDeclaredField("_state").apply { isAccessible = true }
        val state = field.get(VoicePlaybackController) as MutableStateFlow<VoicePlaybackController.PlaybackState>
        state.value =
            VoicePlaybackController.PlaybackState(
                key = "voice-key",
                isPlaying = true,
                ready = true,
                sessionId = 7L,
                source = accountRef?.let { VoicePlaybackSource(it, "group", "msg", "Maya") },
            )
    }

    private class MonotonicLockHarness(
        val lock: AppLockController,
    ) {
        var nowElapsed = 1_000L
        var inForeground = true
        var ttsStops = 0
        var voiceStops = 0
    }

    private fun newMonotonicLockHarness(dispatcher: TestDispatcher): MonotonicLockHarness {
        Shadow
            .extract<ShadowBiometricManager>(context.getSystemService(BiometricManager::class.java))
            .setCanAuthenticate(true)
        val prefs = context.getSharedPreferences("app-lock-monotonic-sleep-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        lateinit var harness: MonotonicLockHarness
        val lock =
            AppLockController(
                context = context,
                preferences = prefs,
                scope = TestScope(dispatcher),
                persistSetting = { block -> prefs.edit().apply(block).commit() },
                timestampWrite = {},
                persistenceDispatcher = dispatcher,
                appInForeground = { harness.inForeground },
                stopSpeaking = { harness.ttsStops += 1 },
                stopVoicePlayback = { harness.voiceStops += 1 },
                presentNotice = {},
                resumeForegroundWork = {},
                resumeDeferredWork = {},
                onUnlockSucceeded = {},
                onScreenShown = {},
                elapsedRealtime = { harness.nowElapsed },
            )
        harness = MonotonicLockHarness(lock)
        return harness
    }

    private fun testGroupRecord(): AppGroupRecordFfi =
        StateRecords.groupRecord(
            groupIdHex = "aa".repeat(32),
            profilePresent = true,
            name = "Private",
            admins = listOf("aa".repeat(32)),
            relays = listOf("wss://relay.example"),
            nostrGroupIdHex = "bb".repeat(32),
        )

    private fun newAppState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(NoOpDraftPersistence),
            accountIdHexResolver = { null },
            accounts =
                listOf(
                    AccountSummaryFfi("account-a", "aa".repeat(32), true, false, false, true, false),
                    AccountSummaryFfi("account-b", "bb".repeat(32), true, false, false, true, false),
                ),
            activeAccountRef = "account-a",
            preferences = context.getSharedPreferences("voice-tts-boundary-test", Context.MODE_PRIVATE),
            appLockPersistenceDispatcher = Dispatchers.Unconfined,
        )
}
