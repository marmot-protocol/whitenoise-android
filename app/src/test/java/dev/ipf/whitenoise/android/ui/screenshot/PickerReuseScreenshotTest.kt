package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalCursorBlinkEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.ui.AvatarLoaderResetRule
import dev.ipf.whitenoise.android.ui.chats.AvatarScreenshotFixtures
import dev.ipf.whitenoise.android.ui.common.PickerQuery
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import dev.ipf.whitenoise.android.ui.common.allowedAvatarSource
import dev.ipf.whitenoise.android.ui.common.rememberChatAliasMatches
import dev.ipf.whitenoise.android.ui.common.rememberEntityPickerRows
import dev.ipf.whitenoise.android.ui.conversation.messages.FORWARD_CHAT_PICKER_SCREEN_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessagePickerContent
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberForwardSearch
import dev.ipf.whitenoise.android.ui.settings.NotificationProfileEditScreen
import dev.ipf.whitenoise.android.ui.settings.peopleConditionRows
import dev.ipf.whitenoise.android.ui.settings.rememberSettingsPeople
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.GROUP_A
import dev.ipf.whitenoise.android.ui.share.GROUP_B
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.appStateWithDirectChats
import dev.ipf.whitenoise.android.ui.share.awaitTextDisplayed
import dev.ipf.whitenoise.android.ui.share.completeRetainedChatList
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.share.rememberShareAccountAliases
import dev.ipf.whitenoise.android.ui.share.shareTargetPresentation
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class PickerReuseScreenshotTest : ShotsComposeV2Test() {
    @get:Rule val avatarReset = AvatarLoaderResetRule()

    /** An alias can change while the visible chat title and search field stay the same. */
    @Test fun forwardFindsAnUpdatedAliasWithoutChangingTheDisplayedTitle() {
        val profiles = mutableMapOf(PEER_A to profile("Maya Chen", "old_name"))
        val state =
            appStateWithDirectChats(
                GROUP_A to PEER_A,
                profiles = profiles,
                chatListSubscriptions = completeRetainedChatList(),
            )
        requireNotNull(state.chatsController).isLoading = false
        composeRule.setContent {
            CompositionLocalProvider(LocalCursorBlinkEnabled provides false) {
                ShotsTheme(darkTheme = true, amoled = true) {
                    Surface {
                        ForwardMessagePickerContent(
                            appState = state,
                            messageCount = 1,
                            attachmentCount = 0,
                            originGroupIdHex = GROUP_B,
                            sourceAccountRef = ACCOUNT_REF,
                            onDismiss = {},
                            onForward = { _, _ -> true },
                        )
                    }
                }
            }
        }
        composeRule.awaitTextDisplayed("Maya Chen")
        composeRule.onNodeWithContentDescription("Search chats").performClick()
        composeRule.onNodeWithTag("forward.searchField").performTextInput("orchard")
        composeRule.awaitTextDisplayed("No matches")
        composeRule.runOnUiThread {
            profiles[PEER_A] = profile("Maya Chen", "orchard")
            CoroutineScope(Dispatchers.Main.immediate).launch { state.refreshProfile(PEER_A) }
        }
        composeRule.awaitTextDisplayed("Maya Chen")
        composeRule.onNodeWithText("Maya Chen").performClick()
        composeRule.onNodeWithText("Forward to 1 chat").assertIsDisplayed()
        composeRule
            .onNodeWithTag(FORWARD_CHAT_PICKER_SCREEN_TEST_TAG)
            .captureRoboImage("src/test/snapshots/picker_forward_alias_amoled.png")
    }

    /** Use the production settings sheet, including a cached picture and a contact with initials. */
    @Test fun notificationPeopleUseTheSameCheckedRowsAsFolders() {
        val photo = "https://example.com/maya.jpg"
        AvatarImageLoader.putCached(photo, AvatarScreenshotFixtures.distinctAvatarBitmap(android.graphics.Color.DKGRAY))
        val state =
            appStateWithDirectChats(
                GROUP_A to PEER_A,
                GROUP_B to PEER_B,
                profiles =
                    mutableMapOf(
                        PEER_A to profile("Maya Chen").copy(picture = photo),
                        PEER_B to profile("Noah Lee"),
                    ),
            )
        composeRule.runOnUiThread {
            CoroutineScope(Dispatchers.Main.immediate).launch {
                state.refreshProfile(PEER_A)
                state.refreshProfile(PEER_B)
            }
        }
        composeRule.waitUntil(5_000) { state.avatarUrl(PEER_A) == photo && state.userProfileCached(PEER_B) != null }
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                NotificationProfileEditScreen(state, profileId = null, onClose = {})
            }
        }
        composeRule.onNodeWithTag("notification-profile.people").performScrollTo().performClick()
        val maya = composeRule.onNodeWithTag("notification-profile.person.$PEER_A")
        maya.performClick().assertIsOn()
        composeRule.awaitTextDisplayed("Maya Chen")
        composeRule.awaitTextDisplayed("Noah Lee")
        composeRule
            .onNodeWithTag("sheet.surface")
            .captureRoboImage("src/test/snapshots/picker_notification_people_amoled.png")
        val search = composeRule.onNodeWithTag("notification-profile.peopleSearch")
        search.performTextInput(PEER_A)
        maya.assertIsOn()
        composeRule.onNodeWithTag("notification-profile.person.$PEER_B").assertDoesNotExist()
        try {
            composeRule.runOnIdle { state.setContactNickname(PEER_A, "Orchard") }
            search.performTextReplacement("Maya")
            composeRule.awaitTextDisplayed("Orchard")
            maya.assertIsOn()
            composeRule.onNodeWithTag("notification-profile.person.$PEER_B").assertDoesNotExist()
        } finally {
            composeRule.runOnIdle { state.setContactNickname(PEER_A, "") }
        }
    }

    /** The same fragment matches a DM, its contact, and a saved contact no longer in the list. */
    @Test fun encodedKeyFragmentsAgreeAcrossChatAndPeoplePickers() {
        val hex = "a".repeat(64)
        val npub = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
        val state = appStateWithDirectChats(GROUP_A to hex)
        state.profiles.npubs.put(hex, npub)
        val query = mutableStateOf("42424242")
        val known = mutableStateOf(listOf(WhiteNoisePickerItem.person(hex, "Maya", searchNpub = npub)))
        var matches = emptyList<Boolean>()
        composeRule.setContent {
            val chat = state.chatListItems.singleOrNull() ?: return@setContent
            val aliases = rememberShareAccountAliases(state, ACCOUNT_REF, listOf(hex))
            val share = shareTargetPresentation(chat, aliases, GroupTitleCopy.Default)
            val filter = PickerQuery(query.value)
            val forward = rememberForwardSearch(state, listOf(chat to "Maya"), ACCOUNT_REF, ACCOUNT_HEX, query.value)
            val choices = listOf(WhiteNoisePickerItem(GROUP_A, "Maya", chat = chat))
            val saved = peopleConditionRows(known.value, listOf(hex))
            matches =
                listOf(
                    filter.matchesFolded(share.foldedHumanSearchValues, share.foldedIdentitySearchValues),
                    forward.singleOrNull()?.first == chat,
                    rememberEntityPickerRows(choices, query.value, null, state).singleOrNull()?.id == GROUP_A,
                    rememberEntityPickerRows(saved, query.value, setOf(hex), state).singleOrNull()?.id == hex,
                )
        }
        composeRule.waitUntil(5_000) { matches.isNotEmpty() }
        composeRule.runOnIdle {
            assertEquals(List(4) { true }, matches)
            known.value = emptyList()
            query.value = npub.take(8)
        }
        composeRule.runOnIdle {
            assertEquals(List(4) { true }, matches)
            query.value = "npub1"
        }
        composeRule.runOnIdle { assertEquals(List(4) { false }, matches) }
    }

    /** A cold block list must suppress remote photos before the row can start a request. */
    @Test fun unresolvedBlockListSuppressesThePublishedPhoto() {
        val photo = "https://example.com/cold.jpg"
        val state =
            appStateWithDirectChats(
                GROUP_A to PEER_A,
                profiles = mutableMapOf(PEER_A to profile("Maya").copy(picture = photo)),
            )
        composeRule.runOnUiThread {
            CoroutineScope(Dispatchers.Main.immediate).launch { state.refreshProfile(PEER_A) }
        }
        composeRule.waitUntil(5_000) { state.avatarUrl(PEER_A) == photo }
        var rows = emptyList<WhiteNoisePickerItem>()
        composeRule.setContent { rows = rememberSettingsPeople(state) }
        composeRule.waitUntil(5_000) { rows.isNotEmpty() }
        composeRule.runOnIdle {
            val row = rows.single()
            assertEquals(photo, allowedAvatarSource(row.avatarUrl, row.allowRemoteAvatarFetch))
            state.runtimeMirrors.blocks.stop()
        }
        composeRule.runOnIdle {
            val row = rows.single()
            assertEquals(photo, row.avatarUrl)
            assertEquals(null, allowedAvatarSource(row.avatarUrl, row.allowRemoteAvatarFetch))
        }
    }

    /** Two sending accounts can know the same peer by different private names. */
    @Test fun privateAliasOnlyMatchesForTheOwnerAndSelfDoesNotMatch() {
        val other = "work"
        val otherHex = "dd".repeat(32)
        val state =
            appStateWithDirectChats(
                GROUP_A to PEER_A,
                accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX), testAccount(other, otherHex)),
            )
        state.setContactNickname(PEER_A, "Orchard")
        try {
            var personal = emptySet<String>()
            val work = mutableStateOf(false)
            var found = emptyList<String>()
            var self = emptySet<String>()
            composeRule.setContent {
                val rows = state.chatListItems
                val name = PickerQuery("orchard")
                personal = rememberChatAliasMatches(state, rows, ACCOUNT_REF, ACCOUNT_HEX, name)
                found =
                    rememberForwardSearch(
                        state,
                        rows.map { it to "Maya" },
                        if (work.value) other else ACCOUNT_REF,
                        if (work.value) otherHex else ACCOUNT_HEX,
                        "orchard",
                    ).map { it.first.id }
                self = rememberChatAliasMatches(state, rows, ACCOUNT_REF, ACCOUNT_HEX, PickerQuery(ACCOUNT_HEX))
            }
            composeRule.runOnIdle {
                assertEquals(setOf(GROUP_A), personal)
                assertEquals(listOf(GROUP_A), found)
                work.value = true
                assertEquals(emptySet<String>(), self)
            }
            composeRule.runOnIdle { assertEquals(emptyList<String>(), found) }
        } finally {
            state.setContactNickname(PEER_A, "")
        }
    }
}
