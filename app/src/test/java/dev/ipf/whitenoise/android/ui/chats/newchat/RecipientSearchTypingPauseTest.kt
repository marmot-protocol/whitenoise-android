package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.UserDirectorySearchResultFfi
import dev.ipf.whitenoise.android.state.replaceActiveAccountForTest
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

/** People search reads this device sooner while its reads are quick, and still never asks the network by itself. */
@RunWith(RobolectricTestRunner::class)
class RecipientSearchTypingPauseTest {
    @get:Rule val composeRule = createComposeRule()

    private val clock = TestTimeSource()
    private val source = RecordingRecipientSearchSource()
    private val state =
        emptyAppState(
            accounts = listOf(testAccount("first", "a".repeat(64)), testAccount("second", "c".repeat(64))),
            activeAccountRef = "first",
        )
    private var query by mutableStateOf("")
    private var open by mutableStateOf(true)
    private var shown = RecipientUserSearchState()

    /** The first letter reads at once, the next one before the longest pause, and only on this device. */
    @Test fun quickReadsShortenTheWaitOnThisDeviceOnly() {
        show()
        type("a")
        awaitResult("a")
        type("al")
        assertEquals("the letter waits first", listOf("a"), source.deviceQueries)
        advance(SOONER_MILLIS)
        awaitResult("a", "al")
        advance(USER_SEARCH_LONGEST_PAUSE_MILLIS * 2)
        assertEquals(emptyList<String>(), source.external)
    }

    /** A read that cannot be stopped is never overlapped; afterwards only the last text is read, still only here. */
    @Test fun aSlowReadIsNeverOverlapped() {
        val release = CompletableDeferred<Unit>()
        val slow =
            object : RecipientSearchSource by source {
                /** Reads like the native call: it ends only when it is done, even after a newer letter. */
                override suspend fun searchDevice(
                    accountIdHex: String,
                    query: String,
                ): List<UserDirectorySearchResultFfi> {
                    val rows = source.searchDevice(accountIdHex, query)
                    withContext(NonCancellable) { release.await() }
                    return rows
                }
            }
        show(slow)
        type("a")
        awaitUntil { source.deviceQueries == listOf("a") }
        for (text in listOf("al", "ali")) {
            type(text)
            advance(USER_SEARCH_LONGEST_PAUSE_MILLIS * 2)
        }
        assertEquals(listOf("a"), source.deviceQueries)
        release.complete(Unit)
        // The queued letter waits again, by the time of the read that has just ended.
        advance(USER_SEARCH_LONGEST_PAUSE_MILLIS)
        awaitResult("a", "ali")
        assertEquals(emptyList<String>(), source.external)
    }

    /** Leaving the screen while a letter waits drops its read. */
    @Test fun leavingDropsAWaitingRead() {
        show()
        type("a")
        awaitResult("a")
        typeAndHoldTime("al")
        composeRule.runOnIdle { open = false }
        composeRule.waitForIdle()
        advance(USER_SEARCH_LONGEST_PAUSE_MILLIS * 2)
        assertEquals(listOf("a"), source.deviceQueries)
    }

    /** Another account starts afresh: the letter waiting for the previous account is never read there. */
    @Test fun switchingAccountsDropsAWaitingRead() {
        show()
        type("a")
        awaitResult("a")
        typeAndHoldTime("al")
        composeRule.runOnIdle {
            query = ""
            state.replaceActiveAccountForTest("second")
        }
        composeRule.waitForIdle()
        advance(USER_SEARCH_LONGEST_PAUSE_MILLIS * 2)
        assertEquals(listOf("a"), source.deviceQueries)
    }

    /** Shows the search state of the typed text until the screen is left. */
    private fun show(searches: RecipientSearchSource = source) {
        composeRule.setContent {
            CompositionLocalProvider(LocalRecipientSearchSource provides searches) {
                if (open) {
                    val result = rememberRecipientUserSearchState(query, state, clock = clock).value
                    SideEffect { shown = result }
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** Replaces the typed text without letting time pass. */
    private fun type(text: String) {
        composeRule.runOnIdle { query = text }
        composeRule.waitForIdle()
    }

    /** Types [text] and shows it, then lets time pass only on request, so its read is still waiting. */
    private fun typeAndHoldTime(text: String) {
        composeRule.mainClock.autoAdvance = false
        type(text)
        advance(FRAMES_MILLIS)
    }

    /** Lets [millis] of typing time pass. */
    private fun advance(millis: Long) {
        clock += millis.milliseconds
        composeRule.mainClock.advanceTimeBy(millis)
        composeRule.waitForIdle()
    }

    /** Waits in real time, with typing time standing still, until exactly [queries] were read and answered. */
    private fun awaitResult(vararg queries: String) {
        awaitUntil { !shown.isSearching && source.deviceQueries == queries.toList() }
    }

    /** Waits in real time until [reached]. */
    private fun awaitUntil(reached: () -> Boolean) {
        val deadline = System.nanoTime() + TIMEOUT_NANOS
        while (!reached()) {
            assertTrue("read ${source.deviceQueries}", System.nanoTime() < deadline)
            Thread.sleep(POLL_MILLIS)
            composeRule.waitForIdle()
        }
    }

    private companion object {
        const val TIMEOUT_NANOS = 10_000_000_000L
        const val POLL_MILLIS = 5L
        const val FRAMES_MILLIS = 32L

        // Leaves room for a slow test machine, whose real read time decides the pause.
        const val SOONER_MILLIS = USER_SEARCH_LONGEST_PAUSE_MILLIS - 40L
    }
}
