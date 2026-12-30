package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.ui.featureUserProfile
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.testAccount
import org.junit.Test
import org.robolectric.annotation.Config

/** Exercises the Admin controls unique to a profile invitation across groups. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ProfileInviteReviewScreenshotTest : ShotsComposeV2Test() {
    /** A role switch changes only its own destination. */
    @Test
    fun labelsAndChangesEachGroupIndependently() {
        render()
        composeRule.onNodeWithContentDescription("Admin, Garden club").assertIsOff()
        composeRule.onNodeWithContentDescription("Admin, Weekend walks").assertIsOff().performClick()
        composeRule.onNodeWithContentDescription("Admin, Weekend walks").assertIsOn()
        composeRule.onNodeWithContentDescription("Admin, Garden club").assertIsOff().performClick()
        composeRule.onNodeWithContentDescription("Admin, Garden club").assertIsOn()
        composeRule.onNodeWithContentDescription("Admin, Book exchange").assertIsOff()
    }

    /** One selected destination appears once and still has its own role switch. */
    @Test
    fun oneDestinationStillHasItsRoleControl() {
        render(groups = listOf(groups.first()))
        composeRule.onAllNodesWithText("Garden club", substring = true).assertCountEquals(1)
        composeRule
            .onNodeWithContentDescription("Admin, Garden club")
            .assertIsOff()
            .performClick()
            .assertIsOn()
    }

    /** Captures the compact controls in light mode. */
    @Test
    fun light() = capture("light")

    /** Captures the compact controls in dark mode. */
    @Test
    fun dark() = capture("dark", dark = true)

    /** Captures the stacked controls at the 200% font setting. */
    @Test
    fun largeText() = capture("large", fontScale = 2f)

    /** Captures mirrored alignment while the role labels use their large-text layout. */
    @Test
    fun largeRtl() = capture("large_rtl", fontScale = 2f, rtl = true)

    /** Captures the populated review and checks that its confirmation stays reachable. */
    private fun capture(
        variant: String,
        dark: Boolean = false,
        fontScale: Float = 1f,
        rtl: Boolean = false,
    ) {
        render(dark = dark, fontScale = fontScale, rtl = rtl, initialAdmins = setOf("walks"))
        composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).assertIsDisplayed()
        composeRule
            .onNodeWithTag("group.members.review.dialog")
            .captureRoboImage("src/test/snapshots/profile_invite_review_$variant.png")
    }

    /** Uses one public profile and lets each destination own its Admin selection. */
    private fun render(
        groups: List<MemberReviewGroup> = Companion.groups,
        dark: Boolean = false,
        fontScale: Float = 1f,
        rtl: Boolean = false,
        initialAdmins: Set<String> = emptySet(),
    ) {
        val owner =
            emptyAppState(accounts = listOf(testAccount("Owner", "a".repeat(64))), activeAccountRef = "Owner")
                .withGroupReviewActorNpub()
        val person =
            RecipientSearch.Candidate(
                REVIEW_FIRST_MEMBER_HEX,
                "Maya",
                "",
                searchProfile = featureUserProfile(displayName = null, name = "Maya"),
            )
        val admins = mutableStateOf(initialAdmins)
        composeRule.setFeatureShotContent(darkTheme = dark, fontScale = fontScale, rtl = rtl) {
            GroupMembersReviewDialog(
                appState = owner,
                groups = groups,
                members = listOf(person),
                busy = false,
                onDismiss = {},
                onConfirm = {},
                confirmLabel = "Add member",
                destinationRoles =
                    GroupReviewDestinationRoles(admins.value) { id, admin ->
                        admins.value = if (admin) admins.value + id else admins.value - id
                    },
            )
        }
    }

    private companion object {
        val groups =
            listOf(
                MemberReviewGroup("garden", "Garden club", colorSeed = "garden"),
                MemberReviewGroup("walks", "Weekend walks", colorSeed = "walks"),
                MemberReviewGroup("books", "Book exchange", colorSeed = "books"),
            )
    }
}
