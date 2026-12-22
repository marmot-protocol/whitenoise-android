package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.conversation.composer.EMOJI_PICKER_SEARCH_TEST_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h1200dp-mdpi")
class GroupEditNameEmojiPickerTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** The emoji action leads the field, and the caret survives restoration and takes the inserted emoji. */
    @Test fun actionIsLeadingAccessibleAndInsertsAtTheRestoredSelection() {
        val restorationTester = StateRestorationTester(composeRule)
        val appState = appState()
        val controller = controller(appState = appState, admin = true)
        restorationTester.setContent {
            WhiteNoiseTheme { GroupEditScreen(appState = appState, controller = controller, onBack = {}) }
        }
        val fieldMatcher = hasSetTextAction() and hasText("Marmot team")
        val field = composeRule.onNode(fieldMatcher)
        val action = composeRule.onNode(nameEmojiActionMatcher())
        field.assertIsDisplayed()
        action.assertIsDisplayed().assertHasClickAction()
        action.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        action.assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, false))
        val actionBounds = action.getUnclippedBoundsInRoot()
        val fieldBounds = field.getUnclippedBoundsInRoot()
        assertTrue(
            "Emoji action must use the leading half of the field",
            actionBounds.left + actionBounds.right < fieldBounds.left + fieldBounds.right,
        )
        assertTrue("Emoji action width must be at least 48dp", actionBounds.right - actionBounds.left >= 48.dp)
        assertTrue("Emoji action height must be at least 48dp", actionBounds.bottom - actionBounds.top >= 48.dp)
        field.performTextInputSelection(TextRange(6))
        restorationTester.emulateSavedInstanceStateRestore()
        val restored = composeRule.onNode(hasSetTextAction() and hasText("Marmot team"))
        assertEquals(TextRange(6), restored.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        val family = "👨‍👩‍👧"
        restored.performTextReplacement("A${family}B")
        composeRule.onNode(hasSetTextAction() and hasText("A${family}B")).performTextInputSelection(TextRange(4))
        composeRule.onNode(nameEmojiActionMatcher()).performClick()
        waitForEmoji("😀")
        composeRule.onAllNodesWithText("😀")[0].performClick()
        val expected = "A$family😀B"
        val updated = composeRule.onNode(hasSetTextAction() and hasText(expected))
        assertEquals(
            TextRange("A$family😀".length),
            updated.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
    }

    @Test fun disabledEditorCannotOpenThePicker() {
        render(admin = false)
        composeRule.onNode(nameEmojiActionMatcher()).assertIsNotEnabled().performClick()
        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_TEST_TAG).assertDoesNotExist()
    }

    @Test fun savingAndMutationGatesDisableTheEmojiInput() {
        assertTrue(groupNameEmojiEditable(canEdit = true, saving = false, mutationInFlight = false))
        assertFalse(groupNameEmojiEditable(canEdit = false, saving = false, mutationInFlight = false))
        assertFalse(groupNameEmojiEditable(canEdit = true, saving = true, mutationInFlight = false))
        assertFalse(groupNameEmojiEditable(canEdit = true, saving = false, mutationInFlight = true))
    }

    @Test fun actualGroupInfoImageEntryOpensEmojiBuilderAndDismissPreservesName() {
        render(admin = true)
        val draftName = "Marmot launch"
        composeRule.onNode(hasSetTextAction() and hasText("Marmot team")).performTextReplacement(draftName)
        composeRule.onNodeWithText(string(R.string.add_photo)).performClick()
        composeRule.onNodeWithText(string(R.string.group_emoji_create)).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_info_emoji_image_entry_light.png")
        composeRule.onNodeWithText(string(R.string.group_emoji_create)).performClick()
        composeRule.onNodeWithTag(GROUP_EMOJI_IMAGE_PICKER_TAG).assertIsDisplayed()
        composeRule
            .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        composeRule.onNodeWithTag(GROUP_EMOJI_IMAGE_PICKER_TAG).assertDoesNotExist()
        composeRule.onNode(hasSetTextAction() and hasText(draftName)).assertExists()
    }

    /** The same emoji action remains available in Change photo, with its existing callback and ordering. */
    @Test fun changePhotoEmojiMenuDark() {
        render(admin = true, dark = true, hasImage = true)
        composeRule.onNodeWithText(string(R.string.change_photo)).performClick()
        composeRule.onNodeWithText(string(R.string.group_emoji_create)).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_info_emoji_image_entry_dark.png")
        composeRule.onNodeWithText(string(R.string.group_emoji_create)).performClick()
        composeRule.onNodeWithTag(GROUP_EMOJI_IMAGE_PICKER_TAG).assertIsDisplayed()
    }

    /** Large RTL text keeps the labelled emoji-picture option reachable. */
    @Test fun addPhotoEmojiMenuLargeRtl() {
        render(admin = true, rtl = true, fontScale = 2f)
        composeRule.onNodeWithText(string(R.string.add_photo)).performClick()
        composeRule.onNodeWithText(string(R.string.group_emoji_create)).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_info_emoji_image_entry_large_rtl.png")
    }

    private fun render(
        admin: Boolean,
        dark: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        hasImage: Boolean = false,
    ) {
        val appState = appState()
        composeRule.setContent {
            val layoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
            CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
                WhiteNoiseTheme(darkTheme = dark, fontScale = fontScale) {
                    GroupEditScreen(
                        appState = appState,
                        controller = controller(appState, admin, hasImage),
                        onBack = {},
                    )
                }
            }
        }
    }

    private fun waitForEmoji(emoji: String) {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText(emoji).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun string(res: Int): String = context.getString(res)

    private fun hasOnClickLabel(label: String): SemanticsMatcher =
        SemanticsMatcher("has click label '$label'") {
            it.config.contains(SemanticsActions.OnClick) &&
                it.config[SemanticsActions.OnClick].label == label
        }

    /** Builds an app state with one running local-signing account for the group edit screen. */
    private fun appState() =
        UiOtherFixtures.appState(
            context,
            ACCOUNT_REF,
            accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_ID)),
            accountIdHexResolver = { ACCOUNT_ID },
        )

    private fun controller(
        appState: WhiteNoiseAppState,
        admin: Boolean,
        hasImage: Boolean = false,
    ) = ConversationController(
        appState = appState,
        initialGroup = group(admin, hasImage),
        initialMemberSnapshot =
            GroupMemberSnapshot(
                listOf(AppGroupMemberRecordFfi(memberIdHex = ACCOUNT_ID, account = ACCOUNT_REF, local = true)),
            ),
    )

    private fun nameEmojiActionMatcher() =
        hasContentDescription(string(R.string.open_emoji_picker)) and
            hasAnyAncestor(hasText(string(R.string.group_name)))

    private fun group(
        admin: Boolean,
        hasImage: Boolean = false,
    ) = UiOtherFixtures.groupRecord(GROUP_ID, "03".repeat(32)).copy(
        endpoint = "wss://relay.example",
        profilePresent = true,
        name = "Marmot team",
        description = "Group description",
        admins = if (admin) listOf(ACCOUNT_ID) else emptyList(),
        avatarUrl = if (hasImage) "https://example.com/group-photo.png" else null,
    )

    private companion object {
        const val ACCOUNT_REF = "personal"
        val ACCOUNT_ID = "01" + "00".repeat(31)
        val GROUP_ID = "04" + "00".repeat(31)
    }
}
