package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.marmotkit.GroupPendingCommitStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupPendingCommitWatch
import dev.ipf.whitenoise.android.state.PendingCommitRead
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.groupPendingCommitRevision
import dev.ipf.whitenoise.android.state.pendingCommitFixture
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercises the mounted notice host's revision, lifecycle, owner and accessibility contracts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class GroupPendingCommitNoticeHostTest {
    @get:Rule val composeRule = createComposeRule()
    private val screen = TestScreen()
    private var revision by mutableStateOf(0)
    private var owned by mutableStateOf(true)
    private var activeWatch by mutableStateOf<GroupPendingCommitWatch?>(null)

    /** Native answers enter, change and retire the notice through the real revision observer. */
    @Test
    fun revisionsRenderAbsentSendingStuckAndAbsent() {
        var answer: PendingCommitRead = PendingCommitRead.Known(null)
        var reads = 0
        render(
            GroupPendingCommitWatch(
                read = {
                    reads++
                    answer
                },
                owns = { owned },
            ),
        )
        composeRule.onNodeWithTag(GROUP_PENDING_COMMIT_TAG).assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(1, reads)
            answer = PendingCommitRead.Known(pendingCommitFixture())
            revision++
        }
        assertNotice(stuck = false)
        composeRule.runOnIdle {
            assertEquals(2, reads)
            answer = PendingCommitRead.Known(pendingCommitFixture(GroupPendingCommitStateFfi.STUCK))
            revision++
        }
        assertNotice(stuck = true)
        composeRule.runOnIdle {
            assertEquals(3, reads)
            answer = PendingCommitRead.Known(null)
            revision++
        }
        composeRule.onNodeWithTag(GROUP_PENDING_COMMIT_TAG).assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(4, reads) }
    }

    /** Both states expose title and explanation as one polite live region with no action. */
    @Test
    fun noticeMergesTitleAndBodyIntoOnePoliteAnnouncement() {
        var state = GroupPendingCommitStateFfi.SENDING
        render(
            GroupPendingCommitWatch(
                read = { PendingCommitRead.Known(pendingCommitFixture(state)) },
                owns = { owned },
            ),
        )
        assertMergedAnnouncement(stuck = false)
        composeRule.runOnIdle {
            state = GroupPendingCommitStateFfi.STUCK
            revision++
        }
        assertMergedAnnouncement(stuck = true)
    }

    /** Losing the current account/chat owner removes the callout and retires its cached answer. */
    @Test
    fun ownershipLossClearsTheVisibleNotice() {
        val watch =
            GroupPendingCommitWatch(
                read = { PendingCommitRead.Known(pendingCommitFixture()) },
                owns = { owned },
            )
        render(watch)
        assertNotice(stuck = false)
        composeRule.runOnIdle { owned = false }
        composeRule.onNodeWithTag(GROUP_PENDING_COMMIT_TAG).assertDoesNotExist()
        composeRule.runOnIdle { assertNull(watch.pending) }
    }

    /** A cancellation-resistant old read cannot publish into the screen after switching owners. */
    @Test
    fun lateReadFromPreviousOwnerCannotReplaceCurrentNotice() {
        val completion = CompletableDeferred<PendingCommitRead>()
        var oldOwner = true
        var started = false
        var finished = false
        val previous =
            GroupPendingCommitWatch(
                read = {
                    started = true
                    withContext(NonCancellable) {
                        completion.await().also { finished = true }
                    }
                },
                owns = { oldOwner },
            )
        render(previous)
        try {
            composeRule.runOnIdle { assertTrue(started) }
            composeRule.runOnIdle {
                oldOwner = false
                activeWatch =
                    GroupPendingCommitWatch(
                        read = {
                            PendingCommitRead.Known(
                                pendingCommitFixture(GroupPendingCommitStateFfi.STUCK, groupId = "ef"),
                            )
                        },
                        owns = { true },
                    )
            }
            assertNotice(stuck = true)
            composeRule.runOnIdle { completion.complete(PendingCommitRead.Known(pendingCommitFixture())) }
            composeRule.waitForIdle()
            assertNotice(stuck = true)
            composeRule.runOnIdle {
                assertTrue(finished)
                assertNull(previous.pending)
            }
        } finally {
            completion.complete(PendingCommitRead.Known(null))
        }
    }

    /** STOP cancels reads, stopped revisions coalesce, and each START takes only one fresh baseline. */
    @Test
    fun stoppedRevisionsProduceOneReadOnRestart() {
        var reads = 0
        var answer = PendingCommitRead.Known(pendingCommitFixture())
        render(
            GroupPendingCommitWatch(
                read = {
                    reads++
                    answer
                },
                owns = { owned },
            ),
        )
        assertNotice(stuck = false)
        composeRule.runOnIdle {
            assertEquals(1, reads)
            screen.lifecycle.currentState = Lifecycle.State.CREATED
            answer = PendingCommitRead.Known(null)
            revision++
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { revision++ }
        composeRule.mainClock.advanceTimeBy(60_000L)
        composeRule.runOnIdle {
            assertEquals(1, reads)
            screen.lifecycle.currentState = Lifecycle.State.STARTED
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(GROUP_PENDING_COMMIT_TAG).assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(2, reads)
            screen.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals(2, reads)
            revision++
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertEquals(3, reads) }
    }

    /** A screen first composed below STARTED does not read until its first visible entry. */
    @Test
    fun initiallyStoppedScreenReadsOnceWhenStarted() {
        var reads = 0
        screen.lifecycle.currentState = Lifecycle.State.CREATED
        render(
            GroupPendingCommitWatch(
                read = {
                    reads++
                    PendingCommitRead.Known(null)
                },
                owns = { owned },
            ),
        )
        composeRule.runOnIdle {
            assertEquals(0, reads)
            revision++
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { screen.lifecycle.currentState = Lifecycle.State.STARTED }
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertEquals(1, reads) }
    }

    /**
     * A local change that starts and settles before the next frame leaves the in-flight flag unchanged, yet the
     * STARTED host still reads once more through the controller's real revision and shows Sending.
     */
    @Test
    fun mutationSettlingWithinOneFrameStillWakesTheRead() {
        val controller =
            ConversationController(
                appState =
                    WhiteNoiseAppState(
                        context = RuntimeEnvironment.getApplication(),
                        draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                        accountIdHexResolver = { ConversationTimelineTestIds.ACCOUNT_ID },
                        accounts = emptyList(),
                        activeAccountRef = ConversationTimelineTestIds.ACCOUNT_REF,
                    ),
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                accountRefOverride = ConversationTimelineTestIds.ACCOUNT_REF,
            )
        var answer: PendingCommitRead = PendingCommitRead.Known(null)
        var reads = 0
        val watch =
            GroupPendingCommitWatch(
                read = {
                    reads++
                    answer
                },
                owns = { owned },
            )
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    CompositionLocalProvider(LocalLifecycleOwner provides screen) {
                        GroupPendingCommitNoticeHost(watch, controller.groupPendingCommitRevision(), owned)
                    }
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag(GROUP_PENDING_COMMIT_TAG).assertDoesNotExist()
            composeRule.runOnIdle {
                assertEquals(1, reads)
                // Start and finish inside one main-thread turn, so no frame observes the in-flight flag.
                runBlocking {
                    controller.mutationPresentation.runIfIdle(Unit) {
                        answer = PendingCommitRead.Known(pendingCommitFixture())
                    }
                }
                assertFalse(controller.mutationInFlight)
            }
            assertNotice(stuck = false)
            composeRule.runOnIdle { assertEquals(2, reads) }
        } finally {
            controller.onCleared()
        }
    }

    /** Keeps one actual host composed while tests change its lifecycle, revision or watcher. */
    private fun render(watch: GroupPendingCommitWatch) {
        activeWatch = watch
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalLifecycleOwner provides screen) {
                    GroupPendingCommitNoticeHost(checkNotNull(activeWatch), revision, owned)
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** Checks the full visible native-state explanation, using the shipped English resources. */
    private fun assertNotice(stuck: Boolean) {
        val context = RuntimeEnvironment.getApplication()
        val title =
            if (stuck) R.string.group_pending_commit_stuck_title else R.string.group_pending_commit_sending_title
        val body = if (stuck) R.string.group_pending_commit_stuck_body else R.string.group_pending_commit_sending_body
        composeRule
            .onNodeWithTag(GROUP_PENDING_COMMIT_TAG)
            .assertIsDisplayed()
            .assertTextEquals(context.getString(title), context.getString(body))
    }

    /** Verifies there is one merged announcement and no hidden click affordance. */
    private fun assertMergedAnnouncement(stuck: Boolean) {
        assertNotice(stuck)
        val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        composeRule.onAllNodes(polite, useUnmergedTree = true).assertCountEquals(1)
        val node = composeRule.onNodeWithTag(GROUP_PENDING_COMMIT_TAG)
        node.assert(polite).assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
        assertTrue(node.fetchSemanticsNode().config.isMergingSemanticsOfDescendants)
        assertTrue(node.fetchSemanticsNode().children.isEmpty())
    }

    /** Gives the host real lifecycle events without recreating the composition. */
    private class TestScreen : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }
}
