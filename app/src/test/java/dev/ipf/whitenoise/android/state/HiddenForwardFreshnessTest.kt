package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.translation.ConversationTranslationSession
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageSelection
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchActionStates
import dev.ipf.whitenoise.android.ui.conversation.ConversationSelectionEffect
import dev.ipf.whitenoise.android.ui.conversation.ConversationTimelineSelectionIndex
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerPage
import dev.ipf.whitenoise.android.ui.conversation.media.rememberMediaViewerForwardActions
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalForwardNativeFreshnessIntervalMs
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardRequestHost
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberMessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * A photo kept only by MDK is checked again every minute, because MDK can drop it at any time. These tests count
 * those reads over one hour of the paused test clock. A shown chat checks every minute. A hidden one checks nothing,
 * and checks once as soon as it is shown again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HiddenForwardFreshnessTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val controllers = mutableListOf<ConversationController>()
    private val chatsControllers = mutableListOf<ChatsController>()
    private val reads = AtomicInteger()
    private val screen = ScreenLifecycle()
    private var lastMinuteAt = 0L

    /** Releases controllers and deletes temporary probe disk caches after each test. */
    @After
    fun tearDown() {
        controllers.forEach { controller ->
            controller.appState.attachChatsController(null)
            controller.onCleared()
            cleanupForwardProbeTempDir(controller)
        }
        chatsControllers.forEach(ChatsController::onCleared)
    }

    /** The Forward button of a photo in the chat. */
    @Test
    fun aHiddenPhotoBubbleReadsNothing() {
        val conversation = nativePhotoChat()
        val photo = conversation.timeline.single { it.record.messageIdHex == FORWARD_TEST_MEDIA_ID }
        val attachments = MessageAttachmentSet(conversation.attachmentsFor(photo), emptyList())
        show {
            rememberMessageBubbleForwardAvailability(
                item = photo,
                editState = null,
                deleted = false,
                invalidated = false,
                persistedFailure = false,
                attachments = attachments,
                controller = conversation,
                appState = conversation.appState,
            )
        }
        assertChecksOnlyWhileShown()
    }

    /** The Forward action of the open photo viewer. */
    @Test
    fun aHiddenPhotoViewerReadsNothing() {
        val conversation = nativePhotoChat()
        val photo = conversation.timeline.single { it.record.messageIdHex == FORWARD_TEST_MEDIA_ID }
        val page =
            MediaViewerPage(
                messageIdHex = FORWARD_TEST_MEDIA_ID,
                attachmentIndex = 0,
                reference = FORWARD_TEST_LOCATORLESS_PHOTO,
                mine = false,
                sender = photo.record.sender,
                recordedAt = photo.record.recordedAt,
                groupIdHex = conversation.group.groupIdHex,
            )
        show { rememberMediaViewerForwardActions(conversation, conversation.appState).eligibility(page) }
        assertChecksOnlyWhileShown()
    }

    /** The Forward action over selected messages. */
    @Test
    fun aHiddenSelectionReadsNothing() {
        val conversation = nativePhotoChat()
        val selectable = projectSelectableMessages(conversation.timeline, conversation, eligibilityNowSeconds = 10uL)
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        selected[FORWARD_TEST_MEDIA_ID] = selectable.getValue(FORWARD_TEST_MEDIA_ID)
        show {
            val scope = rememberCoroutineScope()
            ConversationSelectionEffect(
                controller = conversation,
                translator = remember { ConversationTranslationSession(scope, { awaitCancellation() }, { true }) },
                selectedMessages = selected,
                activeSelectionTimeline =
                    remember { ConversationTimelineSelectionIndex(conversation.timeline, lazyOf(selectable)) },
                eligibilityNowSeconds = 10uL,
                mediaCacheRevisionState = conversation.appState.mediaCacheRevision.collectAsState(),
                batchActionStates = remember { ConversationBatchActionStates() },
            )
        }
        assertChecksOnlyWhileShown()
    }

    /** A forward restored after a restart, waiting for its destination, with a photo that only MDK holds. */
    @Test
    fun aHiddenRestoredForwardReadsNoPhoto() {
        val conversation = nativePhotoChat()
        restoreForward(
            conversation,
            ForwardMessagePayload.Media(
                conversation.group.groupIdHex,
                FORWARD_TEST_MEDIA_ID,
                null,
                listOf(ForwardAttachmentSource(0, FORWARD_TEST_LOCATORLESS_PHOTO)),
            ),
        )
        show { RestoredForwardRequestHost(conversation.appState, conversation) }
        assertChecksOnlyWhileShown()
    }

    /** A restored forward whose original message MDK cannot return yet. */
    @Test
    fun aHiddenRestoredForwardDoesNotLookForItsMessage() {
        showForwardOfAnUnreadableMessage()
        // A failed look is tried again, so one check makes several reads.
        assertChecksOnlyWhileShown(readsPerCheck = 1 + FORWARD_INDETERMINATE_RETRY_LIMIT)
    }

    /** A screen that stops between two tries of one check makes the remaining tries only once it is back. */
    @Test
    fun aForwardHiddenBetweenTriesWaitsForTheScreen() {
        val readsPerCheck = 1 + FORWARD_INDETERMINATE_RETRY_LIMIT
        var hideAfterRead = false
        showForwardOfAnUnreadableMessage {
            if (hideAfterRead) {
                hideAfterRead = false
                screen.move(Lifecycle.State.CREATED)
            }
        }
        assertEquals("the first look", readsPerCheck, readsOfOneCheck(readsPerCheck) {})
        lastMinuteAt = composeRule.mainClock.currentTime

        hideAfterRead = true
        assertEquals("the try that was on screen", 1, readsOfOneCheck(1) { passMinute() })
        val hidden = readsDuring { repeat(HOUR_MINUTES) { passMinute() } }
        assertEquals("no retry starts off screen", 0, hidden)

        val remaining = readsPerCheck - 1
        val returned = readsOfOneCheck(remaining) { screen.move(Lifecycle.State.STARTED) }
        assertEquals("the overdue tries run once on return", remaining, returned)
    }

    /** Shows a restored forward whose message read always fails, running [onRead] during each read. */
    private fun showForwardOfAnUnreadableMessage(onRead: () -> Unit = {}) {
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                onOpenMessageWindow = {
                    reads.incrementAndGet()
                    onRead()
                    throw IOException("busy")
                },
            ) { emptyList() }
        restoreForward(
            conversation,
            ForwardMessagePayload.Media(
                conversation.group.groupIdHex,
                "c9".repeat(32),
                "caption",
                listOf(ForwardAttachmentSource(0, ForwardTestPendingStore.locatorPhoto("https://blossom.example/c9"))),
            ),
        )
        show { RestoredForwardRequestHost(conversation.appState, conversation) }
    }

    /** Counts the reads of an hour on screen, an hour off screen and the return. */
    private fun assertChecksOnlyWhileShown(readsPerCheck: Int = 1) {
        assertEquals("the first look", readsPerCheck, readsOfOneCheck(readsPerCheck) {})
        lastMinuteAt = composeRule.mainClock.currentTime

        val shown = (1..HOUR_MINUTES).sumOf { readsOfOneCheck(readsPerCheck) { passMinute() } }
        assertEquals("an hour on screen", HOUR_MINUTES * readsPerCheck, shown)

        screen.move(Lifecycle.State.CREATED)
        val hidden = readsDuring { repeat(HOUR_MINUTES) { passMinute() } }
        println("reads per hour: shown=$shown hidden=$hidden")
        assertEquals("an hour off screen must read nothing", 0, hidden)

        val returned = readsOfOneCheck(readsPerCheck) { screen.move(Lifecycle.State.STARTED) }
        assertEquals("the check that came due runs once on return", readsPerCheck, returned)
        val again = readsOfOneCheck(readsPerCheck) { passMinute() }
        assertEquals("the checks go on afterwards", readsPerCheck, again)
    }

    /**
     * The number of reads after [action] makes one check due. A check first looks in the app's file cache on another
     * thread, so this waits for its [readsPerCheck] reads before it settles.
     */
    private fun readsOfOneCheck(
        readsPerCheck: Int,
        action: () -> Unit,
    ): Int =
        readsDuring {
            val before = reads.get()
            action()
            composeRule.waitUntil(timeoutMillis = 5_000) {
                settle()
                reads.get() - before >= readsPerCheck
            }
        }

    /** The number of reads that [action] causes. */
    private fun readsDuring(action: () -> Unit): Int {
        val before = reads.get()
        action()
        settle()
        return reads.get() - before
    }

    /** Lets one minute pass, counted from the end of the previous one, and then the reads that came due. */
    private fun passMinute() {
        val clock = composeRule.mainClock
        clock.advanceTimeBy((lastMinuteAt + MINUTE_MS - clock.currentTime).coerceAtLeast(0L))
        lastMinuteAt = clock.currentTime
        settle()
    }

    /** Runs everything due now and the short waits between tries, in far less time than one minute. */
    private fun settle() =
        repeat(SETTLE_STEPS) {
            composeRule.runOnIdle { Snapshot.sendApplyNotifications() }
            ShadowLooper.idleMainLooper()
            composeRule.mainClock.advanceTimeBy(SETTLE_STEP_MS)
        }

    /** Shows [content] on a started screen with the production interval, on the paused clock. */
    private fun show(content: @Composable () -> Unit) {
        composeRule.mainClock.autoAdvance = false
        controllers.forEach { it.appState.readOnTestClock() }
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides screen,
                LocalForwardNativeFreshnessIntervalMs provides MINUTE_MS,
            ) { content() }
        }
    }

    /** Runs MDK reads on the paused clock, so that no other thread decides how many there are. */
    private fun WhiteNoiseAppState.readOnTestClock() =
        WhiteNoiseAppState::class.java
            .getDeclaredField("marmotIoDispatcher")
            .apply { isAccessible = true }
            .set(this, StandardTestDispatcher(composeRule.mainClock.scheduler))

    /** A chat with one photo that has no web address, so that only MDK can supply it. */
    private fun nativePhotoChat(): ConversationController =
        createForwardLocalProbeController(controllers) { targets ->
            reads.incrementAndGet()
            targets.map { localAssetFixture("retained", 128uL) }
        }

    /** Leaves [payload] as the forward that the previous run did not finish. */
    private fun restoreForward(
        conversation: ConversationController,
        payload: ForwardMessagePayload,
    ) {
        val store = ForwardTestPendingStore.install(conversation)
        ForwardTestPendingStore.attachDestinationChats(conversation, chatsControllers, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        store.save(ForwardTestPendingStore.pendingRequest("restored", conversation, listOf(payload), "dest-a"))
    }

    /** The lifecycle of the screen under test, moved by hand. */
    private inner class ScreenLifecycle : LifecycleOwner {
        private val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry

        /** Moves the screen to [state]. */
        fun move(state: Lifecycle.State) = composeRule.runOnUiThread { registry.currentState = state }
    }

    private companion object {
        const val MINUTE_MS = FORWARD_NATIVE_FRESHNESS_INTERVAL_MS
        const val HOUR_MINUTES = 60
        const val SETTLE_STEPS = 8
        const val SETTLE_STEP_MS = 250L
    }
}
