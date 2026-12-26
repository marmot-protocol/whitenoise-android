package dev.ipf.whitenoise.android.ui.profile

import android.content.Context
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ProfileGroupPickerLoadState
import dev.ipf.whitenoise.android.state.ProfileGroupPickerState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The group pickers opened from a profile ignore accents, as every other picker does (#6403). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS-w360dp-h800dp-mdpi")
class ProfileGroupPickerSearchTest {
    @get:Rule val composeRule = createComposeRule()

    private val state =
        UiOtherFixtures.appState(
            ApplicationProvider.getApplicationContext<Context>(),
            ACCOUNT_REF,
            accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_HEX)),
        )
    private val target = RecipientSearch.Candidate("b".repeat(64), "Alice", "npub1alice")
    private val picker =
        ProfileGroupPickerState(
            groups = listOf(groupItem("jose", "José y amigos"), groupItem("other", "Book club")),
            pendingGroupIds = emptySet(),
            loadState = ProfileGroupPickerLoadState.READY,
        )

    /** "jose" finds "José" when adding a person to groups. */
    @Test fun addToGroupsIgnoresAccents() {
        composeRule.setUiOtherContent {
            ProfileAddToGroupsContent(state, target, picker, busy = false, onClose = {}, onRetry = {}, onAdd = {})
        }
        assertSearchFindsTheAccentedGroup()
    }

    /** "jose" finds "José" when making a person an admin. */
    @Test fun makeAdminIgnoresAccents() {
        composeRule.setUiOtherContent {
            ProfileMakeAdminContent(
                state,
                "Alice",
                target,
                picker,
                busy = false,
                onClose = {},
                onRetry = {},
                onPromote = {},
            )
        }
        assertSearchFindsTheAccentedGroup()
    }

    private fun assertSearchFindsTheAccentedGroup() {
        composeRule.onNodeWithText("Book club").assertExists()
        composeRule.onNode(hasSetTextAction()).performTextInput("JOSE")
        composeRule.onNodeWithText("José y amigos").assertExists()
        composeRule.onNodeWithText("Book club").assertDoesNotExist()
    }

    private fun groupItem(
        groupIdHex: String,
        name: String,
    ) = ChatListItem(
        group =
            UiOtherFixtures.groupRecord(groupIdHex, "nostr-$groupIdHex").copy(
                name = name,
                admins = listOf(ACCOUNT_HEX),
            ),
        latest = null,
        memberCount = 2,
        memberSnapshot = null,
        otherMemberAccount = null,
    )

    private companion object {
        const val ACCOUNT_REF = "alice"
        val ACCOUNT_HEX = "aa".repeat(32)
    }
}
