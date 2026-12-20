package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalForwardNativeFreshnessIntervalMs
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardRequestHost
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Round 13 regression proving that unrelated timeline updates faster than the native freshness interval do not
 * starve restored native eviction detection while keeping probing metadata-only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ForwardLocalAttachmentRound13RegressionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val controllers = mutableListOf<ConversationController>()
    private val chatsControllers = mutableListOf<ChatsController>()

    /** Releases controllers and deletes temporary probe disk caches after each test. */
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
     * Unrelated timeline updates arriving faster than `LocalForwardNativeFreshnessIntervalMs` must not reset the
     * native freshness timer: once Keep evicts native-only B, the scheduled metadata-only probe detects eviction and
     * retires the restored request automatically without tapping Confirm.
     */
    @Test
    fun unrelatedTimelineUpdatesFasterThanFreshnessIntervalDoNotPostponeNativeEvictionDetection() {
        val (idA, idB) = "d1".repeat(32) to "d2".repeat(32)
        val refA = ForwardTestPendingStore.locatorPhoto("https://blossom.example/d1")
        val recordA = ForwardTestPendingStore.mediaRecord(idA, 2uL, refA, "off-window-a")
        val recordB = ForwardTestPendingStore.mediaRecord(idB, 3uL, FORWARD_TEST_LOCATORLESS_PHOTO, "native-b")
        val allMethods = CopyOnWriteArrayList<String>()
        val evictB = AtomicBoolean(false)
        val probeCalls = AtomicInteger(0)
        val aLookups = AtomicInteger(0)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                allMethods = allMethods,
                extraRecords = listOf(recordA, recordB),
                onOpenMessageWindow = { id -> if (id == idA) recordA.also { aLookups.incrementAndGet() } else null },
            ) { targets ->
                probeCalls.incrementAndGet()
                val evicted = evictB.get()
                targets.map { localAssetFixture(if (evicted) null else "retained", if (evicted) 0uL else 128uL) }
            }
        val baseWithoutA = conversation.timeline.filterNot { it.record.messageIdHex == idA }
        conversation.timeline = baseWithoutA
        val store = ForwardTestPendingStore.install(conversation)
        ForwardTestPendingStore.attachDestinationChats(conversation, chatsControllers, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val gid = conversation.group.groupIdHex
        val payloads =
            listOf(
                ForwardMessagePayload.Media(gid, idA, "off-window-a", listOf(ForwardAttachmentSource(0, refA))),
                ForwardMessagePayload.Media(
                    gid,
                    idB,
                    "native-b",
                    listOf(ForwardAttachmentSource(0, FORWARD_TEST_LOCATORLESS_PHOTO)),
                ),
            )
        store.save(ForwardTestPendingStore.pendingRequest("restored-freshness", conversation, payloads, "dest-a"))
        composeRule.setContent {
            CompositionLocalProvider(LocalForwardNativeFreshnessIntervalMs provides 120L) {
                RestoredForwardRequestHost(conversation.appState, conversation)
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            aLookups.get() >= 1 && probeCalls.get() >= 1 && isConfirmEnabled()
        }

        evictB.set(true)
        repeat(6) {
            composeRule.runOnIdle {
                conversation.timeline = baseWithoutA.toList()
                Snapshot.sendApplyNotifications()
            }
            composeRule.mainClock.advanceTimeBy(40L)
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { store.current == null }
        assertTrue("unrelated updates must trigger off-window revalidation", aLookups.get() >= 2)
        assertTrue("freshness probe must fire despite faster timeline updates", probeCalls.get() >= 2)
        assertNull("evicted restored request must be retired without tapping Confirm", store.current)
        assertFalse("probing must stay metadata-only", "readAttachmentAsset" in allMethods)
    }

    /** True when the picker's confirm button is currently enabled. */
    private fun isConfirmEnabled(): Boolean =
        runCatching {
            composeRule.onNodeWithTag("forward.confirm").assertIsEnabled()
            true
        }.getOrDefault(false)
}
