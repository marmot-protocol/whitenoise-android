package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RetentionSweepReportFfi
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardSheetSubmitCoordinator
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardRequestHost
import dev.ipf.whitenoise.android.ui.conversation.messages.overlayState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/**
 * Invariant gate for restored forwards (#6383): no forward publishes text whose source is gone. A restored text whose
 * source expired, was deleted by its sender, was invalidated, or was saved under a temporary local id is discarded
 * with the notice the media path gives, inside or outside the loaded window, while a still-present source restores and
 * forwards normally. Confirm, the send itself and Retry recheck the saved deadline, an open message picker closes at
 * it, and the retention sweep clears a saved forward past it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RestoredForwardSourceCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val controllers = mutableListOf<ConversationController>()
    private val chatsControllers = mutableListOf<ChatsController>()

    /** Releases controllers and their temporary probe caches after each test. */
    @After
    fun tearDown() {
        controllers.forEach { controller ->
            controller.appState.attachChatsController(null)
            controller.onCleared()
            cleanupForwardProbeTempDir(controller)
        }
        controllers.clear()
        chatsControllers.forEach(ChatsController::onCleared)
        chatsControllers.clear()
    }

    /** A restored text whose source MDK still holds but whose disappearing deadline passed is discarded. */
    @Test
    fun restoredTextFromAnExpiredOffWindowSourceIsDiscarded() {
        val expired = timelineRecord(SOURCE_ID, 4uL, plaintext = TEXT).copy(retentionExpiresAt = 1uL)
        val lookups = AtomicInteger(0)
        val restored = restore(lookup = { id -> expired.takeIf { id == SOURCE_ID }.also { lookups.incrementAndGet() } })
        restored.assertDiscarded()
        assertEquals("the off-window source must be looked up in MDK", 1, lookups.get())
    }

    /** A restored text whose source MDK no longer retains, as after a sender's deletion, is discarded. */
    @Test
    fun restoredTextFromASenderDeletedOffWindowSourceIsDiscarded() {
        restore(lookup = { null }).assertDiscarded()
    }

    /** A restored text whose loaded source row became a deletion tombstone is discarded without a lookup. */
    @Test
    fun restoredTextFromASenderDeletedLoadedSourceIsDiscarded() {
        val tombstone = timelineRecord(SOURCE_ID, 4uL, plaintext = TEXT).copy(deleted = true)
        restore(loaded = listOf(tombstone)).assertDiscarded()
    }

    /** A restored text whose loaded source row was invalidated is discarded. */
    @Test
    fun restoredTextFromAnInvalidatedLoadedSourceIsDiscarded() {
        val invalid = timelineRecord(SOURCE_ID, 4uL, plaintext = TEXT).copy(invalidationStatus = "rejected")
        restore(loaded = listOf(invalid)).assertDiscarded()
    }

    /** A text saved while its send was still pending carries a temporary id that never resolves, so it is discarded. */
    @Test
    fun restoredTextSavedUnderATemporaryIdIsDiscarded() {
        restore(sourceId = "123e4567-e89b-12d3-a456-426614174000", lookup = { null }).assertDiscarded()
    }

    /** A restored text whose saved disappearing deadline has passed is discarded even while its row is still loaded. */
    @Test
    fun restoredTextPastItsSavedDeadlineIsDiscarded() {
        val loaded = timelineRecord(SOURCE_ID, 4uL, plaintext = TEXT)
        restore(loaded = listOf(loaded), savedExpiresAt = 1uL).assertDiscarded()
    }

    /** A restored text whose loaded source is still present, even after an edit, restores and forwards normally. */
    @Test
    fun restoredTextFromAValidLoadedSourceForwards() {
        val edited =
            timelineRecord(SOURCE_ID, 4uL, plaintext = "edited words").copy(
                edit = TimelineEditSummaryFfi(1uL, "e1".repeat(32), 5uL),
                retentionExpiresAt = FAR_FUTURE,
            )
        restore(loaded = listOf(edited), savedExpiresAt = FAR_FUTURE).assertForwards()
    }

    /** A restored text whose source is outside the loaded window forwards once MDK confirms it is still present. */
    @Test
    fun restoredTextFromAValidOffWindowSourceForwardsAfterLookup() {
        val record = timelineRecord(SOURCE_ID, 4uL, plaintext = TEXT)
        val lookups = AtomicInteger(0)
        val restored = restore(lookup = { id -> record.takeIf { id == SOURCE_ID }.also { lookups.incrementAndGet() } })
        restored.assertForwards()
        assertTrue("the off-window source must be confirmed through MDK", lookups.get() >= 1)
    }

    /** A text whose deadline passes before it is sent fails as expired, sends nothing, and cannot be retried. */
    @Test
    fun forwardSessionNeverPublishesTextPastItsDeadline() =
        runTest {
            val transport = RecordingForwardTransport()
            val session = textSession(transport) { 100uL }
            session.start()
            advanceUntilIdle()
            assertEquals(ForwardFailureStage.Expired, session.onlyTargetStage())
            assertTrue(transport.published.isEmpty())
            assertFalse(session.state.value.canRetry)
        }

    /** Retry rechecks the deadline, so a text that failed to send and then expired is never sent. */
    @Test
    fun retryNeverPublishesTextThatExpiredAfterTheFirstAttempt() =
        runTest {
            var now = 99uL
            val transport =
                RecordingForwardTransport(
                    scriptedOutcomeOnce = mutableMapOf("target" to ScriptedAdmission.FailBeforeAdmission),
                    scriptedMessageIndex = 0,
                )
            val session = textSession(transport) { now }
            session.start()
            advanceUntilIdle()
            assertTrue("the first attempt must fail retryably", session.state.value.canRetry)
            now = 100uL
            session.retryFailed()
            advanceUntilIdle()
            assertEquals(ForwardFailureStage.Expired, session.onlyTargetStage())
            assertTrue(transport.published.isEmpty())
        }

    /** An open message picker holding a text snapshot stays open before its deadline and closes at it. */
    @Test
    fun anOpenMessagePickerClosesWhenItsTextReachesItsDeadline() {
        val snapshot = ForwardMessagePayload.Text("group", SOURCE_ID, TEXT, expiresAtSeconds = 100uL)
        val eligibility = mutableStateOf<ForwardEligibility>(ForwardEligibility.Eligible(snapshot))
        val availability = MessageBubbleForwardAvailability(eligibility, mutableStateOf(false)) { snapshot }
        val before = availability.overlayState(false, true, snapshot, deleted = false, nowSeconds = 99uL)
        assertTrue(before.pickerVisible)
        eligibility.value = ForwardEligibility.Blocked(ForwardBlockedReason.ExpiredAttachment)
        val after = availability.overlayState(false, true, snapshot, deleted = false, nowSeconds = 100uL)
        assertFalse("an expired text snapshot must close its picker", after.pickerVisible)
        assertNull(after.openPayload)
    }

    /** Confirm refuses a text past its deadline in any picker, says it expired, and starts no forward. */
    @Test
    fun confirmRefusesATextPastItsDeadline() {
        val appState = sweepAppState()
        val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
        try {
            val payload = ForwardMessagePayload.Text("group", SOURCE_ID, TEXT, expiresAtSeconds = 1uL)
            val coordinator =
                ForwardSheetSubmitCoordinator(
                    scope = scope,
                    appState = appState,
                    requestId = "expired-confirm",
                    sourceAccountRef = ConversationTimelineTestIds.ACCOUNT_REF,
                    payloads = listOf(payload),
                    canSubmit = { true },
                    verifySubmit = null,
                    onDismiss = {},
                )
            assertFalse(coordinator.onForward(ConversationTimelineTestIds.ACCOUNT_REF, listOf(DESTINATION), emptyMap()))
            assertNull("an expired text must not start forwarding", appState.forwarding.state.value)
            assertEquals(R.string.forward_failed_expired, coordinator.startFailure)
        } finally {
            scope.cancel()
        }
    }

    /** The retention sweep clears the account's saved forward once its saved deadline passes, and not before. */
    @Test
    fun retentionSweepClearsASavedForwardPastItsDeadline() =
        runBlocking {
            val appState = sweepAppState()
            val store = ForwardTestPendingStore()
            appState.forwardRequestPersistence.override(
                SerializedPendingForwardRequestStore(store, ioDispatcher = Dispatchers.Main.immediate),
            )
            val account = ConversationTimelineTestIds.ACCOUNT_REF
            val payload = ForwardMessagePayload.Text("group", SOURCE_ID, TEXT, expiresAtSeconds = 100uL)
            val saved = PendingForwardRequest("swept", account, "group", listOf(payload), null, emptyList())
            store.save(saved)
            appState.runRetentionSweep(account, nowMillis = 99_999L)
            appState.runRetentionSweep("another-account", nowMillis = 100_000L)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("a live or other account's forward stays", saved, store.current)
            appState.runRetentionSweep(account, nowMillis = 100_000L)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("the expired forward must leave the encrypted slot", store.current)
        }

    /** One mounted restored picker and its backing store. */
    private inner class Restored(
        val conversation: ConversationController,
        val store: ForwardTestPendingStore,
    ) {
        /** The request is gone, nothing started forwarding, and the person saw the restore-discarded notice. */
        fun assertDiscarded() {
            composeRule.waitUntil(timeoutMillis = 5_000) { store.current == null }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("forward.confirm").assertDoesNotExist()
            assertNull("a discarded restore must not start forwarding", conversation.appState.forwarding.state.value)
            assertEquals(
                AppText.Resource(R.string.forward_restore_discarded),
                conversation.appState.transientNotice?.title,
            )
        }

        /** Confirm enables, and tapping it starts one forward of the saved text to the saved destination. */
        fun assertForwards() {
            composeRule.waitUntil(timeoutMillis = 5_000) { isConfirmEnabled() }
            composeRule.onNodeWithTag("forward.confirm").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) { conversation.appState.forwarding.state.value != null }
            val started = requireNotNull(conversation.appState.forwarding.state.value)
            assertEquals(listOf(DESTINATION), started.targets.map { it.groupIdHex })
        }
    }

    /**
     * Saves one restored text forward of [sourceId] and mounts the production restore host. Only [loaded] rows are in
     * the controller's window; [lookup] answers MDK's one-message window, and null means MDK no longer retains it.
     */
    private fun restore(
        sourceId: String = SOURCE_ID,
        loaded: List<TimelineMessageRecordFfi> = emptyList(),
        savedExpiresAt: ULong? = null,
        lookup: (String) -> TimelineMessageRecordFfi? = { error("unexpected off-window lookup for $it") },
    ): Restored {
        val anchor = timelineRecord(ANCHOR_ID, 2uL, plaintext = "anchor")
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                overrideRecords = listOf(anchor) + loaded,
                onOpenMessageWindow = lookup,
            ) { emptyList() }
        val store = ForwardTestPendingStore.install(conversation)
        ForwardTestPendingStore.attachDestinationChats(conversation, chatsControllers, listOf(DESTINATION))
        conversation.appState.accountListLoaded = true
        val payload = ForwardMessagePayload.Text(conversation.group.groupIdHex, sourceId, TEXT, savedExpiresAt)
        store.save(ForwardTestPendingStore.pendingRequest("restored-text", conversation, listOf(payload), DESTINATION))
        composeRule.setContent { RestoredForwardRequestHost(conversation.appState, conversation) }
        return Restored(conversation, store)
    }

    /** A one-target forward of a text whose saved deadline is second 100, read against [clock]. */
    private fun CoroutineScope.textSession(
        transport: ForwardTransport,
        clock: () -> ULong,
    ) = ForwardSession(
        scope = this,
        messages = listOf(ForwardMessagePayload.Text("source", "m1", TEXT, expiresAtSeconds = 100uL)),
        targetGroupIds = listOf("target"),
        transport = transport,
        clockSeconds = clock,
    )

    /** The failure stage of this one-target session's only destination. */
    private fun ForwardSession.onlyTargetStage(): ForwardFailureStage? = state.value.targets.single().failureStage

    /** An app state whose engine answers retention sweeps with an empty report and refuses any other call. */
    private fun sweepAppState(): WhiteNoiseAppState {
        val marmot =
            Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
                proxy,
                method,
                arguments,
                ->
                when {
                    method.name.startsWith("sweepExpiredRetention") -> RetentionSweepReportFfi(groups = emptyList())
                    method.name == "hashCode" -> System.identityHashCode(proxy)
                    method.name == "equals" -> proxy === arguments?.firstOrNull()
                    method.name == "toString" -> "SweepOnlyMarmot"
                    else -> error("Unexpected Marmot call: ${method.name}")
                }
            } as MarmotInterface
        val scripted = ScriptedConversationLiveSubscriptions(emptyList(), conversationTimelineTestGroup())
        return conversationTimelineTestAppState(
            scripted.subscriptions,
            marmotRuntime = AppMarmotRuntime(rootPath = "test", marmot = marmot),
        )
    }

    /** True when the picker's confirm button is currently enabled. */
    private fun isConfirmEnabled(): Boolean =
        runCatching {
            composeRule.onNodeWithTag("forward.confirm").assertIsEnabled()
            true
        }.getOrDefault(false)

    private companion object {
        val SOURCE_ID = "f1".repeat(32)
        val ANCHOR_ID = "f0".repeat(32)
        const val DESTINATION = "dest-a"
        const val TEXT = "disappearing words"
        const val FAR_FUTURE = 4_000_000_000uL
    }
}
