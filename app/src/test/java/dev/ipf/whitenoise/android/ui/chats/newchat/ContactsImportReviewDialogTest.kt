package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ContactsFileFormat
import dev.ipf.whitenoise.android.state.ContactsImportAccount
import dev.ipf.whitenoise.android.state.ContactsImportCandidate
import dev.ipf.whitenoise.android.state.ContactsImportPlan
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ContactsImportReviewDialogTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val account =
        ContactsImportAccount(
            accountRef = "acct-a",
            accountIdHex = "0".repeat(64),
            displayName = "Alice",
            shortNpub = "npub1alic…wxyz",
        )

    private val samplePlan =
        ContactsImportPlan(
            format = ContactsFileFormat.Csv,
            account = account,
            newFollows =
                listOf(
                    ContactsImportCandidate("a".repeat(64), "npub1" + "a".repeat(58), "Bob"),
                    ContactsImportCandidate("b".repeat(64), "npub1" + "b".repeat(58), null),
                ),
            duplicateCount = 3,
            invalidCount = 1,
        )

    @Test
    fun `review dialog shows account summary privacy notice and cancel makes zero changes`() {
        var confirmed = 0
        var cancelled = 0
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                ContactsImportReviewDialog(
                    state = ContactsImportDialogState.Review(samplePlan),
                    ownerKey = "owner-a",
                    onConfirmImport = { confirmed++ },
                    onRetryMissing = {},
                    onCancelOrDismiss = { cancelled++ },
                )
            }
        }

        composeRule.onNodeWithTag(CONTACTS_IMPORT_ACCOUNT_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("Account: Alice (npub1alic…wxyz)").assertIsDisplayed()
        composeRule.onNodeWithTag(CONTACTS_IMPORT_PRIVACY_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("Follow 2 contacts").assertIsEnabled()

        composeRule.onNodeWithTag(CONTACTS_IMPORT_CANCEL_TAG).performClick()
        assertEquals(0, confirmed)
        assertEquals(1, cancelled)
    }

    @Test
    fun `review dialog with zero new follows disables confirm button`() {
        val emptyPlan = samplePlan.copy(newFollows = emptyList())
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                ContactsImportReviewDialog(
                    state = ContactsImportDialogState.Review(emptyPlan),
                    ownerKey = "owner-a",
                    onConfirmImport = {},
                    onRetryMissing = {},
                    onCancelOrDismiss = {},
                )
            }
        }

        composeRule.onNodeWithTag(CONTACTS_IMPORT_CONFIRM_TAG).assertIsNotEnabled()
        composeRule.onNodeWithText("No new public keys to follow in this file.").assertIsDisplayed()
    }

    @Test
    fun `partial dialog invokes retry missing callback and error dialog dismisses cleanly`() {
        var retries = 0
        var dismissed = 0
        var state: ContactsImportDialogState by mutableStateOf(
            ContactsImportDialogState.Partial(
                accountLabel = "Alice (npub1alic…wxyz)",
                addedCount = 2,
                remainingCandidates = listOf(ContactsImportCandidate("c".repeat(64), "npub1" + "c".repeat(58))),
                completedHexes = setOf("a".repeat(64), "b".repeat(64)),
                errorDetail = "Check your connection and try again.",
            ),
        )
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                ContactsImportReviewDialog(
                    state = state,
                    ownerKey = "owner-a",
                    onConfirmImport = {},
                    onRetryMissing = { retries++ },
                    onCancelOrDismiss = { dismissed++ },
                )
            }
        }

        composeRule.onNodeWithText("Retry missing (1)").assertIsDisplayed().performClick()
        assertEquals(1, retries)

        state = ContactsImportDialogState.Error(R.string.contacts_import_error_too_large)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Could not import contacts").assertIsDisplayed()
        composeRule.onNodeWithTag(CONTACTS_IMPORT_CANCEL_TAG).performClick()
        assertEquals(1, dismissed)
    }
}
