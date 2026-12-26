package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.ui.test.junit4.ComposeContentTestRule
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * What the places of [composeRule] asked a picture's host for: the app's own downloads in [invited] and those MDK was
 * asked to do in [native]. Every answer waits until nothing in the background can still make a request, except for the
 * pictures that wait while [elsewhere] holds the download slots.
 */
internal class PictureRequestChecks(
    private val composeRule: ComposeContentTestRule,
    private val invited: InvitedProfileFixture,
    private val native: PictureRequestRuntime? = null,
    private val elsewhere: HeldPictureDownloads? = null,
) {
    /** Every request since the last [startOver]. */
    fun all(): Set<String> = (invited.requests + native?.requests.orEmpty()).toSet()

    /**
     * Forgets earlier requests and every decoded picture, so whatever is on the screen has to ask again. A [change] to
     * what may be requested runs at the same moment. Before it, the screen would ask under the old rule, and after it,
     * a request that the change sets off too early would be forgotten.
     */
    fun startOver(change: () -> Unit = {}) {
        settle()
        composeRule.runOnIdle {
            AvatarImageLoader.clear()
            GroupAvatarImageLoader.clear()
            invited.requests.clear()
            native?.requests?.clear()
            change()
        }
    }

    /** Checks that nothing drawn so far asked for a picture. */
    fun assertNone(message: String? = null) {
        settle()
        assertEquals(message, emptySet<String>(), all())
    }

    /** Waits until exactly [requests] were made. */
    fun await(vararg requests: String) {
        settle()
        settleWhile { !all().containsAll(requests.toSet()) }
        assertEquals(requests.toSet(), all())
    }

    /** Lets downloads from elsewhere take every slot, so whatever is drawn next has to wait for its turn. */
    fun takeEverySlot() {
        val downloads = checkNotNull(elsewhere)
        downloads.hold()
        settleUntil("the downloads from elsewhere take every slot") { downloads.holdEverySlot }
    }

    /** Ends the downloads from elsewhere and waits until every picture behind them had its turn. */
    fun giveBackEverySlot() {
        checkNotNull(elsewhere).release()
        settle()
    }

    /** Lets loads go on until [condition] holds, which [expectation] describes. */
    fun settleUntil(
        expectation: String,
        condition: () -> Boolean,
    ) {
        settleWhile { !condition() }
        assertTrue(expectation, condition())
    }

    /** Lets loads go on while [unfinished], and gives up on a run that hangs. */
    private fun settleWhile(unfinished: () -> Boolean) {
        val deadline = System.nanoTime() + HANGS_AFTER_SECONDS * 1_000_000_000L
        while (unfinished() && System.nanoTime() < deadline) settle()
    }

    /**
     * Waits until every request that what is on the screen can lead to was made or turned down. Threads that compute
     * what a list shows belong to nobody who could be asked, so they get a moment first.
     */
    fun settle() {
        repeat(5) {
            composeRule.waitForIdle()
            Thread.sleep(30L)
        }
        awaitWorkers()
    }

    /** Waits until no picture worker is busy, also after the screen has seen what the last one brought. */
    private fun awaitWorkers() {
        val deadline = System.nanoTime() + HANGS_AFTER_SECONDS * 1_000_000_000L
        var idle = 0
        while (idle < 2) {
            composeRule.waitForIdle()
            if (invited.workers.busy(slotsHeld = elsewhere?.holding == true)) {
                check(System.nanoTime() < deadline) { "a picture is still on its way" }
                idle = 0
                Thread.sleep(5L)
            } else {
                idle++
            }
        }
    }

    private companion object {
        /** Far more than any load takes, also on a machine that runs other things. */
        const val HANGS_AFTER_SECONDS = 20L
    }
}
