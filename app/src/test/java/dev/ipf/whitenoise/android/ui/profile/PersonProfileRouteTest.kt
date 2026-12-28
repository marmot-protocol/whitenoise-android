package dev.ipf.whitenoise.android.ui.profile

import android.content.ClipboardManager
import android.content.Context
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.notifications.ProfileNotificationMode
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.profileNotificationOverrides
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.LocalReadyPeople
import dev.ipf.whitenoise.android.ui.common.READY_TO_CHAT_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.ReadyPeople
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.settings.publicKeyDisplayGroups
import dev.ipf.whitenoise.android.ui.settings.publicKeyShortForm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** Actual profile lookup/local contact owners and secure windows behind the new full-screen presentation. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class PersonProfileRouteTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val shown = mutableStateOf(true)
    private val readyPeople = mutableStateOf(ReadyPeople.None)
    private var dismissals = 0
    private val target = "aa".repeat(32)
    private val publicKey = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
    private val profile =
        UserProfileMetadataFfi(
            name = "Published name",
            displayName = null,
            about = "Public about",
            picture = null,
            banner = null,
            nip05 = null,
            lud16 = null,
        )

    /** The actual profile route writes the captured account's preference and returns to Contact settings. */
    @Test fun notificationRowOpensAndReturnsWithTheSavedSummary() {
        val app = show()
        composeRule.onNodeWithTag("person_profile.contact_settings").performScrollTo().performClick()
        composeRule.onNodeWithTag("person_profile.notifications").performScrollTo().performClick()
        composeRule.onNodeWithTag("profile_notifications.mute").performClick()
        composeRule.waitUntil(5_000) {
            app.profileNotificationOverrides.get("alice", target).mode == ProfileNotificationMode.MUTED
        }
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        composeRule.onNodeWithTag("person_profile.notifications").performScrollTo()
        composeRule.onNodeWithText("Muted").assertExists()
        assertEquals(ProfileNotificationMode.DEFAULT, app.profileNotificationOverrides.get("carol", target).mode)
    }

    /** Save writes only the viewer's private contact values and never replaces the published profile. */
    @Test fun privateSaveRetainsPublicMetadataAndCopyExcludesNotes() {
        val app = show()
        openPrivate()
        composeRule.onNodeWithTag("person_profile.nickname").performTextInput("Local name")
        composeRule.onNodeWithTag("person_profile.notes").performTextInput("Private contact note")
        composeRule.onNodeWithTag("person_profile.private_save").performClick()
        composeRule.waitUntil(5_000) { app.contactNickname(target) == "Local name" }
        assertEquals("Local name", app.contactNickname(target))
        assertEquals("Private contact note", app.contactNotes(target))
        assertEquals(profile, app.pendingProfileMetadata)
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        composeRule.onNodeWithTag("person_profile.copy_public_key").performScrollTo().performClick()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        assertEquals(
            publicKey,
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString(),
        )
        composeRule.onNodeWithText("Private contact note").assertDoesNotExist()
    }

    /** Contact settings cues nickname discovery on the profile root and reflects saved nickname/notes state (#5352). */
    @Test fun contactSettingsCueAndPrivateDetailsRowGuideNicknameFlow() {
        val app = show()
        val contactSettings = composeRule.onNodeWithTag("person_profile.contact_settings").performScrollTo()
        contactSettings.assert(
            SemanticsMatcher("Contact settings announces nickname cue") { node ->
                val texts =
                    node.config
                        .getOrNull(SemanticsProperties.Text)
                        .orEmpty()
                        .map { it.text }
                texts.contains(context.getString(R.string.profile_contact_settings_title)) &&
                    texts.contains(context.getString(R.string.profile_contact_settings_subtitle))
            },
        )
        contactSettings.performClick()
        composeRule
            .onNodeWithTag("person_profile.private_details")
            .performScrollTo()
            .assertTextEquals(context.getString(R.string.profile_add_nickname_and_notes))
            .performClick()
        composeRule
            .onNodeWithText(context.getString(R.string.profile_contact_name_hint), useUnmergedTree = true)
            .assertExists()
        composeRule.onNodeWithTag("person_profile.nickname").performTextInput("Local alias")
        composeRule.onNodeWithTag("person_profile.notes").performTextInput("Met at conference")
        composeRule.onNodeWithTag("person_profile.private_save").performClick()
        composeRule.waitUntil(5_000) { app.contactNickname(target) == "Local alias" }
        composeRule
            .onNodeWithTag("person_profile.private_details")
            .performScrollTo()
            .assertTextEquals(context.getString(R.string.profile_nickname_and_notes), "Local alias")
            .performClick()
        composeRule.onNodeWithTag("person_profile.nickname").performTextReplacement("")
        composeRule.onNodeWithTag("person_profile.private_save").performClick()
        composeRule.waitUntil(5_000) { app.contactNickname(target) == null }
        val privateDetailsRow = composeRule.onNodeWithTag("person_profile.private_details").performScrollTo()
        privateDetailsRow.assertTextEquals(
            context.getString(R.string.profile_nickname_and_notes),
            context.getString(R.string.profile_notes_saved),
        )
        privateDetailsRow.performClick()
        composeRule.onNodeWithTag("person_profile.notes").performTextReplacement("")
        composeRule.onNodeWithTag("person_profile.private_save").performClick()
        composeRule.waitUntil(5_000) { app.contactNotes(target) == null }
        composeRule
            .onNodeWithTag("person_profile.private_details")
            .performScrollTo()
            .assertTextEquals(context.getString(R.string.profile_add_nickname_and_notes))
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        composeRule.onNodeWithText("Published name").assertExists()
    }

    /** A named profile shows its key exactly once, as one copy button that starts short and expands (#3565). */
    @Test fun namedProfileShowsOneCompleteCopyableKey() {
        show()
        composeRule.onNodeWithTag("person_profile.name").assertExists()
        composeRule.onAllNodesWithTag("person_profile.full_public_key", useUnmergedTree = true).assertCountEquals(1)
        composeRule.onNodeWithTag("person_profile.copy_public_key.visual", useUnmergedTree = true).assertDoesNotExist()
        composeRule
            .onNodeWithTag("person_profile.full_public_key", useUnmergedTree = true)
            .assertTextEquals(publicKeyShortForm(publicKey))
        composeRule
            .onNodeWithTag("person_profile.copy_public_key")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Text, listOf(AnnotatedString(publicKey))))
            .assert(
                SemanticsMatcher("Copy public key action") {
                    it.config.getOrNull(SemanticsActions.OnClick)?.label == context.getString(R.string.copy_public_key)
                },
            )
    }

    /** Taps on the key text and on the copy glyph both copy the exact contiguous key, and the first one expands it. */
    @Test fun keyTextAndGlyphCopyTheContiguousKey() {
        show()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        composeRule.onNodeWithTag("person_profile.copy_public_key").performScrollTo()
        composeRule.onNodeWithTag("person_profile.full_public_key", useUnmergedTree = true).performClick()
        assertEquals(
            publicKey,
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString(),
        )
        composeRule
            .onNodeWithTag("person_profile.full_public_key", useUnmergedTree = true)
            .assertTextEquals(publicKeyDisplayGroups(publicKey).joinToString(" "))
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("", ""))
        composeRule.onNodeWithTag("person_profile.copy_public_key").performTouchInput {
            click(Offset(width - 24f, height / 2f))
        }
        assertEquals(
            publicKey,
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString(),
        )
        composeRule
            .onNodeWithTag("person_profile.copy_public_key")
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(R.string.copied)),
            )
    }

    /** A nameless profile keeps an accessible heading and its one expandable key, never a shortened key title. */
    @Test fun namelessProfileShowsTheCompleteKeyInsteadOfAShortenedTitle() {
        show(metadata = profile.copy(name = null))
        composeRule.onNodeWithTag("person_profile.name").assertDoesNotExist()
        val heading = composeRule.onNodeWithTag("person_profile.key_heading", useUnmergedTree = true)
        heading.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        val bounds = heading.getUnclippedBoundsInRoot()
        assertTrue("the heading has empty bounds", bounds.right > bounds.left && bounds.bottom > bounds.top)
        composeRule.onAllNodesWithTag("person_profile.full_public_key", useUnmergedTree = true).assertCountEquals(1)
        composeRule
            .onAllNodes(hasText(IdentityFormatter.short(publicKey, prefix = 12, suffix = 8)), useUnmergedTree = true)
            .assertCountEquals(0)
        val key = composeRule.onNodeWithTag("person_profile.copy_public_key")
        val plain = key.getUnclippedBoundsInRoot()
        composeRule.runOnIdle { readyPeople.value = ReadyPeople.of(listOf(target), null) }
        key.assertTextEquals(publicKey).assert(hasClickAction())
        key.assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                listOf(R.string.not_copied, R.string.friends_on_marmot_ready_label).joinToString(", ") {
                    context.getString(it)
                },
            ),
        )
        val ready = key.getUnclippedBoundsInRoot()
        assertEquals(plain.bottom - plain.top, ready.bottom - ready.top)
    }

    /** A generated heading keeps the key copy action, and the ready badge stays beside the heading. */
    @Test fun generatedHeadingRetainsTheKeyAndReadyStatus() {
        show(metadata = profile.copy(name = null), defaultPseudonym = "Quiet Otter")
        composeRule.onNodeWithText("Quiet Otter", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("person_profile.key_heading", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onAllNodesWithTag("person_profile.full_public_key", useUnmergedTree = true).assertCountEquals(1)
        composeRule.runOnIdle { readyPeople.value = ReadyPeople.of(listOf(target), null) }
        assertReadyBadgeOnHeading()
        openPrivate()
        composeRule.onNodeWithTag("person_profile.nickname").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")),
        )
        composeRule.onNodeWithText("Quiet Otter", useUnmergedTree = true).assertDoesNotExist()
    }

    /** A private nickname hides generated fallback copy and keeps the ready badge beside the nickname. */
    @Test fun nicknameOverGeneratedHeadingOmitsTheFallbackLine() {
        show(initialNickname = "Local name", metadata = profile.copy(name = null), defaultPseudonym = "Quiet Otter")
        composeRule.onNodeWithText("Local name", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText("Quiet Otter", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onAllNodesWithTag("person_profile.full_public_key", useUnmergedTree = true).assertCountEquals(1)
        composeRule.runOnIdle { readyPeople.value = ReadyPeople.of(listOf(target), null) }
        assertReadyBadgeOnHeading()
    }

    /** Exactly one ready badge renders, inside the name heading, while the key block carries no ready state. */
    private fun assertReadyBadgeOnHeading() {
        composeRule.onAllNodesWithTag(READY_TO_CHAT_TEST_TAG, useUnmergedTree = true).assertCountEquals(1)
        composeRule
            .onNode(
                hasTestTag(READY_TO_CHAT_TEST_TAG) and hasAnyAncestor(hasTestTag("person_profile.name")),
                useUnmergedTree = true,
            ).assertExists()
        composeRule.onNodeWithTag("person_profile.copy_public_key").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(R.string.not_copied)),
        )
    }

    /** Published profile metadata takes precedence over an already warmed default name. */
    @Test fun publishedNamePrecedesGeneratedHeading() {
        show(defaultPseudonym = "Quiet Otter")
        composeRule.onNodeWithText("Published name", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText("Quiet Otter", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun nicknameOverANamelessProfileOmitsTheKeyFallbackLine() {
        show(initialNickname = "Local name", metadata = profile.copy(name = null))
        composeRule.onNodeWithTag("person_profile.name").assertExists()
        composeRule.onNodeWithText("Local name", useUnmergedTree = true).assertExists()
        composeRule
            .onAllNodes(hasText(IdentityFormatter.short(publicKey, prefix = 12, suffix = 8)), useUnmergedTree = true)
            .assertCountEquals(0)
        composeRule.onAllNodesWithTag("person_profile.full_public_key", useUnmergedTree = true).assertCountEquals(1)
    }

    /** Closing and reopening before disposal never revives an earlier private editor's captured Save. */
    @Test fun privateEditorReopenRejectsThePreviousEntrySave() {
        val app = show()
        composeRule.onNodeWithTag("person_profile.contact_settings").performScrollTo().performClick()
        val open =
            composeRule
                .onNodeWithTag("person_profile.private_details")
                .performScrollTo()
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        openPrivate()
        composeRule.onNodeWithTag("person_profile.nickname").performTextInput("Old entry")
        val save =
            composeRule
                .onNodeWithTag("person_profile.private_save")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        val cancel =
            composeRule
                .onNodeWithTag("person_profile.private_cancel")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        composeRule.runOnIdle {
            cancel()
            open()
            save()
        }
        composeRule.waitForIdle()
        assertEquals(null, app.contactNickname(target))
        composeRule.onNodeWithTag("person_profile.nickname").performTextReplacement("New entry")
        composeRule.onNodeWithTag("person_profile.private_save").performClick()
        composeRule.waitUntil(5_000) { app.contactNickname(target) == "New entry" }
    }

    /** Cancel leaves the native local record unchanged, while explicit clearing restores the public display name. */
    @Test fun privateCancelAndClearRespectTheExistingLocalOwner() {
        val app = show(initialNickname = "Saved name")
        openPrivate()
        composeRule.onNodeWithTag("person_profile.nickname").performTextReplacement("Discard me")
        composeRule.onNodeWithTag("person_profile.private_cancel").performClick()
        assertEquals("Saved name", app.contactNickname(target))
        openPrivate()
        composeRule.onNodeWithTag("person_profile.nickname").performTextReplacement("")
        composeRule.onNodeWithTag("person_profile.private_save").performClick()
        composeRule.waitUntil(5_000) { app.contactNickname(target) == null }
        assertEquals(null, app.contactNickname(target))
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        composeRule.onNodeWithText("Published name").assertExists()
        assertEquals(profile, app.pendingProfileMetadata)
    }

    /** A captured Save cannot write a different viewer's contact record after account replacement. */
    @Test fun accountChangeRevokesAlreadyCapturedPrivateSave() {
        val app = show()
        openPrivate()
        composeRule.onNodeWithTag("person_profile.nickname").performTextInput("Wrong viewer")
        val save =
            composeRule
                .onNodeWithTag("person_profile.private_save")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        composeRule.runOnIdle {
            WhiteNoiseAppState::class.java
                .getDeclaredMethod("setActiveAccountRef", String::class.java)
                .apply { isAccessible = true }
                .invoke(app, "carol")
            save()
        }
        assertEquals(null, app.contactNickname(target))
        assertEquals(null, app.contactNotes(target))
        composeRule.waitForIdle()
        assertFalse(shown.value)
    }

    /** The profile and private editor both honor the caller's secure-window policy. */
    @Test fun privateDialogInheritsExplicitSecureProfilePolicy() {
        show()
        assertSecureWindow()
        openPrivate()
        assertSecureWindow()
    }

    /** The retained native normalizer collapses oversized/multiline nickname input at Save, not into public fields. */
    @Test fun savedNicknameUsesTheExistingEightyCharacterBound() {
        val app = show()
        openPrivate()
        composeRule.onNodeWithTag("person_profile.nickname").performTextInput("Long ".repeat(40))
        composeRule.onNodeWithTag("person_profile.private_save").performClick()
        composeRule.waitUntil(5_000) { app.contactNickname(target) != null }
        val nickname = checkNotNull(app.contactNickname(target))
        assertTrue(nickname.length <= 80)
        assertFalse(nickname.contains('\n'))
        assertEquals(profile, app.pendingProfileMetadata)
    }

    /** Back consumes ownership before Compose removes the window, so an old Message tap cannot start native timing. */
    @Test fun sameFrameBackRevokesCapturedMessage() {
        val app = show()
        val message =
            composeRule
                .onNode(hasClickAction() and hasAnyAncestor(hasTestTag(PROFILE_MESSAGE_ACTION_TAG)))
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        val back =
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.back))
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnIdle {
            back()
            message()
            assertTrue(shown.value)
            assertEquals(0, dismissals)
            assertFalse(app.hasActiveChatCreateOpenTiming())
        }
        composeRule.mainClock.advanceTimeBy(80)
        composeRule.runOnIdle {
            assertTrue(shown.value)
            assertEquals(0, dismissals)
        }
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.runOnIdle {
            assertFalse(shown.value)
            assertEquals(1, dismissals)
            assertFalse(app.hasActiveChatCreateOpenTiming())
        }
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.runOnIdle { assertEquals(1, dismissals) }
    }

    /** Start Group consumes this profile immediately; a captured same-frame Back cannot keep the route alive. */
    @Test fun sameFrameStartGroupRevokesCapturedPrivateSave() {
        val started = mutableListOf<RecipientSearch.Candidate>()
        val app = show(onStartGroup = { started += it })
        composeRule.onNodeWithTag("person_profile.groups_hub").performScrollTo().performClick()
        val start =
            composeRule
                .onNodeWithTag("person_profile.start_group")
                .performScrollTo()
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        val addToGroup =
            composeRule
                .onNodeWithTag("person_profile.add_to_group")
                .performScrollTo()
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        composeRule.runOnIdle {
            start()
            addToGroup()
            assertEquals(listOf(target), started.map { it.accountIdHex })
            assertEquals(null, app.contactNickname(target))
        }
        composeRule.onNodeWithTag(PROFILE_ADD_TO_GROUPS_CONTENT_TAG).assertDoesNotExist()
    }

    /** Opens the actual dialog action through Contact settings. */
    private fun openPrivate() {
        if (composeRule.onAllNodesWithTag("person_profile.contact_settings").fetchSemanticsNodes().isNotEmpty()) {
            composeRule.onNodeWithTag("person_profile.contact_settings").performScrollTo().performClick()
        }
        composeRule.onNodeWithTag("person_profile.private_details").performScrollTo().performClick()
    }

    /** Reads the latest real Android dialog window, not a composable-only security marker. */
    private fun assertSecureWindow() {
        composeRule.runOnIdle {
            assertTrue(
                checkNotNull(ShadowDialog.getLatestDialog().window).attributes.flags and
                    WindowManager.LayoutParams.FLAG_SECURE != 0,
            )
        }
    }

    /** Uses the real AppState local storage/metadata owner and injects only identity resolution. */
    private fun show(
        initialNickname: String? = null,
        onStartGroup: (RecipientSearch.Candidate) -> Unit = {},
        metadata: UserProfileMetadataFfi = profile,
        defaultPseudonym: String? = null,
    ): WhiteNoiseAppState {
        val app =
            UiOtherFixtures.appState(
                context,
                "alice",
                accounts =
                    listOf(
                        UiOtherFixtures.account("alice", "11".repeat(32)),
                        UiOtherFixtures.account("carol", "33".repeat(32)),
                    ),
                accountIdHexResolver = { target },
            )
        defaultPseudonym?.let { app.profiles.defaultPseudonyms.putIfCurrent(target, it) { true } }
        initialNickname?.let { app.setContactNickname(target, it) }
        app.presentDiscoveredProfile(publicKey, metadata)
        composeRule.setUiOtherContent {
            if (shown.value) {
                CompositionLocalProvider(LocalReadyPeople provides readyPeople.value) {
                    ProfileSheet(
                        app,
                        publicKey,
                        { _, _ -> },
                        onStartGroup,
                        {
                            dismissals++
                            shown.value = false
                        },
                        securePolicy = SecureFlagPolicy.SecureOn,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        return app
    }
}
