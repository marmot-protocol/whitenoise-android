package dev.ipf.whitenoise.android.ui.devices

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/** What a device shows once another device unlinked it, and the hint a newly linked device shows for its chats. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h900dp-mdpi")
class UnlinkedAccountTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** The prompt explains the removal and its one action asks for it once. */
    @Test fun thePromptRemovesTheAccount() {
        var removals = 0
        compose.setContent { WhiteNoiseTheme { UnlinkedAccountPrompt(onRemove = { removals++ }) } }
        compose.onNodeWithText(context.getString(R.string.device_unlinked_title)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.unlinked_account_remove_detail)).assertIsDisplayed()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_REMOVE_TAG).performClick()
        compose.runOnIdle { assertEquals(1, removals) }
    }

    /** Back neither removes the account nor closes the prompt, so its chats never come back into view. */
    @Test fun backLeavesThePromptUp() {
        var removals = 0
        compose.setContent { WhiteNoiseTheme { UnlinkedAccountPrompt(onRemove = { removals++ }) } }
        Espresso.pressBack()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_PROMPT_TAG).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, removals) }
    }

    /** Until a removal has failed the prompt offers no way to close it. */
    @Test fun thePromptCannotBeClosedBeforeARemovalFailed() {
        compose.setContent { WhiteNoiseTheme { UnlinkedAccountPrompt(onRemove = {}) } }
        compose.onNodeWithTag(UNLINKED_ACCOUNT_CLOSE_TAG).assertDoesNotExist()
    }

    /** After a failed removal the prompt can be closed, so the device is not stuck behind it. */
    @Test fun aFailedRemovalLetsThePromptBeClosed() {
        var closes = 0
        compose.setContent { WhiteNoiseTheme { UnlinkedAccountPrompt(onRemove = {}, onClose = { closes++ }) } }
        compose.onNodeWithTag(UNLINKED_ACCOUNT_CLOSE_TAG).performClick()
        compose.runOnIdle { assertEquals(1, closes) }
    }

    /** A removal that left the account here offers Close, even though the account left view while it ran. */
    @Test fun closeIsOfferedAfterARemovalThatLeftTheAccountHere() {
        var label by mutableStateOf<String?>("a")
        var hidden by mutableStateOf(false)
        compose.setContent { WhiteNoiseTheme { UnlinkedAccountPromptGate(label, hidden) { hidden = true } } }
        compose.onNodeWithTag(UNLINKED_ACCOUNT_CLOSE_TAG).assertDoesNotExist()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_REMOVE_TAG).performClick()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_PROMPT_TAG).assertDoesNotExist()
        label = null
        compose.waitForIdle()
        label = "a"
        hidden = false
        compose.onNodeWithTag(UNLINKED_ACCOUNT_CLOSE_TAG).performClick()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_PROMPT_TAG).assertDoesNotExist()
    }

    /** Another unlinked account coming into view starts with no attempt, so it offers no Close. */
    @Test fun anotherAccountStartsWithoutClose() {
        var label by mutableStateOf<String?>("a")
        compose.setContent { WhiteNoiseTheme { UnlinkedAccountPromptGate(label, hidden = false) {} } }
        compose.onNodeWithTag(UNLINKED_ACCOUNT_REMOVE_TAG).performClick()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_CLOSE_TAG).assertExists()
        label = "b"
        compose.onNodeWithTag(UNLINKED_ACCOUNT_CLOSE_TAG).assertDoesNotExist()
    }

    /** Two consecutive failed removals that never hide the host keep both Remove and Close available. */
    @Test fun twoFailedRemovalsKeepRemoveAndCloseAvailable() {
        var removals = 0
        compose.setContent {
            WhiteNoiseTheme {
                UnlinkedAccountPromptGate("a", hidden = false) { removals++ }
            }
        }
        compose.onNodeWithTag(UNLINKED_ACCOUNT_REMOVE_TAG).performClick()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_PROMPT_TAG).assertIsDisplayed()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_REMOVE_TAG).assertIsDisplayed()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_CLOSE_TAG).assertIsDisplayed()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_REMOVE_TAG).performClick()
        compose.runOnIdle { assertEquals(2, removals) }
        compose.onNodeWithTag(UNLINKED_ACCOUNT_PROMPT_TAG).assertIsDisplayed()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_REMOVE_TAG).assertIsDisplayed()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_CLOSE_TAG).assertIsDisplayed()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_CLOSE_TAG).performClick()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_PROMPT_TAG).assertDoesNotExist()
    }

    /** A retained Remove click delivered after Close and before recomposition never dispatches a wipe. */
    @Test fun retainedRemoveAfterCloseBeforeRecompositionDoesNotWipe() {
        var removals = 0
        var closes = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            WhiteNoiseTheme {
                UnlinkedAccountPrompt(
                    onRemove = { removals++ },
                    onClose = { closes++ },
                )
            }
        }
        compose.mainClock.advanceTimeByFrame()
        val retainedRemoveAction =
            compose.onNodeWithTag(UNLINKED_ACCOUNT_REMOVE_TAG).fetchSemanticsNode().config[SemanticsActions.OnClick]
        val closeAction =
            compose.onNodeWithTag(UNLINKED_ACCOUNT_CLOSE_TAG).fetchSemanticsNode().config[SemanticsActions.OnClick]
        compose.runOnUiThread {
            closeAction.action?.invoke()
            retainedRemoveAction.action?.invoke()
        }
        assertEquals(1, closes)
        assertEquals(0, removals)
    }

    /** A queued Close delivered during a retry wipe must not suppress the prompt if the wipe fails. */
    @Test fun queuedCloseDuringRetryWipeDoesNotSuppressPromptAfterFailure() {
        val listAttempts = AtomicInteger(0)
        val retryStarted = CountDownLatch(1)
        val releaseRetry = CountDownLatch(1)
        val appState = failingRetryAppState(listAttempts, retryStarted, releaseRetry)

        compose.setContent { WhiteNoiseTheme { UnlinkedAccountPromptHost(appState = appState, blocked = false) } }
        compose.onNodeWithTag(UNLINKED_ACCOUNT_REMOVE_TAG).performClick()
        awaitMain { listAttempts.get() == 1 && !appState.wipeInProgress }
        compose.waitForIdle()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_REMOVE_TAG).assertIsDisplayed()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_CLOSE_TAG).assertIsDisplayed()

        compose.mainClock.autoAdvance = false
        val removeAction =
            compose.onNodeWithTag(UNLINKED_ACCOUNT_REMOVE_TAG).fetchSemanticsNode().config[SemanticsActions.OnClick]
        val closeAction =
            compose.onNodeWithTag(UNLINKED_ACCOUNT_CLOSE_TAG).fetchSemanticsNode().config[SemanticsActions.OnClick]
        compose.runOnUiThread {
            removeAction.action?.invoke()
            closeAction.action?.invoke()
        }
        assertTrue(appState.wipeInProgress)
        awaitMain { retryStarted.count == 0L }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_PROMPT_TAG).assertDoesNotExist()

        releaseRetry.countDown()
        awaitMain { !appState.wipeInProgress }
        compose.waitForIdle()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_PROMPT_TAG).assertIsDisplayed()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_REMOVE_TAG).assertIsDisplayed()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_CLOSE_TAG).assertIsDisplayed()
    }

    /** Builds an app state with one active unlinked account whose first removal fails and second waits on latches. */
    private fun failingRetryAppState(
        listAttempts: AtomicInteger,
        retryStarted: CountDownLatch,
        releaseRetry: CountDownLatch,
    ): WhiteNoiseAppState {
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, arguments ->
                when (method.name) {
                    "listAccounts" -> {
                        if (listAttempts.incrementAndGet() > 1) {
                            retryStarted.countDown()
                            releaseRetry.await(10, TimeUnit.SECONDS)
                        }
                        error("removal failed")
                    }
                    "toString" -> "UnlinkedPromptRetryFake"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === arguments?.firstOrNull()
                    else -> {
                        val failure = UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
                        val continuation = arguments?.lastOrNull() as? Continuation<Any?> ?: throw failure
                        continuation.resumeWithException(failure)
                        COROUTINE_SUSPENDED
                    }
                }
            } as MarmotInterface
        val unlinked =
            AccountSummaryFfi(
                label = "unlinked",
                accountIdHex = "00000001",
                localSigning = true,
                externalSigning = false,
                signedOut = true,
                running = false,
                unlinked = true,
            )
        val app = context.applicationContext as Application
        return WhiteNoiseAppState(
            context = app,
            draftStore = DraftStore.forContext(app),
            accountIdHexResolver = { null },
            accounts = listOf(unlinked),
            activeAccountRef = unlinked.label,
        ).also { state ->
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, AppMarmotRuntime(rootPath = "test", marmot = marmot))
        }
    }

    /** Pumps the main looper until [done] returns true or times out. */
    private fun awaitMain(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.nanoTime() < deadline) { "timed out waiting for main looper condition" }
            Thread.sleep(2)
        }
    }

    /** Closing one account's prompt does not hide it after another account, linked or not, was in view. */
    @Test fun aClosedPromptReturnsAfterAnotherAccountWasInView() {
        var inView by mutableStateOf<String?>("a")
        compose.setContent {
            WhiteNoiseTheme { UnlinkedAccountPromptGate(inView.takeIf { it == "a" }, hidden = false, inView) {} }
        }
        compose.onNodeWithTag(UNLINKED_ACCOUNT_REMOVE_TAG).performClick()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_CLOSE_TAG).performClick()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_PROMPT_TAG).assertDoesNotExist()
        inView = "b"
        compose.waitForIdle()
        inView = "a"
        compose.onNodeWithTag(UNLINKED_ACCOUNT_PROMPT_TAG).assertIsDisplayed()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_CLOSE_TAG).assertDoesNotExist()
    }

    /** A removal takes the account out of view for a moment, which forgets neither the attempt nor a close. */
    @Test fun theGapARemovalLeavesKeepsAClosedPromptClosed() {
        var inView by mutableStateOf<String?>("a")
        compose.setContent {
            WhiteNoiseTheme { UnlinkedAccountPromptGate(inView.takeIf { it == "a" }, hidden = false, inView) {} }
        }
        compose.onNodeWithTag(UNLINKED_ACCOUNT_REMOVE_TAG).performClick()
        compose.onNodeWithTag(UNLINKED_ACCOUNT_CLOSE_TAG).performClick()
        inView = null
        compose.waitForIdle()
        inView = "a"
        compose.onNodeWithTag(UNLINKED_ACCOUNT_PROMPT_TAG).assertDoesNotExist()
    }

    /** Only a profile saved as unlinked asks to be removed when picked. */
    @Test fun onlyAnUnlinkedProfileAsksToBeRemoved() {
        assertTrue(asksToRemoveUnlinkedProfile("old", unlinked = listOf("old")))
        assertFalse(asksToRemoveUnlinkedProfile("main", unlinked = listOf("old")))
        assertFalse(asksToRemoveUnlinkedProfile("main", unlinked = emptyList()))
    }

    /** The removal question says what is deleted, removes on confirmation and changes nothing on Cancel. */
    @Test fun theRemovalQuestionRemovesOnlyOnConfirmation() {
        var removals = 0
        var cancels = 0
        val open = mutableStateOf(true)
        compose.setUiOtherContent {
            if (open.value) UnlinkedProfileRemovalDialog(onRemove = { removals++ }, onCancel = { cancels++ })
        }
        compose.onNodeWithText(context.getString(R.string.unlinked_account_remove_detail)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        compose.runOnIdle { assertEquals(0 to 1, removals to cancels) }
        // Cancel closes the dialog, so the question is asked again before confirming.
        compose.runOnIdle { open.value = false }
        compose.runOnIdle { open.value = true }
        compose.onNodeWithTag(UNLINKED_PROFILE_REMOVAL_CONFIRM_TAG).performClick()
        compose.runOnIdle { assertEquals(1, removals) }
    }

    /** A pick is remembered until it is closed, so the question can be asked after its sheet has gone. */
    @Test fun aPickedProfileIsRememberedUntilClosed() {
        UnlinkedProfileRemoval.ask("old")
        assertEquals("old", UnlinkedProfileRemoval.askedFor)
        UnlinkedProfileRemoval.close()
        assertEquals(null, UnlinkedProfileRemoval.askedFor)
    }
}
