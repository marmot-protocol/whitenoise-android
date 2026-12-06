package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.cancel
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Actual Chats row callback opens the popup; native membership determines the commands pictured. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ChatContextMenuScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    /** Current-folder exclusion remains reachable in the native menu. */
    @Test fun folderExclusionLight() = capture("chat_context_folder_exclusion_light", folder = true)

    @Test fun folderExclusionAmoled() =
        capture(
            "chat_context_folder_exclusion_amoled",
            dark = true,
            amoled = true,
            folder = true,
        )

    @Test fun folderExclusionLargeRtl() = capture("chat_context_folder_exclusion_rtl_200", rtl = true, folder = true)

    /** Screenshot: light theme. */
    @Test fun light() = capture("chat_context_menu_light")

    /** Screenshot: dark theme. */
    @Test fun dark() = capture("chat_context_menu_dark", dark = true)

    /** Screenshot: AMOLED. */
    @Test fun amoled() = capture("chat_context_menu_amoled", dark = true, amoled = true)

    /** Large rtl. */
    @Test fun largeRtl() = capture("chat_context_menu_rtl_200", rtl = true)

    /** Ended membership. */
    @Test fun endedMembership() = capture("chat_context_menu_left", left = true)

    /** Density fixture for a high-density render. */
    @Test
    @Config(sdk = [36], qualifiers = "en-w360dp-h780dp-xxhdpi")
    fun highDensity() = capture("chat_context_menu_amoled_xxhdpi", dark = true, amoled = true)

    /** Short landscape large rtl. */
    @Test
    @Config(sdk = [36], qualifiers = "en-w640dp-h300dp-land-mdpi")
    fun shortLandscapeLargeRtl() = capture("chat_context_menu_landscape_rtl_200", rtl = true)

    /** A group whose leave is still queued offers no reset and no history-only delete in the row menu. */
    @Test
    fun queuedLeaveGroupOffersNeitherResetNorDelete() =
        withOpenMenu(leavePending = true) {
            composeRule.onNodeWithTag("chat.action.Abandon", useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithTag("chat.action.Delete", useUnmergedTree = true).assertDoesNotExist()
        }

    /** A group the account is still in offers no reset and no history-only delete in the row menu. */
    @Test
    fun activeGroupOffersNeitherResetNorDelete() =
        withOpenMenu {
            composeRule.onNodeWithTag("chat.action.Abandon", useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithTag("chat.action.Delete", useUnmergedTree = true).assertDoesNotExist()
        }

    /** A direct chat the account still receives offers only the forget, labelled Delete from this device. */
    @Test
    fun activeDirectChatOffersOnlyTheForget() =
        withOpenMenu(direct = true) {
            composeRule
                .onNodeWithTag("chat.action.Abandon")
                .assertExists()
                .assertTextContains(
                    ApplicationProvider.getApplicationContext<Context>().getString(R.string.delete_from_device),
                )
            composeRule.onNodeWithTag("chat.action.Delete", useUnmergedTree = true).assertDoesNotExist()
        }

    /** A group this account has confirmed it left has nothing to reset, so its menu offers only the local delete. */
    @Test
    fun confirmedLeftGroupOffersNoResetAction() =
        withOpenMenu(left = true) {
            composeRule.onNodeWithTag("chat.action.Abandon", useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithTag("chat.action.Delete", useUnmergedTree = true).assertExists()
        }

    /** A direct chat this account has confirmed it left has nothing to forget, so it offers only the local delete. */
    @Test
    fun confirmedLeftDirectChatOffersOnlyTheLocalDelete() =
        withOpenMenu(left = true, direct = true) {
            composeRule.onNodeWithTag("chat.action.Abandon", useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithTag("chat.action.Delete", useUnmergedTree = true).assertExists()
        }

    /** Renders the fixture and records its screenshot baseline. */
    @Suppress("LongParameterList")
    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        left: Boolean = false,
        folder: Boolean = false,
    ) = withOpenMenu(dark, amoled, rtl, left, folder) {
        composeRule
            .onNode(isPopup(), useUnmergedTree = true)
            .captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Opens the real row menu for one group under the requested appearance and membership, then runs [check]. */
    @Suppress("LongParameterList")
    private fun withOpenMenu(
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        left: Boolean = false,
        folder: Boolean = false,
        leavePending: Boolean = false,
        direct: Boolean = false,
        check: () -> Unit,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context
            .getSharedPreferences("whitenoise.chat_folders", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val app = ChatRowPortFixtures.state(context)
        val selectedFolder =
            if (folder) app.chatFolderPreferences.createFolder(ChatRowPortFixtures.ACCOUNT_REF, "Study") else null
        selectedFolder?.let {
            app.chatFolderPreferences.setChatInFolder(ChatRowPortFixtures.ACCOUNT_REF, it.id, "Study group", true)
        }
        val membership = if (left) SelfMembershipFfi.LEFT else SelfMembershipFfi.MEMBER
        val groupRow = leftScopeRow("Study group", membership, leavePending = leavePending)
        val row =
            if (direct) {
                groupRow.copy(
                    projection = groupRow.projection?.copy(conversationKind = ChatConversationKindFfi.DIRECT),
                )
            } else {
                groupRow
            }
        val controller = leftScopeController(app, listOf(row))
        try {
            composeRule.setContent {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = if (rtl) 2f else 1f) {
                    CompositionLocalProvider(
                        LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                    ) {
                        ChatsScreen(app, controller, {}, { _, _, _, _ -> }, selectedFolderId = selectedFolder?.id)
                    }
                }
            }
            composeRule
                .onNodeWithTag("chat.row.Study group")
                .performSemanticsAction(SemanticsActions.OnLongClick) { it() }
            composeRule.onNodeWithTag("chat.menu.Study group").assertIsDisplayed()
            check()
        } finally {
            controller.onCleared()
            app.mutationsScope.cancel()
        }
    }
}
