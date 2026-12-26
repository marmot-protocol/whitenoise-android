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
        repeat(20) { if (all() != requests.toSet()) settle() }
        assertEquals(requests.toSet(), all())
    }

    /** Lets loads go on until [condition] holds, which [expectation] describes. */
    fun settleUntil(
        expectation: String,
        condition: () -> Boolean,
    ) {
        repeat(20) { if (!condition()) settle() }
        assertTrue(expectation, condition())
    }

    /** Lets picture loads that already started reach their recorder. */
    fun settle() {
        repeat(5) {
            composeRule.waitForIdle()
            Thread.sleep(30L)
        }
        composeRule.waitForIdle()
    }
}
