package dev.ipf.whitenoise.android.ui

import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.NoticeTier
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.state.reportHiddenMemberChangeFailure
import dev.ipf.whitenoise.android.ui.common.RootToastSnackbarEffect
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The root snackbar counts a group-change notice as seen only when it ran to the end on screen, so a notice that
 * arrives behind app lock or in the background is shown once the user can see it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RootToastSnackbarTest {
    @get:Rule
    val composeRule = createComposeRule()

    /**
     * A group-change notice waits while the app is off screen, one the app leaves the screen during is withdrawn
     * without being seen, and only one that runs to the end on screen is retired as seen.
     */
    @Test fun aGroupChangeNoticeRunsOnlyOnScreen() {
        val state = emptyAppState()
        val host = SnackbarHostState()
        val onScreen = MutableStateFlow(false)
        val account = requireNotNull(state.activeAccountRef)
        val key = "$account|change"
        composeRule.setContent { RootToastSnackbarEffect(state, host, retryLabel = "Retry", onScreen = onScreen) }
        composeRule.runOnIdle { state.presentText(ToastMessage(AppText.Plain("Team"), groupChangeKey = key)) }
        composeRule.runOnIdle { assertNull(host.currentSnackbarData) }
        onScreen.value = true
        composeRule.runOnIdle { assertNotNull(host.currentSnackbarData) }
        onScreen.value = false
        composeRule.runOnIdle {
            assertNull(host.currentSnackbarData)
            assertNotNull(state.toast)
            assertFalse(state.groupChangeNotices.shown.contains(account, "change"))
        }
        onScreen.value = true
        composeRule.runOnIdle { requireNotNull(host.currentSnackbarData).dismiss() }
        composeRule.runOnIdle {
            assertNull(state.toast)
            assertTrue(state.groupChangeNotices.shown.contains(account, "change"))
        }
    }

    /** A plain confirmation becomes a transient notice instead of a snackbar, so the screen under it stays steady. */
    @Test fun aPlainConfirmationBecomesATransientNotice() {
        val state = emptyAppState()
        val host = SnackbarHostState()
        composeRule.setContent {
            RootToastSnackbarEffect(state, host, retryLabel = "Retry", onScreen = MutableStateFlow(true))
        }
        composeRule.runOnIdle { state.presentText(AppText.Plain("Saved"), tier = NoticeTier.Confirmation) }
        composeRule.runOnIdle {
            assertNull(host.currentSnackbarData)
            assertNull(state.toast)
            assertEquals(AppText.Plain("Saved"), state.transientNotice?.title)
        }
    }

    /** Any other toast runs while the app is off screen, so the root timeout retires it without a second showing. */
    @Test fun otherToastsRunOffScreen() {
        val state = emptyAppState()
        val host = SnackbarHostState()
        composeRule.setContent {
            RootToastSnackbarEffect(state, host, retryLabel = "Retry", onScreen = MutableStateFlow(false))
        }
        composeRule.runOnIdle { state.presentText(AppText.Plain("Saved")) }
        composeRule.runOnIdle { requireNotNull(host.currentSnackbarData).dismiss() }
        composeRule.runOnIdle { assertNull(state.toast) }
    }

    /** Two identical queued hidden failure notices each trigger a snackbar before a third distinct notice shows. */
    @Test fun identicalQueuedHiddenFailureNoticesEachShowSnackbar() {
        val state = emptyAppState()
        val host = SnackbarHostState()
        val account = requireNotNull(state.activeAccountRef)
        composeRule.setContent {
            RootToastSnackbarEffect(state, host, retryLabel = "Retry", onScreen = MutableStateFlow(true))
        }
        composeRule.runOnIdle {
            state.reportHiddenMemberChangeFailure(account, R.string.toast_couldnt_update_admin, listOf("Group A")) {
                true
            }
            state.reportHiddenMemberChangeFailure(account, R.string.toast_couldnt_update_admin, listOf("Group A")) {
                true
            }
            state.reportHiddenMemberChangeFailure(account, R.string.toast_couldnt_remove_member, listOf("Group B")) {
                true
            }
        }
        val firstMessage = composeRule.runOnIdle { requireNotNull(host.currentSnackbarData).visuals.message }
        composeRule.runOnIdle { requireNotNull(host.currentSnackbarData).dismiss() }
        val secondMessage = composeRule.runOnIdle { requireNotNull(host.currentSnackbarData).visuals.message }
        assertEquals(firstMessage, secondMessage)
        composeRule.runOnIdle { requireNotNull(host.currentSnackbarData).dismiss() }
        val thirdMessage = composeRule.runOnIdle { requireNotNull(host.currentSnackbarData).visuals.message }
        assertTrue(thirdMessage.contains("Group B"))
        composeRule.runOnIdle { requireNotNull(host.currentSnackbarData).dismiss() }
        composeRule.runOnIdle {
            assertNull(host.currentSnackbarData)
            assertNull(state.toast)
        }
    }

    /** Saturating the hidden failure queue preserves every overflowed account and group in follow-up notices. */
    @Test fun queueSaturationPreservesEveryAffectedAccountAndGroupInOverflowNotice() {
        val state = emptyAppState()
        val host = SnackbarHostState()
        val account = requireNotNull(state.activeAccountRef)
        val otherAccount = "backup-account"
        composeRule.setContent {
            RootToastSnackbarEffect(state, host, retryLabel = "Retry", onScreen = MutableStateFlow(true))
        }
        composeRule.runOnIdle {
            for (index in 0..16) {
                state.reportHiddenMemberChangeFailure(
                    account,
                    R.string.toast_couldnt_remove_member,
                    listOf("Group $index"),
                ) { true }
            }
            state.reportHiddenMemberChangeFailure(
                account,
                R.string.toast_couldnt_remove_member,
                listOf("Group 17"),
            ) { true }
            state.reportHiddenMemberChangeFailure(
                account,
                R.string.toast_couldnt_remove_member,
                listOf("Group 18"),
            ) { true }
            state.reportHiddenMemberChangeFailure(
                otherAccount,
                R.string.toast_couldnt_add_members,
                listOf("Group 19"),
            ) { true }
        }
        val shown = mutableListOf<String>()
        while (true) {
            val current = composeRule.runOnIdle { host.currentSnackbarData } ?: break
            shown += current.visuals.message
            composeRule.runOnIdle { current.dismiss() }
        }
        assertEquals(19, shown.size)
        assertTrue(shown.any { it.contains("Group 17") && it.contains("Group 18") && it.contains(account) })
        assertTrue(shown.any { it.contains("Group 19") && it.contains(otherAccount) })
        composeRule.runOnIdle { assertNull(state.toast) }
    }
}
