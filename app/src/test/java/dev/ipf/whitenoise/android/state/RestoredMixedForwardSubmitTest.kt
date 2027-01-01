package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalForwardNativeFreshnessIntervalMs
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardRequestHost
import org.junit.After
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
 * Part of the [RestoredForwardSourceCoverageTest] gate (#6383): a restored forward that mixes media and text checks
 * its text sources last at Confirm, so a text source the sender deletes while the media checks run is still caught.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RestoredMixedForwardSubmitTest {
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

    /** A text source deleted while Confirm's media check is running discards the restored forward and sends nothing. */
    @Test
    fun aTextSourceDeletedDuringTheMediaCheckIsCaughtAtConfirm() {
        val mediaId = "d6".repeat(32)
        val textId = "e7".repeat(32)
        val ref = ForwardTestPendingStore.locatorPhoto("https://blossom.example/d6")
        val media = ForwardTestPendingStore.mediaRecord(mediaId, 2uL, ref, "caption")
        val text = timelineRecord(textId, 3uL, plaintext = "words")
        val mediaLookups = AtomicInteger(0)
        val textDeleted = AtomicBoolean(false)
        val mediaCheckPaused = AtomicBoolean(false)
        val releaseMediaCheck = CountDownLatch(1)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(media),
                onOpenMessageWindow = { id ->
                    when (id) {
                        textId -> text.copy(deleted = textDeleted.get())
                        mediaId -> media.also { holdLaterLookups(mediaLookups, mediaCheckPaused, releaseMediaCheck) }
                        else -> null
                    }
                },
            ) { emptyList() }
        conversation.timeline = emptyList()
        val store = ForwardTestPendingStore.install(conversation)
        ForwardTestPendingStore.attachDestinationChats(conversation, chatsControllers, listOf(DESTINATION))
        conversation.appState.accountListLoaded = true
        val group = conversation.group.groupIdHex
        val payloads =
            listOf(
                ForwardMessagePayload.Media(group, mediaId, "caption", listOf(ForwardAttachmentSource(0, ref))),
                ForwardMessagePayload.Text(group, textId, "words"),
            )
        store.save(ForwardTestPendingStore.pendingRequest("restored-mixed", conversation, payloads, DESTINATION))
        composeRule.setContent {
            CompositionLocalProvider(LocalForwardNativeFreshnessIntervalMs provides 60_000L) {
                RestoredForwardRequestHost(conversation.appState, conversation)
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { mediaLookups.get() >= 1 && isConfirmEnabled() }
        composeRule.onNodeWithTag("forward.confirm").performClick()
        try {
            composeRule.waitUntil(timeoutMillis = 5_000) { mediaCheckPaused.get() }
            textDeleted.set(true)
            releaseMediaCheck.countDown()
            composeRule.waitUntil(timeoutMillis = 5_000) { store.current == null }
            assertNull("a deleted text source must not be sent", conversation.appState.forwarding.state.value)
        } finally {
            releaseMediaCheck.countDown()
        }
    }

    /** Lets the first media lookup through and holds every later one, which belong to Confirm, until released. */
    private fun holdLaterLookups(
        lookups: AtomicInteger,
        paused: AtomicBoolean,
        release: CountDownLatch,
    ) {
        if (lookups.incrementAndGet() == 1) return
        paused.set(true)
        assertTrue(release.await(5, TimeUnit.SECONDS))
    }

    /** True when the picker's confirm button is currently enabled. */
    private fun isConfirmEnabled(): Boolean =
        runCatching {
            composeRule.onNodeWithTag("forward.confirm").assertIsEnabled()
            true
        }.getOrDefault(false)

    private companion object {
        const val DESTINATION = "dest-a"
    }
}
