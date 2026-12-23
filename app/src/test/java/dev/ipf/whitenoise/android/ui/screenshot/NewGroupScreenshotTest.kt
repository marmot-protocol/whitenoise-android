package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTouchInput
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.ui.account.StartingAccount
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupDraft
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupRecipientActions
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupRecipientContent
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupSetupActions
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupSetupContent
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupSetupPresentation
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessagePerson
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientLookupFeedback
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientSearchReach
import dev.ipf.whitenoise.android.ui.chats.newchat.recipientLookupActions
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Presentation fixtures only; no screenshot establishes native group creation, relays or encrypted-image readiness. */
@Config(qualifiers = "en-w360dp-h1000dp-mdpi")
class NewGroupScreenshotTest : ShotsComposeV2Test() {
    @Test fun peopleLight() = picker("new_group_people_light.png")

    @Test fun empty() = picker("new_group_empty.png", empty = true)

    /** Partial discovery keeps people and exposes recovery. */
    @Test fun partial() =
        picker(
            "new_group_partial.png",
            query = "Ada",
            lookup = RecipientLookupFeedback(directoryIncomplete = true),
        )

    /** A failed address lookup keeps the person already found and offers Retry. */
    @Test fun addressFailedLight() =
        picker(
            "new_group_address_failed_light.png",
            query = "ada@example.com",
            lookup = RecipientLookupFeedback(offersDirectory = true, addressFailed = true),
        )

    /** Without matches on the device the picker offers the directory but no invitation. */
    @Test fun deviceEmptyLight() =
        picker(
            "new_group_device_empty_light.png",
            empty = true,
            query = "Ada",
            lookup = RecipientLookupFeedback(offersDirectory = true, finished = RecipientSearchReach.Device),
        )

    /** Large RTL selected rows and field retain scrolling and native directionality. */
    @Test fun selectedLargeRtl() = picker("new_group_selected_large_rtl.png", selected = true, largeRtl = true)

    /** The group name and selected identities lead the default form. */
    @Test fun setupLight() = setup("group_setup_light.png")

    /** Founding co-admin switches in Light mode with one co-admin enabled and two off. */
    @Test fun setupInitialAdminLight() =
        setup(
            "group_setup_initial_admin_light.png",
            initialAdminIds = setOf("1".repeat(64)),
        )

    /** Founding co-admin switches in Dark mode with one co-admin enabled and two off. */
    @Test fun setupInitialAdminDark() =
        setup(
            "group_setup_initial_admin_dark.png",
            darkTheme = true,
            initialAdminIds = setOf("1".repeat(64)),
        )

    /** Founding co-admin switches in AMOLED mode preserve pure-black card borders and contrast. */
    @Test fun setupInitialAdminAmoled() =
        setup(
            "group_setup_initial_admin_amoled.png",
            darkTheme = true,
            amoled = true,
            initialAdminIds = setOf("1".repeat(64)),
        )

    /** Founding co-admin switches remain readable and mirrored at 200% font scale in RTL. */
    @Test fun setupInitialAdminLargeRtl() =
        setup(
            "group_setup_initial_admin_large_rtl.png",
            largeRtl = true,
            initialAdminIds = setOf("1".repeat(64)),
            scrollToMembers = true,
        )

    /** An authored description reopens customization at large RTL text sizes. */
    @Test fun setupCustomizedLargeRtl() =
        setup(
            "group_setup_customized_large_rtl.png",
            largeRtl = true,
            description = "A place to coordinate our next trip.",
        )

    @Test fun setupPreparing() {
        setup(null, preparing = true)
        val app = RuntimeEnvironment.getApplication()
        composeRule.onNodeWithText(app.getString(R.string.group_preparing_photo)).assertExists()
    }

    /** Restored prepared photo is truthfully unavailable until reselected. */
    @Test fun setupRestoredPhoto() = setup("group_setup_reselect_photo.png", reselect = true)

    /** Accepted canonical ID is distinct from a failed create. */
    @Test fun setupCanonicalRecovery() = setup("group_setup_canonical_recovery.png", canonical = true)

    /** Recipient and actionable recovery remain readable beside the retained draft. */
    @Test fun setupRecipientRecoveryLight() = setup("group_setup_recipient_recovery_light.png", recovery = true)

    /** A keyboard-compressed visible viewport keeps recovery scrollable and Retry pinned. */
    @Test
    @Config(qualifiers = "en-w360dp-h400dp-mdpi")
    fun setupRecipientRecoveryShortViewport() = setup("group_setup_recipient_recovery_short.png", recovery = true)

    /** Unknown identity offers manual editing without an invented recipient removal. */
    @Test fun setupUnattributedRecovery() = setup("group_setup_unattributed_recovery.png", unknown = true)

    @Test fun peopleKeyCopiesWithoutGrowingTheRow() = picker("new_group_people_copied_key.png", copyKey = true)

    /** The real picker composable renders controlled display states, never a fake search provider. */
    private fun picker(
        file: String,
        selected: Boolean = false,
        empty: Boolean = false,
        largeRtl: Boolean = false,
        query: String = "",
        lookup: RecipientLookupFeedback = RecipientLookupFeedback(),
        copyKey: Boolean = false,
    ) {
        val npub = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
        val shortKey = "npub142424…4qamrcaj"
        composeRule.setContent {
            ShotsTheme(darkTheme = false, fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl) {
                NewGroupRecipientContent(
                    TextFieldState(query),
                    when {
                        empty -> emptyList()
                        lookup.addressFailed -> people().take(1).map { it.copy(subtitle = "Address not verified") }
                        copyKey ->
                            people().mapIndexed { index, person ->
                                if (index == 0) {
                                    person.copy(candidate = person.candidate.copy(npub = npub), subtitle = shortKey)
                                } else {
                                    person
                                }
                            }
                        else -> people()
                    },
                    if (selected) people().take(2) else emptyList(),
                    lookup,
                    NewGroupRecipientActions({}, {}, {}, {}, recipientLookupActions(), {}, { _, _ -> }),
                    isValidNpub = { true },
                    startingAs = StartingAccount("a".repeat(64), "Carol", null, "npub1carol"),
                )
            }
        }
        if (copyKey) {
            composeRule.onNodeWithText(shortKey, useUnmergedTree = true).performTouchInput { click(center) }
            composeRule.onNodeWithText(npub.chunked(5).joinToString(" "), useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithText(shortKey, useUnmergedTree = true).assertExists()
        }
        composeRule.onNodeWithTag("new_group.screen").captureRoboImage("src/test/snapshots/$file")
    }

    /** Production setup renderer with native-operation display fixtures and no simulated success transitions. */
    private fun setup(
        file: String?,
        darkTheme: Boolean = false,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
        preparing: Boolean = false,
        reselect: Boolean = false,
        canonical: Boolean = false,
        recovery: Boolean = false,
        unknown: Boolean = false,
        description: String = "",
        initialAdminIds: Set<String> = emptySet(),
        scrollToMembers: Boolean = false,
    ) {
        val draft =
            NewGroupDraft(
                TextFieldState("Weekend plans"),
                TextFieldState(description),
                retryGroupIdHex = if (canonical) "canonical" else null,
                imageNeedsReselection = reselect,
                initialAdminIds = initialAdminIds,
            )
        composeRule.setContent {
            ShotsTheme(
                darkTheme = darkTheme,
                amoled = amoled,
                fontScale = if (largeRtl) 2f else 1f,
                rtl = largeRtl,
            ) {
                NewGroupSetupContent(
                    draft,
                    NewGroupSetupPresentation(
                        people(),
                        null,
                        preparing,
                        false,
                        !preparing && !canonical,
                        !preparing && !reselect,
                        false,
                        null,
                        when {
                            canonical -> "The local group view is unavailable. Try opening again."
                            recovery -> "This person has not published their messaging setup."
                            unknown -> "Could not create the group. Please try again."
                            else -> null
                        },
                        "Off",
                        false,
                        recoveryRecipient =
                            if (recovery) "Alexandra Margaret Hamilton · npub1abcd…wxyz" else null,
                        hasUnacceptedFailure = recovery || unknown,
                    ),
                    NewGroupSetupActions({}, {}, {}, {}, {}),
                    startingAs = StartingAccount("a".repeat(64), "Carol", null, "npub1carol"),
                )
            }
        }
        if (scrollToMembers) {
            composeRule.onNodeWithTag("group_setup.content").performScrollToKey("group_setup.members")
        }
        if (file != null) composeRule.onNodeWithTag("group_setup.screen").captureRoboImage("src/test/snapshots/$file")
    }

    /** Synthetic display identities stay inside test code only. */
    private fun people() =
        listOf("Ada Lovelace", "Grace Hopper", "Margaret Hamilton").mapIndexed { i, name ->
            NewMessagePerson(RecipientSearch.Candidate("${i + 1}".repeat(64), name, "npub$i"), "npub1…$i", null)
        }
}
