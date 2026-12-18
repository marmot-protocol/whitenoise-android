package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.appModuleSource
import org.junit.Assert.assertTrue
import org.junit.Test

/** The conversation's Add member draft must outlive App Lock so a failed invitation can still be retried. */
class AddMemberDraftLifetimeTest {
    /**
     * The lock return drops every saveable holder created below it. A draft created there would come back empty
     * after unlocking, losing the recipients and Admin choices of an invitation that fails while the app is locked.
     */
    @Test
    fun draftIsHeldAboveTheAppLockReturn() {
        val source = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScreen.kt")
        val draft = source.indexOf("rememberGroupAddMemberDraft(controller")
        val lockReturn = source.indexOf("if (appState.appLock.screenVisible) return")
        assertTrue("draft must exist", draft >= 0)
        assertTrue("lock return must exist", lockReturn >= 0)
        assertTrue("draft must be created before the App Lock return", draft < lockReturn)
        assertTrue(
            "the screen keeps exactly one draft",
            source.indexOf("rememberGroupAddMemberDraft(controller", draft + 1) < 0,
        )
    }
}
