package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.ui.test.junit4.ComposeContentTestRule
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * What the places of [composeRule] asked a picture's host for: the app's own downloads in [invited] and those MDK was
 * asked to do in [native].
 */
internal class PictureRequestChecks(
    private val composeRule: ComposeContentTestRule,
    private val invited: InvitedProfileFixture,
    private val native: PictureRequestRuntime,
) {
    /** Every request since the last [startOver]. */
    fun all(): Set<String> = (invited.requests + native.requests).toSet()

    /** Forgets earlier requests and every decoded picture, so whatever is on the screen has to ask again. */
    fun startOver() {
        composeRule.runOnIdle {
            AvatarImageLoader.clear()
            GroupAvatarImageLoader.clear()
            invited.requests.clear()
            native.requests.clear()
        }
    }

    /** Checks that nothing drawn so far asked for a picture. */
    fun assertNone(message: String? = null) {
        settle()
        assertEquals(message, emptySet<String>(), all())
    }

    /** Waits until exactly [requests] were made. */
    fun await(vararg requests: String) {
        settleWhile { all() != requests.toSet() }
        assertEquals(requests.toSet(), all())
    }

    /** Lets [elsewhere] take every download slot, so whatever is drawn next has to wait for its turn. */
    fun takeEverySlot(elsewhere: HeldPictureDownloads) {
        elsewhere.hold()
        settleUntil("the downloads from elsewhere take every slot") { elsewhere.holdEverySlot }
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

    /** Lets picture loads that already started reach their recorder. */
    fun settle() {
        repeat(5) {
            composeRule.waitForIdle()
            Thread.sleep(30L)
        }
        composeRule.waitForIdle()
    }

    private companion object {
        /** Far more than any load takes, also on a machine that runs other things. */
        const val HANGS_AFTER_SECONDS = 20L
    }
}
