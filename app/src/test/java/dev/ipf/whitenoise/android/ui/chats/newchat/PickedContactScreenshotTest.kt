package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.ui.common.FOLLOWED_PERSON_BADGE_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBarNavigation
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.share.appStateWithDirectChats
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.profile
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** A public key outside the usual browse list must remain identifiable after search clears. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class PickedContactScreenshotTest : ShotsComposeV2Test() {
    private val shortKey = IdentityFormatter.short(REVIEW_FIRST_MEMBER_NPUB, prefix = 10, suffix = 8)

    /** A pasted contact stays checked through group setup and can be removed after going back. */
    @Test fun newGroupKeepsSelectedContactThroughSetup() =
        withKeyOnClipboard {
            val app = appWithContactOutsideBrowse()
            composeRule.setContent {
                ShotsTheme(darkTheme = true, amoled = true) {
                    NewGroupFlow(app, { _, _ -> }, {})
                }
            }
            paste()
            composeRule.onNodeWithText("Maya").performClick()
            assertContactChecked()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/new_group_pasted_member_amoled.png")
            composeRule.onNodeWithTag("new_group.continue").performClick()
            composeRule.onNodeWithText("Maya").assertIsDisplayed()
            composeRule.onNodeWithText(shortKey, useUnmergedTree = true).assertIsDisplayed()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/new_group_pasted_member_setup_amoled.png")
            composeRule.onNodeWithContentDescription("Back").performClick()
            assertContactChecked()
            composeRule.onNodeWithText("Maya").performClick()
            composeRule.onNodeWithText("Maya").assertDoesNotExist()
        }

    /** A pasted key is selected automatically and can be unchecked before sending. */
    @Test fun shareUserKeepsAutomaticallySelectedContactVisible() =
        withKeyOnClipboard {
            val app = appWithContactOutsideBrowse()
            val picked = mutableStateListOf<RecipientSearch.Candidate>()
            var submissions = 0
            composeRule.setContent {
                ShotsTheme(darkTheme = true, amoled = true) {
                    ContactPickerScreen(
                        appState = app,
                        title = stringResource(R.string.share_user_title),
                        selected = picked,
                        onBack = {},
                        onConfirm = { submissions++ },
                        confirmLabel = stringResource(R.string.send),
                        autoSelectResolvedIdentifier = true,
                        navigation = WhiteNoiseTopBarNavigation.Close,
                    )
                }
            }
            paste()
            composeRule.waitUntil(timeoutMillis = 5_000) { picked.size == 1 }
            assertContactChecked()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/share_user_pasted_contact_amoled.png")
            composeRule.onNodeWithText("Maya").performClick()
            composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).assertIsNotEnabled()
            assertEquals(0, submissions)
        }

    /** Unchecking the top New Group pick leaves the other checked person visible. */
    @Test fun newGroupKeepsOtherSelectionInViewAfterUnchecking() {
        val app = appWithPopulatedBrowse()
        val picked = twoPickedContacts()
        composeRule.setContent {
            ShotsTheme {
                NewGroupRecipientPickerScreen(app, picked, onBack = {}, onConfirm = {})
            }
        }
        uncheckFirstPinnedContact(index = 2)
    }

    /** Unchecking the top Share user pick leaves the other checked person visible. */
    @Test fun shareUserKeepsOtherSelectionInViewAfterUnchecking() {
        val app = appWithPopulatedBrowse()
        val picked = twoPickedContacts()
        composeRule.setContent {
            ShotsTheme {
                ContactPickerScreen(
                    appState = app,
                    title = stringResource(R.string.share_user_title),
                    selected = picked,
                    onBack = {},
                    onConfirm = {},
                )
            }
        }
        uncheckFirstPinnedContact(index = 2)
    }

    /** Removing a pick far down Selected keeps neighboring picks within reach in New Group. */
    @Test fun newGroupKeepsPositionInSelected() = checkSelectedScroll(newGroup = true)

    /** Share user and Add members share the same Selected list. */
    @Test fun contactPickerKeepsPositionInSelected() = checkSelectedScroll(newGroup = false)

    /** New Group keeps its search field visible and the result in place while toggling. */
    @Test fun newGroupChecksANameResultInPlace() = checkNameSearch(Picker.NewGroup)

    /** Selecting multiple members can continue from the same name results. */
    @Test fun addMembersChecksANameResultInPlace() = checkNameSearch(Picker.AddMembers)

    /** Sharing several profiles keeps the current search visible after selecting a result. */
    @Test fun shareUserChecksANameResultInPlace() = checkNameSearch(Picker.ShareUser)

    /** Pinning the first visible New Group result leaves its neighbor where it was. */
    @Test fun newGroupKeepsTheNextBrowseRowInPlaceWhenTheTopRowIsPicked() = checkBrowsePosition(Picker.NewGroup)

    /** Add members preserves the directory position when a row moves into the pinned picks. */
    @Test fun addMembersKeepsTheNextBrowseRowInPlaceWhenTheTopRowIsPicked() = checkBrowsePosition(Picker.AddMembers)

    /** Share user preserves the directory position while keeping the selected contact pinned. */
    @Test fun shareUserKeepsTheNextBrowseRowInPlaceWhenTheTopRowIsPicked() = checkBrowsePosition(Picker.ShareUser)

    /** Check and uncheck at a scrolled position to catch both query clearing and scroll resets. */
    private fun checkNameSearch(picker: Picker) {
        val picked = showLongPicker(picker)
        val search = composeRule.onNode(hasSetTextAction())
        search.performTextReplacement("Picker contact")
        // Both lists have a filter slot and a heading above the search results.
        composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(11)
        val name = visibleBrowseNames().first()
        val row = composeRule.onNodeWithText(name)
        val offset = rowTopInRoot(name)
        if (picker == Picker.NewGroup) {
            composeRule.onRoot().captureRoboImage("src/test/snapshots/new_group_scrolled_name_search_amoled.png")
        }

        row.performClick()

        if (picker == Picker.NewGroup) {
            composeRule.onRoot().captureRoboImage("src/test/snapshots/new_group_scrolled_name_pick_amoled.png")
        }
        search.assertIsDisplayed().assertTextEquals("Picker contact")
        row.assertIsDisplayed().assertIsSelected()
        assertEquals(offset, rowTopInRoot(name), 0.5f)
        composeRule.runOnIdle { assertEquals(name, picked.last().displayName) }
        row.performClick()
        search.assertIsDisplayed().assertTextEquals("Picker contact")
        row.assertIsNotSelected()
        assertEquals(offset, rowTopInRoot(name), 0.5f)
        row.performClick()
        search.performTextReplacement("")
        assertEquals(name, visibleBrowseNames().first())
        row.assertIsDisplayed().assertIsSelected()
    }

    /** Clearing from the first page must not anchor the list to the old Contacts heading. */
    @Test fun shareUserShowsPicksFirstAfterClearingAnUnscrolledSearch() {
        showLongPicker(Picker.ShareUser)
        val search = composeRule.onNode(hasSetTextAction())
        search.performTextReplacement("Picker contact")
        val name = visibleBrowseNames()[2]
        composeRule.onNodeWithText(name).performClick()
        search.performTextReplacement("")
        assertEquals(name, visibleBrowseNames().first())
        composeRule.onNodeWithText(name).assertIsSelected().assertIsDisplayed()
    }

    /** A first pick at the top of All stays visible above the remaining contacts. */
    @Test fun addMembersKeepsAnUnscrolledPickInView() {
        showLongPicker(Picker.AddMembers)
        val name = visibleBrowseNames()[2]
        composeRule.onNodeWithText(name).performClick()
        assertEquals(name, visibleBrowseNames().first())
        composeRule.onNodeWithText(name).assertIsSelected().assertIsDisplayed()
    }

    /** Use a stable neighbor to measure the viewport after the first row leaves the directory. */
    private fun checkBrowsePosition(picker: Picker) {
        showLongPicker(picker)
        val list = composeRule.onNode(hasScrollToIndexAction())
        list.performScrollToIndex(12)
        val (first, next) = visibleBrowseNames()
        val offset = rowTopInRoot(next)

        composeRule.onNodeWithText(first).performTouchInput { click() }

        composeRule.onNodeWithText(next).assertIsDisplayed()
        assertEquals(offset, rowTopInRoot(next), 0.5f)
        list.performScrollToIndex(0)
        composeRule.onNodeWithText(first).assertIsDisplayed().assertIsSelected()
    }

    /** Seed enough locally resolved contacts to scroll without any network results. */
    private fun showLongPicker(picker: Picker): SnapshotStateList<RecipientSearch.Candidate> {
        val contacts = List(35) { index -> "picker-$index" to (index + 200).toString(16).padStart(64, '0') }
        val profiles =
            contacts
                .mapIndexed { index, (_, hex) ->
                    val name = "Picker contact $index"
                    hex to profile(name, name)
                }.toMap()
                .toMutableMap()
        val app = appStateWithDirectChats(*contacts.toTypedArray(), profiles = profiles).withGroupReviewActorNpub()
        val picked = mutableStateListOf<RecipientSearch.Candidate>()
        val reviewGroup =
            if (picker == Picker.AddMembers) {
                MemberReviewGroup("group", "Group", colorSeed = "group")
            } else {
                null
            }
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                if (picker == Picker.NewGroup) {
                    NewGroupRecipientPickerScreen(app, picked, onBack = {}, onConfirm = {})
                } else {
                    ContactPickerScreen(
                        appState = app,
                        title = if (picker == Picker.AddMembers) "Add members" else "Share user",
                        selected = picked,
                        onBack = {},
                        onConfirm = {},
                        reviewGroup = reviewGroup,
                    )
                }
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { visibleBrowseNames().isNotEmpty() }
        return picked
    }

    /** Ignore retained off-screen rows and order the remaining contacts by viewport position. */
    private fun visibleBrowseNames(): List<String> =
        composeRule
            .onAllNodes(hasClickAction() and hasText("Picker contact ", substring = true))
            .fetchSemanticsNodes()
            .filter { it.boundsInRoot.height > 0f }
            .sortedBy { it.boundsInRoot.top }
            .map { node -> node.config[SemanticsProperties.Text].first { it.text.startsWith("Picker contact ") }.text }

    /** Include movement of the list itself when the selection filter appears or disappears. */
    private fun rowTopInRoot(name: String): Float {
        val node = composeRule.onNodeWithText(name).fetchSemanticsNode()
        return node.boundsInRoot.top
    }

    private enum class Picker { NewGroup, AddMembers, ShareUser }

    /** Remove a visible pick below the first screen and check the adjacent one without scrolling again. */
    private fun checkSelectedScroll(newGroup: Boolean) {
        val app = appWithPopulatedBrowse()
        val picked = mutableStateListOf<RecipientSearch.Candidate>()
        repeat(40) { index ->
            val hex = (index + 100).toString(16).padStart(64, '0')
            picked.add(RecipientSearch.Candidate(hex, "Person $index", ""))
        }
        composeRule.setContent {
            ShotsTheme {
                if (newGroup) {
                    NewGroupRecipientPickerScreen(app, picked, onBack = {}, onConfirm = {})
                } else {
                    ContactPickerScreen(appState = app, title = "Share", selected = picked, onBack = {}, onConfirm = {})
                }
            }
        }
        val picker = if (newGroup) "new_group" else "contact_picker"
        composeRule.onNodeWithTag("$picker.filter.selected").performClick()
        composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(if (newGroup) 21 else 20)
        composeRule.onNodeWithText("Person 20").assertIsDisplayed()
        composeRule.onNodeWithText("Person 19").assertIsSelected().performClick()
        composeRule.onNodeWithText("Person 20").assertIsSelected().assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(39, picked.size) }
    }

    /** Checking a name in Share User must not freeze the directory's follow badge. */
    @Test fun shareUserRefreshesCheckedNameStatus() = checkLiveSearchFollow(Picker.ShareUser)

    /** Keep the spoken status in Add Members in sync while the search remains active. */
    @Test fun addMembersRefreshesCheckedNameStatus() = checkLiveSearchFollow(Picker.AddMembers)

    /** New Group must drop the old follow subtitle as well as its checked row's badge. */
    @Test fun newGroupRefreshesCheckedNameStatus() = checkLiveSearchFollow(Picker.NewGroup)

    /** The account list can refresh independently of a search result that still reports a follow. */
    private fun checkLiveSearchFollow(picker: Picker) {
        val app = appWithContactOutsideBrowse()
        val picked = mutableStateListOf<RecipientSearch.Candidate>()
        val source =
            RecordingRecipientSearchSource { listOf(searchRow(REVIEW_FIRST_MEMBER_HEX, "Maya", followed = true)) }
        val current = FollowedPeople.of(listOf(REVIEW_FIRST_MEMBER_HEX), null, app.activeAccountRef)
        val follows = mutableStateOf(current)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val label = context.getString(R.string.user_search_you_follow)
        val youFollow = hasStateDescription(label)
        val group = if (picker == Picker.AddMembers) MemberReviewGroup("group", "Group", colorSeed = "group") else null
        composeRule.setContent {
            ShotsTheme {
                CompositionLocalProvider(
                    LocalFollowedPeople provides follows.value,
                    LocalRecipientSearchSource provides source,
                ) {
                    if (picker == Picker.NewGroup) {
                        NewGroupRecipientPickerScreen(app, picked, onBack = {}, onConfirm = {})
                    } else {
                        ContactPickerScreen(app, "Contacts", picked, {}, {}, reviewGroup = group)
                    }
                }
            }
        }
        val search = composeRule.onNode(hasSetTextAction())
        search.performTextReplacement("May")
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("Maya").fetchSemanticsNodes().isNotEmpty()
        }
        val row = composeRule.onNodeWithText("Maya")
        row.performClick()
        val badge = composeRule.onNodeWithTag(FOLLOWED_PERSON_BADGE_TEST_TAG, useUnmergedTree = true)
        row.assertIsSelected().assert(youFollow)
        badge.assertIsDisplayed()
        composeRule.runOnIdle { follows.value = FollowedPeople.of(emptyList(), null, app.activeAccountRef) }
        row.assertIsSelected().assert(!youFollow)
        badge.assertDoesNotExist()
        composeRule.onNodeWithText(label, useUnmergedTree = true).assertDoesNotExist()
        search.assertTextEquals("May")
        composeRule.runOnIdle { follows.value = current }
        row.assertIsSelected().assert(youFollow)
        badge.assertIsDisplayed()
    }

    /** A search result can identify a follow before the account-wide list has loaded. */
    @Test fun checkedContactKeepsKnownFollowUntilTheFirstSnapshot() {
        val app = appWithContactOutsideBrowse()
        val maya =
            RecipientSearch.Candidate(REVIEW_FIRST_MEMBER_HEX, "Maya", REVIEW_FIRST_MEMBER_NPUB, isFollowing = true)
        val picked = mutableStateListOf(maya)
        val follows = mutableStateOf(FollowedPeople.None)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val youFollow = hasStateDescription(context.getString(R.string.user_search_you_follow))
        composeRule.setContent {
            ShotsTheme {
                CompositionLocalProvider(LocalFollowedPeople provides follows.value) {
                    ContactPickerScreen(appState = app, title = "Share", selected = picked, onBack = {}, onConfirm = {})
                }
            }
        }
        val row = composeRule.onNodeWithText("Maya")
        row.assertIsSelected().assert(youFollow)
        val badge = composeRule.onNodeWithTag(FOLLOWED_PERSON_BADGE_TEST_TAG, useUnmergedTree = true)
        badge.assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/share_user_pending_follow_list.png")
        composeRule.runOnIdle { follows.value = FollowedPeople.of(emptyList(), null, app.activeAccountRef) }
        row.assertIsSelected().assert(!youFollow)
        badge.assertDoesNotExist()
    }

    /** A checked New Group row drops the spoken follow status when the account unfollows the person. */
    @Test fun checkedNewGroupContactUsesLiveFollowStatus() {
        val app = appWithContactOutsideBrowse()
        val maya =
            RecipientSearch.Candidate(REVIEW_FIRST_MEMBER_HEX, "Maya", REVIEW_FIRST_MEMBER_NPUB, isFollowing = true)
        val picked = mutableStateListOf(maya)
        val current = FollowedPeople.of(listOf(maya.accountIdHex), null, app.activeAccountRef)
        val follows = mutableStateOf(current)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val youFollow = hasStateDescription(context.getString(R.string.user_search_you_follow))
        composeRule.setContent {
            ShotsTheme {
                CompositionLocalProvider(LocalFollowedPeople provides follows.value) {
                    NewGroupRecipientPickerScreen(app, picked, onBack = {}, onConfirm = {})
                }
            }
        }
        val row = composeRule.onNodeWithText("Maya")
        row.assertIsSelected().assert(youFollow)
        composeRule.runOnIdle { follows.value = FollowedPeople.of(emptyList(), null, app.activeAccountRef) }
        row.assertIsSelected().assert(!youFollow)
    }

    /** Puts Maya below a full screen of browse contacts. */
    private fun appWithPopulatedBrowse() =
        appStateWithDirectChats(
            *Array(20) { index -> "guest-$index" to (index + 1).toString(16).padStart(64, '0') },
            "maya" to REVIEW_FIRST_MEMBER_HEX,
            profiles = mutableMapOf(REVIEW_FIRST_MEMBER_HEX to profile("Maya")),
        ).withGroupReviewActorNpub()

    /** Seeds the latest pick above the earlier one in both pickers. */
    private fun twoPickedContacts() =
        mutableStateListOf(
            RecipientSearch.Candidate(REVIEW_SECOND_MEMBER_HEX, "Morgan", REVIEW_SECOND_MEMBER_NPUB),
            RecipientSearch.Candidate(REVIEW_FIRST_MEMBER_HEX, "Maya", REVIEW_FIRST_MEMBER_NPUB),
        )

    /** Makes the removed row the scroll anchor and confirms the remaining pick stays on screen. */
    private fun uncheckFirstPinnedContact(index: Int) {
        composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(index)
        composeRule
            .onNodeWithText("Maya")
            .assertIsSelected()
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithText("Morgan").assertIsSelected().assertIsDisplayed()
    }

    /** Makes Maya resolvable by public key without listing her among recent contacts. */
    private fun appWithContactOutsideBrowse() =
        emptyAppState(
            profiles = mutableMapOf(REVIEW_FIRST_MEMBER_HEX to profile("Maya", "Maya")),
            accountIdHex = { ref -> REVIEW_FIRST_MEMBER_HEX.takeIf { ref == REVIEW_FIRST_MEMBER_NPUB } },
        ).also { app ->
            app.withGroupReviewActorNpub()
            app.profiles.npubs.put(REVIEW_FIRST_MEMBER_HEX, REVIEW_FIRST_MEMBER_NPUB)
        }

    /** Supplies a known key for the paste action and clears the clipboard after the test. */
    private fun withKeyOnClipboard(test: () -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("Contact", REVIEW_FIRST_MEMBER_NPUB))
        try {
            test()
        } finally {
            clipboard.clearPrimaryClip()
        }
    }

    /** Pastes from the clipboard through the picker's visible action. */
    private fun paste() {
        composeRule.onNodeWithContentDescription("Paste").performClick()
    }

    /** Checks that Maya appears once, with her key visible and the row checked. */
    private fun assertContactChecked() {
        composeRule.onAllNodesWithText("Maya").assertCountEquals(1)
        composeRule.onNodeWithText("Maya").assertIsSelected().assertIsDisplayed()
        composeRule.onNodeWithText(shortKey, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("No matches").assertDoesNotExist()
    }
}
