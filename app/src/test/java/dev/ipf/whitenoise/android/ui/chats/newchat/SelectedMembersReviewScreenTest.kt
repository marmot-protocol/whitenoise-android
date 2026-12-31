package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.SupportContact
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.OFFICIAL_VERIFIED_BADGE_COMPACT_TAG
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.automirrored.filled.Send
import dev.ipf.whitenoise.android.ui.icons.filled.Check
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en")
class SelectedMembersReviewScreenTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** The review badge follows the account ID even when someone else uses the same display name. */
    @Test fun officialAccountBadgeSurvivesReview() {
        val hex = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
        val state = appState { id -> SupportContact.NPUB.takeIf { id == hex } }
        val member = RecipientSearch.Candidate(hex, "White Noise Support", SupportContact.NPUB)
        val recipients = mutableStateListOf(member)
        composeRule.setUiOtherContent {
            SelectedMembersReviewScreen(
                members = recipients,
                appState = state,
                busy = false,
                onBack = {},
                onRemove = {},
                onConfirm = {},
                confirmIcon = Icons.Default.Check,
                confirmLabel = context.getString(R.string.add_member),
            )
        }
        val badge = composeRule.onNodeWithTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG, useUnmergedTree = true)
        badge.assertIsDisplayed()
        composeRule.runOnIdle { recipients[0] = member.copy(accountIdHex = "b".repeat(64)) }
        badge.assertDoesNotExist()
    }

    /** A member's name on the review screen replaces its placeholder once their profile resolves. */
    @Test
    fun reviewNameSwitchesOffTheFrozenPlaceholderWhenTheProfileResolves() {
        val state = appState()
        composeRule.setUiOtherContent {
            SelectedMembersReviewScreen(
                members = listOf(frozenPlaceholderMember),
                appState = state,
                busy = false,
                onBack = {},
                onRemove = {},
                onConfirm = {},
                confirmIcon = Icons.Default.Check,
                confirmLabel = context.getString(R.string.add_member),
            )
        }
        composeRule.onNodeWithText(frozenPlaceholderMember.displayName).assertIsDisplayed()
        state.setContactNickname(frozenPlaceholderMember.accountIdHex, "Camille Example")
        composeRule.onNodeWithText("Camille Example").assertIsDisplayed()
    }

    /** A pasted key can keep its identity after recreation and lose a private nickname when it is cleared. */
    @Test fun clearedNicknameDoesNotBecomeARealNameInSelectedGroup() {
        val state = appState()
        val id = frozenPlaceholderMember.accountIdHex
        val nickname = "Camille Example"
        state.setContactNickname(id, nickname)
        val selected = restoredRecipients(savedRecipient(state.resolvedRecipient(id))).single()
        assertEquals(nickname, groupPickerPerson(state, selected).candidate.displayName)

        state.setContactNickname(selected.accountIdHex, "")
        val updated = groupPickerPerson(state, selected).candidate
        assertNotEquals(nickname, updated.displayName)
        assertFalse(updated.displayNameIsRealName)
    }

    /** Review rows show each person's full identity and a large remove target. */
    @Test
    fun reviewShowsFullIdentityRowsAndLargeRemoveActions() {
        val removed = mutableListOf<RecipientSearch.Candidate>()
        var confirmed = false
        val state = appState()
        composeRule.setUiOtherContent {
            SelectedMembersReviewScreen(
                members = members,
                appState = state,
                busy = false,
                onBack = {},
                onRemove = { removed += it },
                onConfirm = { confirmed = true },
                confirmIcon = Icons.AutoMirrored.Filled.Send,
                confirmLabel = context.getString(R.string.send),
            )
        }
        composeRule.onNodeWithText(context.getString(R.string.review_selection)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).assertIsDisplayed()
        members.forEach { member ->
            composeRule
                .onNodeWithContentDescription(
                    context.getString(R.string.remove_member_named, member.displayName),
                ).performClick()
        }
        assertEquals(members, removed)

        composeRule.onNodeWithText(context.getString(R.string.send), substring = true).performClick()
        assertEquals(true, confirmed)
    }

    @Test fun busyReviewCannotConfirmOrRemoveMembers() {
        var removed = false
        var confirmed = false
        val state = appState()
        composeRule.setUiOtherContent {
            SelectedMembersReviewScreen(
                members = members,
                appState = state,
                busy = true,
                onBack = {},
                onRemove = { removed = true },
                onConfirm = { confirmed = true },
                confirmIcon = Icons.Default.Check,
                confirmLabel = context.getString(R.string.add_member),
            )
        }
        composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).assertIsNotEnabled().performClick()
        composeRule
            .onNodeWithContentDescription(
                context.getString(R.string.remove_member_named, members.first().displayName),
            ).assertIsNotEnabled()
            .performClick()
        assertEquals(false, confirmed)
        assertEquals(false, removed)
    }

    /** Invite roles start as Member and only the recipient the user picks changes role. */
    @Test fun inviteRolesDefaultToMemberAndChangeOnlyTheExplicitlyChosenRecipient() {
        val roles = mutableStateListOf<String>()
        var submitted = emptySet<String>()
        var removed = 0
        var confirmed = 0
        val state = appState()
        composeRule.setUiOtherContent {
            SelectedMembersReviewScreen(
                members = members,
                appState = state,
                busy = false,
                onBack = {},
                onRemove = {
                    removed += 1
                    roles.remove(it.accountIdHex)
                },
                onConfirm = {
                    confirmed += 1
                    submitted = roles.toSet()
                },
                confirmIcon = Icons.Default.Check,
                confirmLabel = context.getString(R.string.add_member),
                initialAdminIds = roles.toSet(),
                onInitialAdminChange = { member, admin ->
                    roles.remove(member.accountIdHex)
                    if (admin) roles.add(member.accountIdHex)
                },
            )
        }
        val adminLabel = context.getString(R.string.admin)
        composeRule.onNodeWithContentDescription("$adminLabel, ${members.first().displayName}").performClick()
        composeRule
            .onNodeWithContentDescription("$adminLabel, ${members.first().displayName}")
            .assertIsDisplayed()
            .assertIsOn()
        composeRule
            .onNodeWithContentDescription("$adminLabel, ${members.last().displayName}")
            .assertIsDisplayed()
            .assertIsOff()
        assertEquals(0, removed)
        assertEquals(0, confirmed)
        composeRule.onNodeWithText(context.getString(R.string.add_member), substring = true).performClick()
        assertEquals(setOf(members.first().accountIdHex), submitted)
        val removeLabel = context.getString(R.string.remove_member_named, members.first().displayName)
        composeRule.onNodeWithContentDescription(removeLabel).performClick()
        assertEquals(emptyList<String>(), roles.toList())
    }

    @Test fun busyRoleSwitchCannotChangePrivileges() {
        var changes = 0
        composeRule.setUiOtherContent {
            SelectedMembersReviewScreen(
                members = members,
                appState = appState(),
                busy = true,
                onBack = {},
                onRemove = {},
                onConfirm = {},
                confirmIcon = Icons.Default.Check,
                confirmLabel = context.getString(R.string.add_member),
                onInitialAdminChange = { _, _ -> changes += 1 },
            )
        }
        val adminLabel = context.getString(R.string.admin)
        composeRule
            .onNodeWithContentDescription("$adminLabel, ${members.first().displayName}")
            .assertIsNotEnabled()
            .performClick()
        composeRule
            .onNodeWithContentDescription("$adminLabel, ${members.last().displayName}")
            .assertIsNotEnabled()
            .assertIsOff()
        assertEquals(0, changes)
    }

    /** A nameless member's key title copies its key, while a human name that starts with npub1 stays plain (#3565). */
    @Test fun onlyAKeyTitleCopiesAndAHumanNpubNameStaysPlain() {
        val keys = mapOf("d".repeat(64) to NAMELESS_NPUB, "e".repeat(64) to HUMAN_NPUB)
        val state = appState(npubs = keys::get)
        val nameless = RecipientSearch.Candidate("d".repeat(64), NAMELESS_SHORT, NAMELESS_NPUB)
        val human = RecipientSearch.Candidate("e".repeat(64), "npub1fan club", HUMAN_NPUB)
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        composeRule.setUiOtherContent {
            SelectedMembersReviewScreen(
                members = listOf(nameless, human),
                appState = state,
                busy = false,
                onBack = {},
                onRemove = {},
                onConfirm = {},
                confirmIcon = Icons.AutoMirrored.Filled.Send,
                confirmLabel = context.getString(R.string.send),
            )
        }
        composeRule.waitUntil(5_000) { state.npubForDisplay("d".repeat(64)) == NAMELESS_NPUB }
        composeRule
            .onNode(hasText(NAMELESS_SHORT) and SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions), true)
            .performClick()
        assertEquals(
            NAMELESS_NPUB,
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString(),
        )
        val humanName = composeRule.onNodeWithText("npub1fan club", useUnmergedTree = true).fetchSemanticsNode()
        assertNull(humanName.config.getOrNull(SemanticsActions.CustomActions))
        assertEquals(listOf("npub1fan club"), humanName.config[SemanticsProperties.Text].map { it.text })
    }

    /** Builds an app state with alice as the active account. */
    private fun appState(npubs: (String) -> String? = { null }) =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { null },
            accounts = listOf(UiOtherFixtures.account("alice", "alice")),
            activeAccountRef = "alice",
            profileReader = { null },
            profileDisplayNameReader = { null },
            npubPresentationReader = { npubs(it) },
        )

    private companion object {
        const val NAMELESS_NPUB = "npub1qqqqqqqqqqqqqqqqqqqqqppppppppqqqqqqqqqqqqqqqqqqqqqqqkrvh2t"
        const val NAMELESS_SHORT = "npub1qqqqq...qqkrvh2t"
        const val HUMAN_NPUB = "npub1pppppppppppppppppppppzzzzzzzzppppppppppppppppppppppq4yh33n"
        val members =
            listOf(
                RecipientSearch.Candidate("a".repeat(64), "Alexandria Example", "npub1alexandria"),
                RecipientSearch.Candidate("b".repeat(64), "Benjamin Example", "npub1benjamin"),
            )

        // What the picker captures for a pasted npub whose profile hasn't loaded.
        val frozenPlaceholderMember =
            RecipientSearch.Candidate("c".repeat(64), "npub1camil…example", "npub1camilleexample")
    }
}
