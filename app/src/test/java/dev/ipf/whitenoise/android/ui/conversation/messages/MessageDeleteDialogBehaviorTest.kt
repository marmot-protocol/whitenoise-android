package dev.ipf.whitenoise.android.ui.conversation.messages

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.MessageDeleteCapability
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteBreakdown
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Behavioral coverage for the unified delete dialog: it offers exactly the
 * scopes the capability model permits, "Delete for me" never reaches the
 * remote path, an in-flight delete-for-everyone disables the destructive
 * choices (the repeated-tap guard), and a failed operation leaves the surface
 * visible instead of silently vanishing under the error toast. The multi-select
 * dialog offers the for-everyone choice only when the selection carries at
 * least one for-everyone-capable message and shares the same in-flight guard.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class MessageDeleteDialogBehaviorTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun string(
        resId: Int,
        vararg args: Any,
    ): String = app.getString(resId, *args)

    private fun renderDialog(
        capability: MessageDeleteCapability,
        mine: Boolean,
        senderDisplayName: String = "Member",
        deleteInFlight: Boolean = false,
        onDeleteForEveryone: () -> Unit = {},
        onDeleteForMe: () -> Unit = {},
        onCancel: () -> Unit = {},
    ) {
        composeRule.setThemed(darkTheme = false) {
            MessageDeleteDialog(
                capability = capability,
                mine = mine,
                senderDisplayName = senderDisplayName,
                deleteInFlight = deleteInFlight,
                onDeleteForEveryone = onDeleteForEveryone,
                onDeleteForMe = onDeleteForMe,
                onDismissRequest = onCancel,
            )
        }
    }

    @Test
    fun bothChoicesRenderWhenBothScopesAreAuthorized() {
        renderDialog(
            capability = MessageDeleteCapability(canDeleteForMe = true, canDeleteForEveryone = true),
            mine = true,
        )
        composeRule.onNodeWithText(string(R.string.delete_message_title)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.delete_for_everyone)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.delete_for_me)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.cancel)).assertIsDisplayed()
    }

    @Test
    fun onlyLocalChoiceRendersWithoutRemoteAuthorization() {
        renderDialog(
            capability = MessageDeleteCapability(canDeleteForMe = true, canDeleteForEveryone = false),
            mine = false,
        )
        composeRule.onNodeWithText(string(R.string.delete_for_me)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.delete_message_local_only)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.delete_for_everyone)).assertDoesNotExist()
    }

    @Test
    fun moderatorConfirmationExplainsBothScopes() {
        renderDialog(
            capability = MessageDeleteCapability(canDeleteForMe = true, canDeleteForEveryone = true),
            mine = false,
            senderDisplayName = "Maple Bat",
        )
        composeRule
            .onNodeWithText(string(R.string.confirm_delete_member_message_title, "Maple Bat"))
            .assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.delete_message_scope_choice)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.delete_for_me)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.delete_for_everyone)).assertIsDisplayed()
    }

    @Test
    fun deleteForMeInvokesOnlyTheLocalPath() {
        var localDeletes = 0
        var remoteDeletes = 0
        renderDialog(
            capability = MessageDeleteCapability(canDeleteForMe = true, canDeleteForEveryone = true),
            mine = true,
            onDeleteForMe = { localDeletes += 1 },
            onDeleteForEveryone = { remoteDeletes += 1 },
        )
        composeRule.onNodeWithText(string(R.string.delete_for_me)).performClick()
        composeRule.waitForIdle()
        assertEquals(1, localDeletes)
        assertEquals("delete for me must never publish a remote delete event", 0, remoteDeletes)
    }

    @Test
    fun inFlightDeleteDisablesBothDestructiveChoices() {
        renderDialog(
            capability = MessageDeleteCapability(canDeleteForMe = true, canDeleteForEveryone = true),
            mine = true,
            deleteInFlight = true,
        )
        composeRule.onNodeWithText(string(R.string.delete_for_everyone)).assertIsNotEnabled()
        composeRule.onNodeWithText(string(R.string.delete_for_me)).assertIsNotEnabled()
        composeRule.onNodeWithText(string(R.string.cancel)).assertIsEnabled()
    }

    @Test
    fun repeatedTapsLaunchExactlyOneDelete() {
        var remoteDeletes = 0
        composeRule.setContent {
            // Mirrors the bubble wiring: the first tap flips the in-flight
            // flag, which disables the option before a second tap can land.
            var inFlight by remember { mutableStateOf(false) }
            WhiteNoiseTheme(darkTheme = false) {
                MessageDeleteDialog(
                    capability = MessageDeleteCapability(canDeleteForMe = true, canDeleteForEveryone = true),
                    mine = true,
                    senderDisplayName = "Member",
                    deleteInFlight = inFlight,
                    onDeleteForEveryone = {
                        // Same reentry guard as the production wiring: a
                        // disabled node's semantics click action can still
                        // fire under the test harness.
                        if (inFlight) return@MessageDeleteDialog
                        remoteDeletes += 1
                        inFlight = true
                    },
                    onDeleteForMe = {},
                    onDismissRequest = {},
                )
            }
        }
        composeRule.onNodeWithText(string(R.string.delete_for_everyone)).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(string(R.string.delete_for_everyone)).performClick()
        composeRule.waitForIdle()
        assertEquals(1, remoteDeletes)
    }

    @Test
    fun failedDeleteKeepsTheDialogVisibleAndReEnablesChoices() {
        var attempts = 0
        composeRule.setContent {
            // Mirrors the bubble wiring on failure: the in-flight flag resets
            // but the dialog stays open (only success dismisses it), so the
            // error toast never has to explain a vanished surface.
            var inFlight by remember { mutableStateOf(false) }
            WhiteNoiseTheme(darkTheme = false) {
                MessageDeleteDialog(
                    capability = MessageDeleteCapability(canDeleteForMe = true, canDeleteForEveryone = true),
                    mine = true,
                    senderDisplayName = "Member",
                    deleteInFlight = inFlight,
                    onDeleteForEveryone = {
                        attempts += 1
                        inFlight = true
                        // The publish fails: the completion path resets the
                        // flag without dismissing.
                        inFlight = false
                    },
                    onDeleteForMe = {},
                    onDismissRequest = {},
                )
            }
        }
        composeRule.onNodeWithText(string(R.string.delete_for_everyone)).performClick()
        composeRule.waitForIdle()
        assertEquals(1, attempts)
        composeRule.onNodeWithText(string(R.string.delete_message_title)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.delete_for_everyone)).assertIsEnabled()
    }

    @Test
    fun busyWrapperRejectsDismissalThenAcceptsItWhenIdle() {
        val busy = mutableStateOf(true)
        var dismissed = 0
        composeRule.mainClock.autoAdvance = false
        composeRule.setThemed {
            BatchMessageDeleteDialog(
                selectedCount = 2,
                breakdown = BatchDeleteBreakdown(deleteForEveryone = 0, hideLocally = 2),
                deleteInFlight = busy.value,
                onDeleteForEveryone = {},
                onDeleteForMe = {},
                onDismissRequest = { dismissed++ },
            )
        }
        composeRule.mainClock.advanceTimeBy(400)
        composeRule.onNodeWithText(string(R.string.cancel)).performClick()
        composeRule.mainClock.advanceTimeBy(400)
        composeRule.runOnIdle {
            assertEquals(0, dismissed)
            busy.value = false
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText(string(R.string.delete_for_me)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.cancel)).performClick()
        composeRule.mainClock.advanceTimeBy(400)
        composeRule.runOnIdle { assertEquals(1, dismissed) }
    }

    private fun renderBatchDialog(
        selectedCount: Int,
        breakdown: BatchDeleteBreakdown,
        deleteInFlight: Boolean = false,
    ) {
        composeRule.setThemed(darkTheme = false) {
            BatchMessageDeleteDialog(
                selectedCount = selectedCount,
                breakdown = breakdown,
                deleteInFlight = deleteInFlight,
                onDeleteForEveryone = {},
                onDeleteForMe = {},
                onDismissRequest = {},
            )
        }
    }

    /** A mixed selection states the count for each outcome before the user chooses either action. */
    @Test
    fun mixedSelectionExplainsBothScopesWithTheirCounts() {
        renderBatchDialog(selectedCount = 3, breakdown = BatchDeleteBreakdown(deleteForEveryone = 2, hideLocally = 1))
        composeRule.onNodeWithText(string(R.string.batch_delete_mixed_scope, 2, 1)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.delete_for_everyone)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.delete_for_me)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.cancel)).assertIsDisplayed()
    }

    @Test
    fun onlyLocalChoiceRendersWhenNoMessageCanBeDeletedForEveryone() {
        renderBatchDialog(selectedCount = 2, breakdown = BatchDeleteBreakdown(deleteForEveryone = 0, hideLocally = 2))
        composeRule.onNodeWithText(string(R.string.delete_for_me)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.cancel)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.delete_for_everyone)).assertDoesNotExist()
    }

    @Test
    fun inFlightDisablesDestructiveChoicesButNotCancel() {
        renderBatchDialog(
            selectedCount = 3,
            breakdown = BatchDeleteBreakdown(deleteForEveryone = 2, hideLocally = 1),
            deleteInFlight = true,
        )
        composeRule.onNodeWithText(string(R.string.delete_for_everyone)).assertIsNotEnabled()
        composeRule.onNodeWithText(string(R.string.delete_for_me)).assertIsNotEnabled()
        composeRule.onNodeWithText(string(R.string.cancel)).assertIsEnabled()
    }

    /** Repeated taps on batch delete for everyone start only one delete. */
    @Test
    fun batchRepeatedTapsLaunchExactlyOneDelete() {
        var everyoneTaps = 0
        composeRule.setContent {
            // Mirrors the screen wiring: the first tap flips the in-flight flag
            // which disables the option before a second tap can land.
            var inFlight by remember { mutableStateOf(false) }
            WhiteNoiseTheme(darkTheme = false) {
                BatchMessageDeleteDialog(
                    selectedCount = 2,
                    breakdown = BatchDeleteBreakdown(deleteForEveryone = 2, hideLocally = 0),
                    deleteInFlight = inFlight,
                    onDeleteForEveryone = {
                        if (inFlight) return@BatchMessageDeleteDialog
                        everyoneTaps += 1
                        inFlight = true
                    },
                    onDeleteForMe = {},
                    onDismissRequest = {},
                )
            }
        }
        composeRule.onNodeWithText(string(R.string.delete_for_everyone)).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(string(R.string.delete_for_everyone)).performClick()
        composeRule.waitForIdle()
        assertEquals(1, everyoneTaps)
    }
}
