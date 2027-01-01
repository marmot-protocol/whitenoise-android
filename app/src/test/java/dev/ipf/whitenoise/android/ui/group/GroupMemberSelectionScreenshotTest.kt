package dev.ipf.whitenoise.android.ui.group

import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.screenshot.ShotsLook
import org.junit.Test
import org.robolectric.annotation.Config

/** Members while an admin selects people, and the confirmation that names everyone selected. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupMemberSelectionScreenshotTest : GroupMemberSelectionPageTest() {
    /** The ordinary page offers Select beside the filter and search. */
    @Test fun selectButtonLight() {
        open(crowd)
        composeRule.onRoot().captureRoboImage("$SHOTS/group_member_select_button_light.png")
    }

    /** Check marks beside everyone who can be removed, the count as the title and Remove below. */
    @Test fun selectionLight() = captureSelection(ShotsLook.Light, "light")

    /** The same page in the dark theme. */
    @Test fun selectionDark() = captureSelection(ShotsLook.Dark, "dark")

    /** The same page on the AMOLED theme. */
    @Test fun selectionAmoled() = captureSelection(ShotsLook.Amoled, "amoled")

    /** The same page right to left at double text size. */
    @Test fun selectionDarkLargeRtl() = captureSelection(ShotsLook.DarkLargeRtl, "dark_large_rtl")

    /** The confirmation with its count, the admin marked first and the scrollable names. */
    @Test fun confirmationLight() = captureConfirmation(ShotsLook.Light, "light")

    /** The same confirmation in the dark theme. */
    @Test fun confirmationDark() = captureConfirmation(ShotsLook.Dark, "dark")

    /** The same confirmation right to left at double text size. */
    @Test fun confirmationDarkLargeRtl() = captureConfirmation(ShotsLook.DarkLargeRtl, "dark_large_rtl")

    /** Selects Ana and Ben, and leaves the others unticked. */
    private fun captureSelection(
        look: ShotsLook,
        name: String,
    ) {
        open(crowd, admins = listOf(SELF, BEN), look = look)
        hold(ANA)
        row(BEN).performClick()
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage("$SHOTS/group_member_selection_$name.png")
    }

    /** Selects enough people that the names scroll, one of them an admin. */
    private fun captureConfirmation(
        look: ShotsLook,
        name: String,
    ) {
        open(crowd, admins = listOf(SELF, BEN), look = look)
        hold(ANA)
        crowd.drop(1).forEach(::tick)
        openReview()
        composeRule.waitForIdle()
        composeRule.onNode(isDialog()).captureRoboImage("$SHOTS/group_member_removal_review_$name.png")
    }

    private companion object {
        const val SHOTS = "src/test/snapshots"
        val crowd = listOf(ANA, BEN, CLEO) + List(6) { "%064x".format(it + 0x1000) }
    }
}
