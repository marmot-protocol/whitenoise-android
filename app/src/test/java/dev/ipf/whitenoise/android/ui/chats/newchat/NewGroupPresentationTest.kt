package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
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
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.setUiOtherContent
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
@Config(qualifiers = "en-w360dp-h1000dp-mdpi")
class NewGroupPresentationTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val person =
        NewMessagePerson(RecipientSearch.Candidate("b".repeat(64), "Ada", "npub1ada"), "npub1…ada", null)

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
        val other = NewMessagePerson(RecipientSearch.Candidate("c".repeat(64), "Grace", "npub1grace"), null, null)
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
        val other = NewMessagePerson(RecipientSearch.Candidate("c".repeat(64), "Grace", "npub1grace"), null, null)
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
                    RecipientLookupFeedback(),
                    NewGroupRecipientActions({}, {}, {}, {}, recipientLookupActions(), { toggle(it) }, { _, _ -> }),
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
        picker(
            listOf(person),
            emptyList(),
            query = "Ada",
            lookup = RecipientLookupFeedback(directoryIncomplete = true),
            lookupActions = recipientLookupActions(searchDirectory = { retries++ }),
        )
        composeRule.onNodeWithTag("new_group.person.${person.candidate.accountIdHex}").assertIsDisplayed()
        composeRule.onNodeWithTag("people.retry").performClick()
        assertEquals(1, retries)
    }

    /** HTTPS failure remains visible beside ordinary directory rows, with an independent retry action. */
    @Test fun failedAddressLookupKeepsPeopleAndRetry() {
        var retries = 0
        picker(
            listOf(person),
            emptyList(),
            query = "ada@example.com",
            lookup = RecipientLookupFeedback(addressFailed = true),
            lookupActions = recipientLookupActions(lookUpAddress = { retries++ }),
        )
        composeRule.onNodeWithTag("new_group.person.${person.candidate.accountIdHex}").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.user_search_address_unverified)).assertIsDisplayed()
        composeRule.onNodeWithTag("people.retry_address").performClick()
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

    /** Toggling a member's Admin switch updates the draft and exposes switch role and spoken label. */
    @Test fun initialAdminSwitchTogglesDraftAndExposesSwitchAccessibility() {
        val draft = NewGroupDraft(TextFieldState("Plans"))
        val members = listOf(person)
        composeRule.setContent {
            WhiteNoiseTheme {
                NewGroupSetupContent(
                    draft,
                    presentation().copy(members = members),
                    NewGroupSetupActions(
                        back = {},
                        create = {},
                        photo = {},
                        retention = {},
                        emoji = {},
                        setInitialAdmin = { hex, admin ->
                            draft.setInitialAdmin(members.map { it.candidate }, hex, admin, null)
                        },
                    ),
                )
            }
        }
        val label = "${context.getString(R.string.admin)}, Ada"
        composeRule
            .onNodeWithTag("group_setup.admin.${person.candidate.accountIdHex}", useUnmergedTree = true)
            .assertIsDisplayed()
        val toggle = composeRule.onNodeWithContentDescription(label)
        toggle
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assertIsOff()
            .performClick()
        toggle.assertIsOn()
        assertEquals(setOf(person.candidate.accountIdHex), draft.initialAdminIds)
        toggle.performClick()
        toggle.assertIsOff()
        assertTrue(draft.initialAdminIds.isEmpty())
    }

    /** Mixed-case and padded candidate hexes normalize cleanly when toggling initial co-admin status. */
    @Test fun initialAdminMatchesMixedCaseAndWhitespaceMemberHex() {
        val rawHex = "  ${"Ab".repeat(32)}  "
        val canonicalHex = "ab".repeat(32)
        val mixedPerson = NewMessagePerson(RecipientSearch.Candidate(rawHex, "Ada", "npub1ada"), "npub1…ada", null)
        val draft = NewGroupDraft(TextFieldState("Plans"))
        composeRule.setContent {
            WhiteNoiseTheme {
                NewGroupSetupContent(
                    draft,
                    presentation().copy(members = listOf(mixedPerson)),
                    NewGroupSetupActions(
                        back = {},
                        create = {},
                        photo = {},
                        retention = {},
                        emoji = {},
                        setInitialAdmin = { hex, admin ->
                            draft.setInitialAdmin(listOf(mixedPerson.candidate), hex, admin, null)
                        },
                    ),
                )
            }
        }
        val toggle = composeRule.onNodeWithContentDescription("${context.getString(R.string.admin)}, Ada")
        toggle.assertIsOff().performClick()
        toggle.assertIsOn()
        assertEquals(setOf(canonicalHex), draft.initialAdminIds)
    }

    /** Followed member rows retain relationship state, copyable key, and an independent Admin switch. */
    @Test fun followedMemberRowKeepsRelationshipStateAndIndependentAdminSwitch() {
        val draft = NewGroupDraft(TextFieldState("Plans"))
        val followed = FollowedPeople(setOf(person.candidate.accountIdHex))
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalFollowedPeople provides followed) {
                    NewGroupSetupContent(
                        draft,
                        presentation().copy(members = listOf(person)),
                        NewGroupSetupActions(
                            back = {},
                            create = {},
                            photo = {},
                            retention = {},
                            emoji = {},
                            setInitialAdmin = { hex, admin ->
                                draft.setInitialAdmin(listOf(person.candidate), hex, admin, null)
                            },
                        ),
                    )
                }
            }
        }
        composeRule
            .onNodeWithTag("new_group.person.${person.candidate.accountIdHex}")
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    context.getString(R.string.user_search_you_follow),
                ),
            )
        composeRule.onNodeWithText("npub1…ada", useUnmergedTree = true).assertIsDisplayed()
        val toggle = composeRule.onNodeWithContentDescription("${context.getString(R.string.admin)}, Ada")
        toggle.assertIsDisplayed().assertIsOff().performClick()
        toggle.assertIsOn()
    }

    /** The creator never renders a co-admin switch, while invited peers keep theirs. */
    @Test fun creatorCandidateOmitsInitialAdminSwitch() {
        val creatorHex = "a".repeat(64)
        val creator =
            NewMessagePerson(RecipientSearch.Candidate(creatorHex.uppercase(), "Carol", "npub1carol"), null, null)
        setup(
            NewGroupDraft(TextFieldState("Plans"), activeAccountIdHex = creatorHex),
            presentation().copy(members = listOf(creator, person), activeAccountIdHex = creatorHex),
        )
        composeRule.onNodeWithTag("group_setup.admin.${creator.candidate.accountIdHex}").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("${context.getString(R.string.admin)}, Carol").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("${context.getString(R.string.admin)}, Ada").assertIsDisplayed()
    }

    /** Admin switches disable whenever details are not editable (busy, preparing photo, or canonical retry). */
    @Test fun initialAdminSwitchDisabledWhenDetailsNotEditable() {
        val draft =
            NewGroupDraft(
                TextFieldState("Plans"),
                retryGroupIdHex = "canonical",
                initialAdminIds = setOf(person.candidate.accountIdHex),
            )
        setup(draft, presentation(editable = false).copy(members = listOf(person)))
        composeRule
            .onNodeWithContentDescription("${context.getString(R.string.admin)}, Ada")
            .assertIsDisplayed()
            .assertIsOn()
            .assertIsNotEnabled()
    }

    /** Flat-string draft saver preserves 0, 1, and 2+ initial co-admins alongside canonical retry IDs. */
    @Test fun restorationRetainsInitialAdminIdsAcrossZeroOneAndMultipleEntries() {
        val restoration = StateRestorationTester(composeRule)
        val ada = RecipientSearch.Candidate("b".repeat(64), "Ada", "npub1ada")
        val grace = RecipientSearch.Candidate("c".repeat(64), "Grace", "npub1grace")
        val members = listOf(ada, grace)
        lateinit var current: NewGroupDraft
        restoration.setContent {
            current = rememberNewGroupDraft(activeAccountIdHex = "a".repeat(64))
            WhiteNoiseTheme { NewGroupSetupContent(current, presentation(), NewGroupSetupActions({}, {}, {}, {}, {})) }
        }
        // 0 entries
        restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle { assertTrue(current.initialAdminIds.isEmpty()) }

        // 1 entry
        composeRule.runOnIdle { current.setInitialAdmin(members, ada.accountIdHex, true) }
        restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle { assertEquals(setOf(ada.accountIdHex), current.initialAdminIds) }

        // 2 entries + canonical retry
        composeRule.runOnIdle {
            current.setInitialAdmin(members, grace.accountIdHex, true)
            current.retryGroupIdHex = "canonical-group"
        }
        restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle {
            assertEquals(setOf(ada.accountIdHex, grace.accountIdHex), current.initialAdminIds)
            assertEquals("canonical-group", current.retryGroupIdHex)
            assertEquals("a".repeat(64), current.activeAccountIdHex)
        }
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
        composeRule.setUiOtherContent {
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
            WhiteNoiseTheme { NewGroupSetupContent(current, presentation(), NewGroupSetupActions({}, {}, {}, {}, {})) }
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
        restoration.setContent { current = rememberNewGroupDraft(initialRetentionSeconds = accountDefault.longValue) }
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
        composeRule.setUiOtherContent(fontScale = 2f) {
            NewGroupSetupContent(draft, presentation(), NewGroupSetupActions({}, {}, {}, { timerClicks++ }, {}))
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
        composeRule.setUiOtherContent {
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
        people: List<NewMessagePerson>,
        selected: List<NewMessagePerson>,
        confirm: () -> Unit = {},
        query: String = "",
        lookup: RecipientLookupFeedback = RecipientLookupFeedback(),
        lookupActions: RecipientLookupActions = recipientLookupActions(),
        toggle: (RecipientSearch.Candidate) -> Unit = {},
        profile: (RecipientSearch.Candidate) -> Unit = {},
        profileOrigin: (Rect?) -> Unit = {},
    ) {
        composeRule.setUiOtherContent {
            NewGroupRecipientContent(
                TextFieldState(query),
                people,
                selected,
                lookup,
                NewGroupRecipientActions({}, confirm, {}, {}, lookupActions, toggle, { candidate, origin ->
                    profile(candidate)
                    profileOrigin(origin)
                }),
                isValidNpub = { true },
            )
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
