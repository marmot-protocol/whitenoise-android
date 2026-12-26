package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalForwardNativeFreshnessIntervalMs
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardRequestHost
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardValidationState
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberRestoredForwardValidation
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Part of the [RestoredForwardSourceCoverageTest] gate (#6383): MDK's answer about a restored text's source holds for
 * the request. A rejection stays final when an older copy of the source loads afterwards, or counts while MDK's
 * answer is on its way. One failed lookup at Confirm is checked again rather than leaving Confirm with nothing
 * started, and an unreadable hide list holds the check.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RestoredTextSourceRecheckTest {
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

    /**
     * MDK says a restored text's source is gone while the chat's first page is held, and that page holds an older copy
     * of the source. Once the page counts, the restore still discards and Confirm stays refused.
     */
    @Test
    fun anOlderCopyLoadedAfterMdkRejectedTheSourceKeepsTheRestoreDiscarded() {
        val lookups = AtomicInteger(0)
        val olderCopy = timelineRecord(SOURCE_ID, 4uL, plaintext = TEXT)
        val conversation =
            probeController(loaded = listOf(olderCopy)) {
                lookups.incrementAndGet()
                null
            }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            val loaded = conversation.timeline.any { it.record.messageIdHex == SOURCE_ID }
            conversation.hasPublishedAuthoritativeTimeline && loaded
        }
        // Hold the first page: until it counts, its copy of the source is not trusted and MDK is asked instead.
        composeRule.runOnIdle { conversation.hasPublishedAuthoritativeTimeline = false }
        val payload = ForwardMessagePayload.Text(conversation.group.groupIdHex, SOURCE_ID, TEXT)
        val request = ForwardTestPendingStore.pendingRequest("held-page", conversation, listOf(payload), DESTINATION)
        var validation: RestoredForwardValidationState? = null
        composeRule.setContent {
            validation = rememberRestoredForwardValidation(conversation.appState, conversation, request)
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { validation?.gate?.shouldDiscard == true }
        assertEquals("the source must be checked in MDK", 1, lookups.get())
        composeRule.runOnIdle { conversation.hasPublishedAuthoritativeTimeline = true }
        composeRule.waitForIdle()
        val liveState = composeRule.runOnIdle { conversation.validateLiveTextForwardPayload(payload) }
        assertEquals("the older copy now passes the live check", ForwardMediaSourceState.Valid, liveState)
        val current = requireNotNull(validation)
        assertTrue("an older copy loaded after MDK's rejection must not revive the restore", current.gate.shouldDiscard)
        assertFalse("Confirm must stay refused", current.gate.confirmEnabled || current.canSubmit())
    }

    /**
     * The chat's first page counts while MDK's answer about a restored text's source is still on its way, and that
     * page holds an older copy of the source. The lookup is not dropped: MDK's answer that the source is gone
     * discards the restore, and a Confirm tapped before it lands sends nothing.
     */
    @Test
    fun aStalePageThatCountsBeforeMdkAnswersCannotLetConfirmSend() {
        val lookups = AtomicInteger(0)
        val mdkAnswers = CountDownLatch(1)
        val olderCopy = timelineRecord(SOURCE_ID, 4uL, plaintext = TEXT).copy(retentionExpiresAt = FAR_FUTURE)
        val conversation =
            probeController(loaded = listOf(olderCopy)) { id ->
                if (id == SOURCE_ID) {
                    lookups.incrementAndGet()
                    mdkAnswers.await(10, TimeUnit.SECONDS)
                }
                null
            }
        try {
            val store = holdFirstPageAndRestore(conversation, olderCopy)
            composeRule.waitUntil(timeoutMillis = 5_000) { lookups.get() >= 1 }
            composeRule.runOnIdle { conversation.hasPublishedAuthoritativeTimeline = true }
            composeRule.waitForIdle()
            if (isConfirmEnabled()) composeRule.onNodeWithTag("forward.confirm").performClick()
            composeRule.waitForIdle()
            mdkAnswers.countDown()
            val discarded = runCatching { composeRule.waitUntil(timeoutMillis = 5_000) { store.current == null } }
            assertNull("a stale page must not let Confirm send the text", conversation.appState.forwarding.state.value)
            assertTrue("MDK's answer must still discard the restore", discarded.isSuccess)
        } finally {
            mdkAnswers.countDown()
        }
    }

    /**
     * Waits for [olderCopy] to load, holds the first page so it does not count, then saves a restored request for it
     * and mounts the restored picker host. Returns the request store.
     */
    private fun holdFirstPageAndRestore(
        conversation: ConversationController,
        olderCopy: TimelineMessageRecordFfi,
    ): ForwardTestPendingStore {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            val loaded = conversation.timeline.any { it.record.messageIdHex == olderCopy.messageIdHex }
            conversation.hasPublishedAuthoritativeTimeline && loaded
        }
        composeRule.runOnIdle { conversation.hasPublishedAuthoritativeTimeline = false }
        val store = ForwardTestPendingStore.install(conversation)
        ForwardTestPendingStore.attachDestinationChats(conversation, chatsControllers, listOf(DESTINATION))
        conversation.appState.accountListLoaded = true
        val payload = ForwardMessagePayload.Text(conversation.group.groupIdHex, SOURCE_ID, TEXT, FAR_FUTURE)
        store.save(ForwardTestPendingStore.pendingRequest("stale-page", conversation, listOf(payload), DESTINATION))
        composeRule.setContent {
            CompositionLocalProvider(LocalForwardNativeFreshnessIntervalMs provides 60_000L) {
                RestoredForwardRequestHost(conversation.appState, conversation)
            }
        }
        return store
    }

    /**
     * The restore checks an off-window source in MDK and enables Confirm, then Confirm's own lookup fails once. Confirm
     * checks again while it still owns the picker and starts the forward.
     */
    @Test
    fun aFailedLookupAtConfirmIsCheckedAgainAndForwards() {
        val record = timelineRecord(SOURCE_ID, 4uL, plaintext = TEXT).copy(retentionExpiresAt = FAR_FUTURE)
        val lookups = AtomicInteger(0)
        val failNextLookup = AtomicBoolean(false)
        val conversation =
            probeController { id ->
                lookups.incrementAndGet()
                check(!failNextLookup.getAndSet(false)) { "MDK lookup failed" }
                record.takeIf { id == SOURCE_ID }
            }
        val store = ForwardTestPendingStore.install(conversation)
        ForwardTestPendingStore.attachDestinationChats(conversation, chatsControllers, listOf(DESTINATION))
        conversation.appState.accountListLoaded = true
        val payload = ForwardMessagePayload.Text(conversation.group.groupIdHex, SOURCE_ID, TEXT, FAR_FUTURE)
        store.save(ForwardTestPendingStore.pendingRequest("confirm-retry", conversation, listOf(payload), DESTINATION))
        composeRule.setContent {
            CompositionLocalProvider(LocalForwardNativeFreshnessIntervalMs provides 60_000L) {
                RestoredForwardRequestHost(conversation.appState, conversation)
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { lookups.get() >= 1 && isConfirmEnabled() }
        val lookupsBeforeConfirm = lookups.get()
        failNextLookup.set(true)
        composeRule.onNodeWithTag("forward.confirm").performClick()
        val started =
            runCatching {
                composeRule.waitUntil(timeoutMillis = 5_000) { conversation.appState.forwarding.state.value != null }
            }.isSuccess
        assertTrue("one failed lookup at Confirm must not drop the forward", started)
        val forward = requireNotNull(conversation.appState.forwarding.state.value)
        assertEquals(listOf(DESTINATION), forward.targets.map { it.groupIdHex })
        assertTrue("Confirm must ask MDK again after the failure", lookups.get() >= lookupsBeforeConfirm + 2)
    }

    /**
     * While the hide list cannot be read, a text source is neither passed nor discarded: the live check waits, and the
     * MDK check is indeterminate even though MDK still holds the message, so the picker retries instead of sending.
     */
    @Test
    fun anUnreadableHideListHoldsTheTextCheckInsteadOfPassingIt() =
        runBlocking {
            val record = timelineRecord(SOURCE_ID, 4uL, plaintext = TEXT).copy(retentionExpiresAt = FAR_FUTURE)
            val conversation = probeController { id -> record.takeIf { id == SOURCE_ID } }
            val account = requireNotNull(conversation.boundAccountRef)
            val groupId = conversation.group.groupIdHex
            val securePrefs =
                conversation.appState.appContext.getSharedPreferences(
                    MessageHideSecureStore.SECURE_PREFERENCES_NAME,
                    Context.MODE_PRIVATE,
                )
            // A truncated sealed payload makes the encrypted hide-list store fail to open.
            securePrefs.edit().putString("payload", "AAAA").commit()
            try {
                assertNull(conversation.appState.hiddenMessageIdsInGroupOrNull(account, groupId))
                val payload = ForwardMessagePayload.Text(groupId, SOURCE_ID, TEXT, FAR_FUTURE)
                assertEquals(ForwardMediaSourceState.Pending, conversation.validateLiveTextForwardPayload(payload))
                assertEquals(
                    ForwardOffWindowSourceOutcome.Indeterminate,
                    conversation.checkCapturedTextSource(payload, pendingSendAllowed = false).outcome,
                )
            } finally {
                securePrefs.edit().remove("payload").commit()
            }
        }

    /** A signed-in conversation with an anchor and [loaded] rows in its window, whose MDK window answers [lookup]. */
    private fun probeController(
        loaded: List<TimelineMessageRecordFfi> = emptyList(),
        lookup: (String) -> TimelineMessageRecordFfi?,
    ): ConversationController =
        createForwardLocalProbeController(
            controllers = controllers,
            overrideRecords = listOf(timelineRecord(ANCHOR_ID, 2uL, plaintext = "anchor")) + loaded,
            onOpenMessageWindow = lookup,
        ) { emptyList() }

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
