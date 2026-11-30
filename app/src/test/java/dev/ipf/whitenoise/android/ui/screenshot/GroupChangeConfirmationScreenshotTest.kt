package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.GroupChangeCaution
import dev.ipf.whitenoise.android.state.GroupChangeConfirmation
import dev.ipf.whitenoise.android.state.GroupChangeTarget
import dev.ipf.whitenoise.android.ui.chats.newchat.withGroupReviewActorNpub
import dev.ipf.whitenoise.android.ui.group.GroupChangeConfirmationDialog
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.testAccount
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The app-level question before overriding a group change MDK refused (#3289): Wait is the safe dismissal, and the
 * continue action takes the error role. One compact row names the chat, the action and the people it affects. Covers
 * both cautions, the stronger invite wording, a removal of several people, themes and large RTL type.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class GroupChangeConfirmationScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A change while the group may have moved on, in the light theme; Wait answers "do not proceed". */
    @Test
    fun catchingUpLight() {
        val decision = render(GroupChangeCaution.CatchingUp)
        capture("catching_up_light")

        composeRule.onNodeWithText("Weekend hikers").assertExists()
        composeRule.onNodeWithText("Wait").performClick()
        composeRule.runOnIdle { Snapshot.sendApplyNotifications() }
        composeRule.mainClock.advanceTimeUntil { decision.isCompleted }
        assertEquals(false, decision.getCompleted())
    }

    /** An invitation while the group may have moved on uses MDK's stronger wording, in the dark theme. */
    @Test
    fun catchingUpInviteDark() {
        render(GroupChangeCaution.CatchingUp, invite = true, dark = true)
        capture("catching_up_invite_dark")
    }

    /** Removing several people names the first three and counts the rest, so the question stays short. */
    @Test
    fun catchingUpRemoveManyLight() {
        render(GroupChangeCaution.CatchingUp, removed = MANY)
        capture("catching_up_remove_many_light")

        composeRule.onNodeWithText("Remove member", substring = true).assertExists()
        composeRule.onNodeWithText("and 2 more", substring = true).assertExists()
    }

    /** The compact row in RTL at default type: chat, action and people mirror without scrolling. */
    @Test
    fun catchingUpRemoveManyRtl() {
        render(GroupChangeCaution.CatchingUp, removed = MANY, rtl = true)
        capture("catching_up_remove_many_rtl")
    }

    /** When no affected person resolves to a name or npub, the row still shows how many people the change affects. */
    @Test
    fun catchingUpUnresolvedPeopleKeepTheirCount() {
        render(GroupChangeCaution.CatchingUp, removed = MANY, resolveNpubs = false)

        composeRule.onNodeWithText("Remove member · 5 selected").assertExists()
    }

    /** An undelivered last change at large RTL type keeps both actions reachable. */
    @Test
    fun undeliveredLargeRtl() {
        render(GroupChangeCaution.Undelivered, rtl = true, fontScale = LARGE)
        capture("undelivered_large_rtl")
    }

    /** The same large RTL layout in the dark theme. */
    @Test
    fun undeliveredDarkLargeRtl() {
        render(GroupChangeCaution.Undelivered, dark = true, rtl = true, fontScale = LARGE)
        capture("undelivered_dark_large_rtl")
    }

    /** A change after relays refused the last one for good explains the refusal, and Cancel declines it. */
    @Test
    fun refusedLight() {
        val decision = render(GroupChangeCaution.Undelivered, refused = true)
        capture("refused_light")

        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.runOnIdle { Snapshot.sendApplyNotifications() }
        composeRule.mainClock.advanceTimeUntil { decision.isCompleted }
        assertEquals(false, decision.getCompleted())
    }

    /** Shows one question and returns the decision it will record. */
    @Suppress("LongParameterList")
    private fun render(
        caution: GroupChangeCaution,
        invite: Boolean = false,
        dark: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        refused: Boolean = false,
        removed: Int = 0,
        resolveNpubs: Boolean = true,
    ): CompletableDeferred<Boolean> {
        val decision = CompletableDeferred<Boolean>()
        val state =
            emptyAppState(accounts = listOf(testAccount("alice", "a".repeat(64))), activeAccountRef = "alice")
                .withGroupReviewActorNpub()
        val members = if (removed > 0) List(removed) { "%064x".format(it + 1) } else listOf("b".repeat(64))
        // Named by npub, as members without a published profile are.
        if (resolveNpubs) members.forEachIndexed { index, id -> state.withGroupReviewActorNpub(id, memberNpub(index)) }
        val target =
            TARGET.copy(
                actionLabel =
                    when {
                        invite -> R.string.group_action_add_members
                        removed > 0 -> R.string.remove_member
                        else -> R.string.make_admin
                    },
                affectedMemberIds = members,
                initialAdminIds = if (invite) setOf("b".repeat(64)) else emptySet(),
                commitRefused = refused,
            )
        val question = GroupChangeConfirmation(caution, invite, target, decision)
        composeRule.setContent {
            val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                WhiteNoiseTheme(darkTheme = dark, fontScale = fontScale) {
                    GroupChangeConfirmationDialog(question, state)
                }
            }
        }
        return decision
    }

    /** A distinct npub-shaped label for the member at [index]. */
    private fun memberNpub(index: Int): String = "npub1" + "qpzry9x8gf"[index].toString().repeat(54) + "w0k$index"

    /** Captures only the dialog window. */
    private fun capture(variant: String) {
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/group_change_question_$variant.png")
    }

    private companion object {
        const val LARGE = 2f
        const val MANY = 5
        val TARGET = GroupChangeTarget("alice", "0a".repeat(16), runtimeGeneration = 0, title = "Weekend hikers")
    }
}
