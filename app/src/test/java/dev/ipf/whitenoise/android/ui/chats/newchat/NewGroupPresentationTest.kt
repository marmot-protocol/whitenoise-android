package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Actual presentation controls and saved form state, independent of native mutation success. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class NewGroupPresentationTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val person =
        GroupCreationPerson(
            RecipientSearch.Candidate("b".repeat(64), "Ada", "npub1ada"),
            "npub1…ada",
            null,
        )

    /** The explicit solo action remains reachable with no selected or discovered people. */
    @Test fun emptyPickerOffersSoloCreate() {
        var confirms = 0
        picker(emptyList(), emptyList(), confirm = { confirms++ })
        composeRule.onNodeWithText(context.getString(R.string.group_create_solo)).assertIsDisplayed().performClick()
        assertEquals(1, confirms)
    }

    /** Tap toggles selection while the native long-press opens profile without also selecting. */
    @Test fun nativePersonTapAndLongPressRemainDistinct() {
        var selections = 0
        var profiles = 0
        var profileBounds: Rect? = null
        picker(listOf(person), emptyList(), toggle = { selections++ }, profile = { profiles++ }, profileOrigin = {
            profileBounds =
                it
        })
        val row = composeRule.onNodeWithTag("new_group.person.${person.candidate.accountIdHex}")
        row.performTouchInput { longClick() }
        assertEquals(1, profiles)
        val activated = row.fetchSemanticsNode().boundsInRoot
        assertEquals(activated.size, profileBounds?.size)
        assertTrue(profileBounds?.isEmpty == false)
        assertEquals(0, selections)
        row.performClick()
        assertEquals(1, selections)
    }

    /** Selected (N) lists only the picked people, and unchecking one there dispatches the same toggle. */
    @Test fun selectedFilterListsOnlyPickedPeople() {
        val other = GroupCreationPerson(RecipientSearch.Candidate("c".repeat(64), "Grace", "npub1grace"), null, null)
        var toggled: RecipientSearch.Candidate? = null
        picker(listOf(person, other), listOf(person), toggle = { toggled = it })
        composeRule.onNodeWithTag("new_group.person.${other.candidate.accountIdHex}").assertIsDisplayed()
        composeRule.onNodeWithTag("new_group.continue").assertTextContains("(1)", substring = true)
        composeRule.onNodeWithTag("new_group.filter.selected").performClick()
        composeRule.onNodeWithTag("new_group.person.${other.candidate.accountIdHex}").assertDoesNotExist()
        composeRule
            .onNodeWithTag("new_group.person.${person.candidate.accountIdHex}")
            .assertIsSelected()
            .performClick()
        assertEquals(person.candidate, toggled)
        composeRule.onNodeWithTag("new_group.filter.all").performClick()
        composeRule.onNodeWithTag("new_group.person.${other.candidate.accountIdHex}").assertIsDisplayed()
    }

    /** Emptying the selection from Selected (N) returns to All for good, so the next pick keeps the whole list. */
    @Test fun emptiedSelectionReturnsToAllForTheNextPick() {
        val other = GroupCreationPerson(RecipientSearch.Candidate("c".repeat(64), "Grace", "npub1grace"), null, null)
        val people = listOf(person, other)
        val selected = mutableStateListOf(person)
        val query = TextFieldState()
        val toggle = { candidate: RecipientSearch.Candidate ->
            val picked = people.first { it.candidate == candidate }
            if (!selected.remove(picked)) selected.add(picked)
        }
        composeRule.setContent {
            WhiteNoiseTheme {
                NewGroupRecipientContent(
                    query,
                    people,
                    selected.toList(),
                    false,
                    false,
                    false,
                    NewGroupRecipientActions({}, {}, {}, {}, {}, { toggle(it) }, { _, _ -> }),
                    isValidNpub = { true },
                )
            }
        }
        composeRule.onNodeWithTag("new_group.filter.selected").performClick()
        composeRule.onNodeWithTag("new_group.person.${person.candidate.accountIdHex}").performClick()
        composeRule.onNodeWithTag("new_group.filter.all").assertDoesNotExist()
        composeRule.onNodeWithTag("new_group.person.${other.candidate.accountIdHex}").performClick()
        composeRule.onNodeWithTag("new_group.filter.all").assertIsSelected()
        composeRule.onNodeWithTag("new_group.person.${person.candidate.accountIdHex}").assertIsDisplayed()
        composeRule.onNodeWithTag("new_group.filter.selected").performClick()
        query.edit { replace(0, length, "Gr") }
        composeRule.onNodeWithTag("new_group.filter.all").assertIsSelected()
    }

    /** Partial network discovery keeps real available rows and exposes a retry action. */
    @Test fun partialDiscoveryKeepsPeopleAndRetry() {
        var retries = 0
        picker(listOf(person), emptyList(), incomplete = true, retry = { retries++ })
        composeRule.onNodeWithTag("new_group.person.${person.candidate.accountIdHex}").assertIsDisplayed()
        composeRule.onNodeWithTag("new_group.retry").performClick()
        assertEquals(1, retries)
    }

    /** HTTPS failure remains visible beside ordinary directory rows, with an independent retry action. */
    @Test fun failedAddressLookupKeepsPeopleAndRetry() {
        var retries = 0
        picker(listOf(person), emptyList(), addressFailed = true, retry = { retries++ })
        composeRule.onNodeWithTag("new_group.person.${person.candidate.accountIdHex}").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.user_search_address_unverified)).assertIsDisplayed()
        composeRule.onNodeWithTag("address.retry").performClick()
        assertEquals(1, retries)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun descriptionGrowsWhenTextWrapsAndShrinksWhenCleared() {
        setup(NewGroupDraft(), presentation())
        composeRule.onNodeWithTag("group_setup.customize").performClick()
        val description = composeRule.onNodeWithTag("group_setup.description")
        val emptyHeight = description.fetchSemanticsNode().size.height
        val nameHeight =
            composeRule
                .onNodeWithTag("group_setup.name")
                .fetchSemanticsNode()
                .size.height
        assertEquals(nameHeight.toDouble(), emptyHeight.toDouble(), 2.0)

        val longText = "A place to plan weekend trips and share photos. ".repeat(3).trimEnd()
        description.performTextInput(longText)
        description.assertTextContains(longText)
        assertTrue(description.fetchSemanticsNode().size.height > emptyHeight)

        val fiveLines = "One\nTwo\nThree\nFour\nFive"
        description.performTextReplacement(fiveLines)
        val fiveLineHeight = description.fetchSemanticsNode().size.height
        val sixLines = "$fiveLines\nSix"
        description.performTextReplacement(sixLines)
        val sixLineHeight = description.fetchSemanticsNode().size.height
        assertTrue(sixLineHeight > fiveLineHeight)

        description.performTextReplacement("$sixLines\nSeven")
        description.assertTextContains("$sixLines\nSeven")
        assertEquals(sixLineHeight, description.fetchSemanticsNode().size.height)

        description.performTextReplacement("")
        assertEquals(emptyHeight, description.fetchSemanticsNode().size.height)
    }

    /** Native image preparation disables photo and creation while surfacing the real work state. */
    @Test fun preparingPhotoLocksCompetingActions() {
        setup(NewGroupDraft(), presentation(preparing = true, editable = false, enabled = false))
        composeRule.onNodeWithTag("group_setup.customize").performClick()
        composeRule.onNodeWithTag("group_setup.photoAction").assertIsNotEnabled()
        composeRule.onNodeWithTag("group_setup.create").assertIsNotEnabled()
        composeRule.onNodeWithText(context.getString(R.string.group_preparing_photo)).assertIsDisplayed()
    }

    /** Setup shows the selected identity immediately so it can be checked before creating the group. */
    @Test fun selectedRosterIsVisibleBeforeCreatingTheGroup() {
        setup(NewGroupDraft(TextFieldState("Plans")), presentation().copy(members = listOf(person)))
        composeRule.onNodeWithText("Ada").assertIsDisplayed()
        composeRule.onNodeWithText("npub1…ada").assertIsDisplayed()
        composeRule.onNodeWithTag("group_setup.create").assertIsEnabled()
    }

    /** An image that needs reselection after setup opens reveals the action that fixes it. */
    @Test fun latePhotoReselectionRevealsThePhotoAction() {
        val draft = NewGroupDraft()
        setup(draft, presentation().copy(members = listOf(person)))
        val photo = composeRule.onNodeWithTag("group_setup.photoAction")
        photo.assertDoesNotExist()

        composeRule.runOnIdle { draft.imageNeedsReselection = true }

        photo.assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.group_photo_reselect)).assertIsDisplayed()
        val member = composeRule.onNodeWithText("Ada").assertIsDisplayed()
        assertTrue(photo.getUnclippedBoundsInRoot().bottom < member.getUnclippedBoundsInRoot().top)
    }

    /** Accepted canonical creation locks both fields and keeps Open chat rather than a second create action. */
    @Test fun canonicalRecoveryHasLockedFieldsAndOpenAction() {
        val draft = NewGroupDraft(retryGroupIdHex = "canonical")
        setup(draft, presentation(editable = false))
        composeRule.onNodeWithTag("group_setup.name").assertIsNotEnabled()
        composeRule.onNodeWithTag("group_setup.customize").performClick()
        composeRule.onNodeWithTag("group_setup.description").assertIsNotEnabled()
        composeRule.onNodeWithTag("group_setup.create").assertIsEnabled()
        composeRule.onNodeWithText(context.getString(R.string.new_message_open_chat)).assertIsDisplayed()
    }

    /** Targeted recovery names the captured public identity and keeps independent retry/edit actions. */
    @Test fun recipientFailureOffersRemovalRetryAndEdit() {
        val actions = mutableListOf<String>()
        composeRule.setContent {
            WhiteNoiseTheme {
                NewGroupSetupContent(
                    NewGroupDraft(TextFieldState("Plans")),
                    presentation().copy(
                        members = listOf(person),
                        error = "Missing messaging setup",
                        recoveryRecipient = "Ada · npub1…ada",
                        hasUnacceptedFailure = true,
                    ),
                    NewGroupSetupActions(
                        { actions += "edit" },
                        { actions += "retry" },
                        {},
                        {},
                        {},
                        { actions += "remove" },
                    ),
                )
            }
        }
        composeRule.onNodeWithText("Ada · npub1…ada").assertIsDisplayed()
        composeRule.onNodeWithTag("group_setup.removeFailedRecipient").performClick()
        composeRule.onNodeWithTag("group_setup.editMembers").performClick()
        composeRule.onNodeWithText(context.getString(R.string.retry)).performClick()
        assertEquals(listOf("remove", "edit", "retry"), actions)
    }

    /** After removal of the last invitee, the user must choose the explicitly labeled solo action. */
    @Test fun emptySetupRequiresExplicitSoloAction() {
        setup(NewGroupDraft(TextFieldState("Notes")), presentation())
        composeRule.onNodeWithText(context.getString(R.string.group_create_solo)).assertIsDisplayed()
        composeRule.onNodeWithTag("group_setup.removeFailedRecipient").assertDoesNotExist()
    }

    /** Unsupported attribution never renders a removal button, and accepted groups suppress the whole panel. */
    @Test fun unknownFailureOffersOnlyHonestManualRecovery() {
        setup(NewGroupDraft(), presentation().copy(hasUnacceptedFailure = true, error = "Try again"))
        composeRule.onNodeWithText(context.getString(R.string.group_create_unattributed_failure)).assertIsDisplayed()
        composeRule.onNodeWithTag("group_setup.editMembers").assertIsDisplayed()
        composeRule.onNodeWithTag("group_setup.removeFailedRecipient").assertDoesNotExist()
    }

    /** Restoring a draft retains text/selection/timer/canonical identity but never serializes prepared image bytes. */
    @Test fun restorationRetainsAuthoredStateAndRequiresPhotoReselection() {
        val restoration = StateRestorationTester(composeRule)
        lateinit var current: NewGroupDraft
        restoration.setContent {
            current = rememberNewGroupDraft()
            WhiteNoiseTheme {
                NewGroupSetupContent(current, presentation(), NewGroupSetupActions({}, {}, {}, {}, {}))
            }
        }
        composeRule.runOnIdle {
            current.name.edit {
                append("Team 😀")
                selection = TextRange(0, 4)
            }
            current.description.edit {
                append("Private plans")
                selection = TextRange(2, 7)
            }
            current.retentionSecs = 3600
            current.imageDraft = ImageUploadDraft(byteArrayOf(1, 2), "image/png", null, null, null)
            current.createRequestToken = 8
        }
        restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle {
            assertEquals("Team 😀", current.name.text.toString())
            assertEquals(TextRange(0, 4), current.name.selection)
            assertEquals("Private plans", current.description.text.toString())
            assertEquals(TextRange(2, 7), current.description.selection)
            assertEquals(3600L, current.retentionSecs)
            assertNull(current.retryGroupIdHex)
            assertEquals(8L, current.createRequestToken)
            assertNull(current.imageDraft)
            assertTrue(current.imageNeedsReselection)
        }
    }

    /** A fresh setup draft is seeded once, while restored one-off choices remain authoritative. */
    @Test fun accountDefaultSeedsFreshDraftWithoutOverwritingRestoredChoice() {
        val restoration = StateRestorationTester(composeRule)
        lateinit var current: NewGroupDraft
        val accountDefault = mutableLongStateOf(604_800L)
        restoration.setContent {
            current = rememberNewGroupDraft(initialRetentionSeconds = accountDefault.longValue)
        }
        composeRule.runOnIdle {
            assertEquals(604_800L, current.retentionSecs)
            current.retentionSecs = 3_600L
            accountDefault.longValue = 86_400L
        }
        composeRule.runOnIdle { assertEquals(3_600L, current.retentionSecs) }
        restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle { assertEquals(3_600L, current.retentionSecs) }
    }

    /** Large text uses a scrolling form while the primary action retains a full minimum touch target. */
    @Test
    @Config(qualifiers = "en-w320dp-h480dp-mdpi")
    fun largeFontShortViewportKeepsCreateAndFieldsReachable() {
        val draft = NewGroupDraft()
        var timerClicks = 0
        composeRule.setContent {
            WhiteNoiseTheme(fontScale = 2f) {
                NewGroupSetupContent(draft, presentation(), NewGroupSetupActions({}, {}, {}, { timerClicks++ }, {}))
            }
        }
        val button = composeRule.onNodeWithTag("group_setup.create")
        button.assertIsDisplayed()
        val bounds = button.getUnclippedBoundsInRoot()
        assertTrue(bounds.bottom - bounds.top >= 48.dp)
        composeRule.onNodeWithTag("group_setup.name").performScrollTo().assertIsDisplayed()
        val form = composeRule.onNodeWithTag("group_setup.content")
        val timer = composeRule.onNodeWithText(context.getString(R.string.disappearing_messages))
        timer.assertDoesNotExist()
        form.performScrollToKey("group_setup.customize")
        composeRule.onNodeWithTag("group_setup.customize").performClick()
        form.performScrollToKey("group_setup.description")
        composeRule.onNodeWithTag("group_setup.description").assertIsDisplayed()
        form.performScrollToKey("group_setup.retention")
        timer.assertIsDisplayed().performClick()
        assertEquals(1, timerClicks)
        button.assertIsDisplayed()
    }

    /** Photo menu retains every real native acquisition path plus explicit removal. */
    @Test fun photoMenuDispatchesEachNativeEntry() {
        val actions = mutableListOf<String>()
        val expanded = mutableStateOf(true)
        composeRule.setContent {
            WhiteNoiseTheme {
                NewGroupPhotoMenu(
                    expanded.value,
                    true,
                    { expanded.value = false },
                    { actions += "photos" },
                    { actions += "files" },
                    { actions += "web" },
                    { actions += "emoji" },
                    { actions += "remove" },
                )
            }
        }
        listOf(
            R.string.choose_photos to "photos",
            R.string.choose_files to "files",
            R.string.find_web_image to "web",
            R.string.group_photo_emoji to "emoji",
            R.string.remove_photo to "remove",
        ).forEach { (label, expected) ->
            composeRule.runOnIdle { expanded.value = true }
            composeRule.onNodeWithText(context.getString(label)).performClick()
            composeRule.runOnIdle {
                assertEquals(expected, actions.last())
                assertFalse(expanded.value)
            }
        }
    }

    /** Renders the production picker with controlled native display-state projections and callback counters. */
    private fun picker(
        people: List<GroupCreationPerson>,
        selected: List<GroupCreationPerson>,
        incomplete: Boolean = false,
        confirm: () -> Unit = {},
        retry: () -> Unit = {},
        toggle: (RecipientSearch.Candidate) -> Unit = {},
        profile: (RecipientSearch.Candidate) -> Unit = {},
        addressFailed: Boolean = false,
        profileOrigin: (Rect?) -> Unit = {},
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                NewGroupRecipientContent(
                    TextFieldState(),
                    people,
                    selected,
                    false,
                    false,
                    incomplete,
                    NewGroupRecipientActions({}, confirm, {}, {}, retry, toggle, { candidate, origin ->
                        profile(candidate)
                        profileOrigin(origin)
                    }),
                    isValidNpub = { true },
                    addressLookupFailed = addressFailed,
                )
            }
        }
    }

    /** Shared setup fixture; it does not claim native publication/readiness from a rendered state. */
    private fun setup(
        draft: NewGroupDraft,
        state: NewGroupSetupPresentation,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme { NewGroupSetupContent(draft, state, NewGroupSetupActions({}, {}, {}, {}, {})) }
        }
    }

    /** Pure display fixture independent of the FFI operation owner. */
    private fun presentation(
        preparing: Boolean = false,
        editable: Boolean = true,
        enabled: Boolean = true,
    ) = NewGroupSetupPresentation(
        emptyList(),
        null,
        preparing,
        false,
        editable,
        enabled,
        false,
        null,
        null,
        "Off",
        false,
    )
}
