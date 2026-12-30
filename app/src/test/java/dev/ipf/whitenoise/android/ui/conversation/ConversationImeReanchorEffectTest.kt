package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What an opened keyboard does with the reading position once the accepted send it waited for has ended: it restores
 * the position after a failed return, and writes nothing over a jump, drag or foreground restore that took over.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationImeReanchorEffectTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val writes = mutableListOf<Int>()
    private val coordinator =
        ConversationScrollCoordinator(
            writer =
                object : ConversationScrollWriter {
                    override val firstVisibleItemIndex = 0

                    override suspend fun scrollToItem(
                        index: Int,
                        scrollOffset: Int,
                    ) {
                        writes += index
                    }

                    override suspend fun animateScrollToItem(
                        index: Int,
                        scrollOffset: Int,
                    ) = scrollToItem(index, scrollOffset)
                },
            initialMode = ConversationScrollMode.ReadingHistory("message-$READING", 0),
        )
    private val bookmark = mutableStateOf<ConversationScrollBookmark?>(null)
    private val imeIsOpen = mutableStateOf(false)
    private val sendReturn = CompletableDeferred<Boolean>()
    private lateinit var controller: ConversationController
    private lateinit var scope: CoroutineScope

    /** Shows the effect for a reader in the history, starts a send, and opens the keyboard while it returns. */
    @Before
    fun openTheKeyboardDuringASend() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        controller =
            ConversationController(
                appState = UiOtherFixtures.appState(context, activeAccountRef = null),
                initialGroup = UiOtherFixtures.groupRecord("04".repeat(32), "03".repeat(32)),
            )
        composeRule.setContent {
            scope = rememberCoroutineScope()
            ConversationImeReanchorEffect(
                controller = controller,
                scrollCoordinator = coordinator,
                imeIsOpen = imeIsOpen.value,
                initialTimelineAnchored = true,
                imeTransitionBookmark = bookmark,
                suppressNextImeOpenReanchor = AtomicBoolean(false),
                currentScrollAnchor = { anchor(READING) },
                resolveScrollAnchorIndex = { it.listIndex },
                currentTailIndex = { 0 },
            )
        }
        composeRule.runOnIdle {
            bookmark.value = coordinator.bookmark(anchor(READING))
            scope.launch {
                coordinator.programmaticJump(
                    targetMessageId = null,
                    reason = ConversationScrollReason.Send,
                    resultingMode = ConversationScrollMode.FollowingTail,
                ) {
                    if (!sendReturn.await()) throw CancellationException("The newest messages were refused")
                    scrollToTail(0)
                }
            }
        }
        composeRule.runOnIdle { imeIsOpen.value = true }
        composeRule.waitForIdle()
        assertTrue("the keyboard must wait for the send: $writes", writes.isEmpty())
    }

    /** Releases the controller. */
    @After
    fun tearDown() = controller.onCleared()

    /** A send whose return was refused leaves the reading position, which the keyboard then restores. */
    @Test
    fun aRefusedSendRestoresTheReadingPosition() {
        sendReturn.complete(false)
        composeRule.waitForIdle()
        assertEquals(listOf(READING), writes)
    }

    /** A send that reached the newest messages stays there. */
    @Test
    fun aFinishedSendStaysAtTheNewestMessages() {
        sendReturn.complete(true)
        composeRule.waitForIdle()
        assertEquals(listOf(0), writes)
    }

    /** A jump to another message that replaces the send reaches its target. */
    @Test
    fun aJumpThatReplacesTheSendReachesItsTarget() {
        val loaded = CompletableDeferred<Unit>()
        var reached = false
        composeRule.runOnIdle {
            scope.launch {
                reached =
                    coordinator.programmaticJump("message-$TARGET", ConversationScrollReason.Reply) {
                        loaded.await()
                        scrollToItem(TARGET)
                    }
            }
        }
        composeRule.waitForIdle()
        loaded.complete(Unit)
        composeRule.waitForIdle()
        assertEquals(listOf(TARGET), writes)
        assertTrue("the jump must finish", reached)
    }

    /** A drag that ends the send is not moved, even when the keyboard kept no position from before it. */
    @Test
    fun aDragThatEndsTheSendIsNotMoved() {
        composeRule.runOnIdle {
            bookmark.value = null
            coordinator.onUserGestureStarted(anchor(TARGET))
        }
        composeRule.waitForIdle()
        assertTrue("nothing may scroll under the finger: $writes", writes.isEmpty())
    }

    /** Leaving the app ends the send. The foreground restore that begins then keeps the reading position. */
    @Test
    fun leavingTheAppDuringTheSendLeavesThePositionToTheForegroundRestore() {
        composeRule.runOnIdle {
            coordinator.beginForegroundRestore(
                ConversationForegroundSnapshot(
                    scrollBookmark = coordinator.bookmark(anchor(READING)),
                    geometry = ConversationForegroundGeometry(800, imeBottomPx = 300, bottomChromeHeightPx = 60),
                ),
            )
        }
        composeRule.waitForIdle()
        assertTrue("the keyboard may not scroll: $writes", writes.isEmpty())
        assertTrue("the foreground restore must go on", coordinator.foregroundRestorePending)
    }

    /** The scroll anchor at the message numbered [index]. */
    private fun anchor(index: Int) = ConversationScrollAnchor(index, 0, "item-$index", "message-$index")

    private companion object {
        const val READING = 5
        const val TARGET = 30
    }
}
