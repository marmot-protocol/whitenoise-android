package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MissingKeyPackageReasonFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.ui.account.StartingAccount
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessageActions
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessageContent
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessagePerson
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientLookupFeedback
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientLookupProgress
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientSearchReach
import dev.ipf.whitenoise.android.ui.chats.newchat.StartChatErrorUiState
import dev.ipf.whitenoise.android.ui.chats.newchat.recipientDirectoryMatches
import dev.ipf.whitenoise.android.ui.chats.newchat.recipientLookupActions
import dev.ipf.whitenoise.android.ui.chats.newchat.startChatErrorUiState
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Presentation fixtures only; native search/creation acceptance is tested separately and never inferred from these. */
@Config(qualifiers = "en-w360dp-h1000dp-mdpi")
class NewMessageScreenshotTest : ShotsComposeV2Test() {
    @Test fun groupedLight() = capture("new_message_grouped_light.png")

    @Test fun groupedDark() = capture("new_message_grouped_dark.png", dark = true)

    /** AMOLED boundaries remain visible without saved accent-color leakage. */
    @Test fun groupedAmoled() = capture("new_message_grouped_amoled.png", dark = true, amoled = true)

    /** Blank discovery remains a usable action page without simulated contacts. */
    @Test fun blank() = capture("new_message_blank.png", query = "", people = emptyList())

    @Test fun clearedRestoresShortcuts() = capture("new_message_cleared.png", clearQuery = true)

    /** On-device matches come first, with the wider search one tap below them. */
    @Test fun offersDirectoryLight() {
        capture("new_message_offer_light.png", lookup = RecipientLookupFeedback(offersDirectory = true))
    }

    /** The directory offer below local matches on the AMOLED theme. */
    @Test fun offersDirectoryAmoled() =
        capture(
            "new_message_offer_amoled.png",
            dark = true,
            amoled = true,
            lookup = RecipientLookupFeedback(offersDirectory = true),
        )

    /** Nobody on this device: a complete address can go to its own domain or to the directory. */
    @Test fun addressOfferLight() = addressOffer("new_message_address_offer_light.png")

    /** The address and directory offers on the dark theme. */
    @Test fun addressOfferDark() = addressOffer("new_message_address_offer_dark.png", dark = true)

    /** Long labels wrap at 200% text in a right-to-left layout. */
    @Test fun addressOfferLargeRtl() = addressOffer("new_message_address_offer_large_rtl.png", largeRtl = true)

    /** Captures both offers for a complete address that matches nobody on this device. */
    private fun addressOffer(
        file: String,
        dark: Boolean = false,
        largeRtl: Boolean = false,
    ) = capture(
        file,
        dark = dark,
        largeRtl = largeRtl,
        query = "ada@example.com",
        people = emptyList(),
        lookup =
            RecipientLookupFeedback(
                offersDirectory = true,
                offeredDomain = "example.com",
                finished = RecipientSearchReach.Device,
            ),
    )

    /** Local people remain visible while the directory is searched. */
    @Test fun searchingWithLocalPeople() =
        capture(
            "new_message_searching.png",
            lookup = RecipientLookupFeedback(progress = RecipientLookupProgress.Directory),
        )

    /** Partial discovery offers explicit retry without losing available people. */
    @Test fun partial() {
        capture("new_message_partial.png", lookup = RecipientLookupFeedback(directoryIncomplete = true))
    }

    /** A failed directory search names the service and offers retry. */
    @Test fun failed() = capture("new_message_failed.png", lookup = RecipientLookupFeedback(directoryFailed = true))

    /** A finished search that found nobody offers an invitation. */
    @Test fun noMatches() =
        capture(
            "new_message_no_matches.png",
            people = emptyList(),
            lookup = RecipientLookupFeedback(finished = RecipientSearchReach.Everywhere),
        )

    /** Address lookup does not replace available people with an empty loading page. */
    @Test fun addressPendingLight() =
        capture(
            "new_message_address_pending_light.png",
            query = "ada@example.com",
            people = addressPeople(),
            lookup = RecipientLookupFeedback(progress = RecipientLookupProgress.Address("example.com")),
        )

    /** Failed address verification retains the on-device results, retry and the separate wider search. */
    @Test fun addressFailed() =
        capture(
            "new_message_address_failed.png",
            query = "ada@example.com",
            people = addressPeople(),
            lookup = RecipientLookupFeedback(offersDirectory = true, addressFailed = true),
        )

    /** A recipient with no KeyPackage is presented as an invitation with Send invite and Retry. */
    @Test fun missingKeyLight() =
        capture(
            "new_message_missing_key_light.png",
            error = inviteError(MarmotKitException.MissingKeyPackage("ada", MissingKeyPackageReasonFfi.NOT_FOUND)),
        )

    /** An invalid key package offers Retry, not an invitation, and keeps native details out of the card. */
    @Test fun invalidKeyOffersRetryWithoutInvite() {
        capture(null, error = inviteError(MarmotKitException.InvalidKeyPackageEvent("private native details")))
        val app = RuntimeEnvironment.getApplication()
        composeRule.onNodeWithText(app.getString(R.string.send_invite)).assertDoesNotExist()
        composeRule.onNodeWithText("private native details", substring = true).assertDoesNotExist()
    }

    /** A recipient with no inbox route offers the copy-inbox-instructions action. */
    @Test fun missingInboxOffersInboxInstructions() {
        capture(null, error = inviteError(MarmotKitException.MissingMemberInboxRoute("ada")))
        val app = RuntimeEnvironment.getApplication()
        composeRule.onNodeWithText(app.getString(R.string.new_message_copy_inbox_instructions)).assertExists()
    }

    private fun inviteError(error: Throwable): StartChatErrorUiState =
        startChatErrorUiState(
            "npub1ada",
            "ada",
            error,
            "Ada Lovelace",
            displayName = { "Ada Lovelace" },
        )

    /** Canonical creation recovery exposes Open chat and safe diagnostic copying. */
    @Test fun createdRecovery() =
        capture(
            "new_message_created_recovery.png",
            error =
                StartChatErrorUiState(
                    "npub",
                    "hex",
                    AppText.Plain("The chat was created, but its local view is unavailable."),
                    diagnosticReport = "Synthetic safe diagnostic",
                    retryGroupIdHex = "canonical",
                ),
        )

    /** Large RTL status/actions wrap and remain scrollable in the actual destination. */
    @Test fun largeRtlFailure() =
        capture(
            "new_message_large_rtl_failure.png",
            largeRtl = true,
            lookup = RecipientLookupFeedback(directoryFailed = true),
        )

    /** Renders New message in the given state and compares it with [file] when one is named. */
    private fun capture(
        file: String?,
        dark: Boolean = false,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
        query: String = "Ada",
        people: List<NewMessagePerson> = people(),
        lookup: RecipientLookupFeedback = RecipientLookupFeedback(),
        error: StartChatErrorUiState? = null,
        clearQuery: Boolean = false,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl) {
                NewMessageContent(
                    TextFieldState(query),
                    people,
                    lookup,
                    true,
                    null,
                    error,
                    NewMessageActions({}, {}, {}, {}, recipientLookupActions(), {}, {}, { _, _ -> }, { _, _ -> }, {}),
                    isValidNpub = { true },
                    startingAs = StartingAccount("a".repeat(64), "Carol", null, "npub1carol"),
                )
            }
        }
        if (clearQuery) composeRule.onNodeWithContentDescription("Clear").performClick()
        if (file != null) {
            composeRule.onNodeWithTag("new_message.screen").captureRoboImage("src/test/snapshots/$file")
        }
    }

    /** Projects an unresolved full address from a native directory fixture, never a verified identity. */
    private fun addressPeople(): List<NewMessagePerson> {
        val candidate =
            RecipientSearch.Candidate(
                "a".repeat(64),
                "Ada Lovelace",
                "npub1ada",
                searchProfile =
                    UserProfileMetadataFfi(
                        name = null,
                        displayName = "Ada Lovelace",
                        about = null,
                        picture = null,
                        banner = null,
                        nip05 = "ada@example.com",
                        lud16 = null,
                    ),
            )
        return recipientDirectoryMatches("ada@example.com", null, emptyList(), listOf(candidate), null)
            .map { NewMessagePerson(it, "Address not verified", null) }
    }

    /** Synthetic render-only people cover each supported provenance with stable public-key labels. */
    private fun people() =
        listOf(
            NewMessagePerson(
                RecipientSearch.Candidate("ada", "Ada Lovelace", "npub1ada", source = RecipientSearch.Source.InDm),
                "npub1ada…2kz",
                null,
            ),
            NewMessagePerson(
                RecipientSearch.Candidate("grace", "Grace Hopper", "npub1grace", isFollowing = true),
                "npub1grace…9sd",
                null,
            ),
            NewMessagePerson(
                RecipientSearch.Candidate("katherine", "Katherine Johnson", "npub1katherine", searchRadius = 2u),
                "npub1katherine…4np",
                null,
            ),
        )
}
