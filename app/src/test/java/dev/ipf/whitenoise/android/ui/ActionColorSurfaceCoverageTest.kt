package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Source-level guards that action and bubble colours flow from the account token and per-account drafts. */
class ActionColorSurfaceCoverageTest {
    /** Account actions and unread markers resolve their colours through the account action token. */
    @Test fun accountActionsAndUnreadSurfacesConsumeTheAccountActionToken() {
        // Neutral New message appearance is covered by rendered theme goldens.
        val chatRow = source("chats/ChatRow.kt")
        val topBar = source("chats/ChatListTopBar.kt")
        val accountSwitcher = source("account/AccountSwitcher.kt")
        val accountSelector = source("account/AccountSelectorSheet.kt")
        // Counted per file, so a second disc in one of them cannot hide a lost token in the other.
        mapOf("The text Send disc" to "ComposerSendSlot.kt", "Locked-voice Send" to "VoiceLockedActions.kt")
            .forEach { (surface, file) ->
                val code = source("conversation/composer/$file")
                val containers =
                    Regex("""containerColor = (.+?),?\n""").findAll(code).map { it.groupValues[1] }.toList()
                val contents = Regex("""contentColor = (.+?),?\n""").findAll(code).map { it.groupValues[1] }.toList()
                assertEquals("$surface must use the resolved container", listOf("actionColors.container"), containers)
                assertEquals("$surface must use the resolved foreground", listOf("actionColors.content"), contents)
            }
        assertTrue(
            "Chat unread counts must use the represented account token",
            "actionColors = accountActionColors(appState, accountRef)" in chatRow,
        )
        assertTrue(
            "The active account dot must use its represented account",
            "accountActionColors(appState, active?.label)" in topBar,
        )
        assertTrue(
            "Other-account dots must use each represented account",
            "accountActionColors(appState, account.label)" in accountSwitcher,
        )
        assertTrue(
            "Account-selector counts must use each represented account",
            "actionColorsForAccount = { accountRef -> accountActionColors(appState, accountRef) }" in accountSelector,
        )
    }

    /** Stop ends work rather than sending something, so neither of its controls takes the account's Send colour. */
    @Test fun agentStopControlsStayNeutral() {
        val menuStop = source("conversation/agent/AgentStop.kt")
        val detailsStop = source("conversation/agent/AgentTurnLine.kt")
        assertEquals(
            "The agent menu's Stop icon must use the neutral foreground",
            listOf("MaterialTheme.colorScheme.onSurface"),
            Regex("""contentColor = ([\w.]+)""").findAll(menuStop).map { it.groupValues[1] }.toList(),
        )
        listOf(menuStop, detailsStop).forEach { code ->
            assertFalse("Stop must not take the account action colour", "actionColors" in code)
            assertFalse("Stop must not take the account action colour", "accountActionColors" in code)
        }
    }

    /** Colour drafts restart whenever the represented account, chat or theme changes, never leaking between them. */
    @Test fun colorPickerDraftStateIsScopedToTheActiveAccount() {
        val bubbleColors = source("settings/ChatBubbleColorsScreen.kt")
        val actionColor = source("settings/ActionColorScreen.kt")
        assertEquals(
            "Bubble editor drafts must restart per theme and per level's stored and inherited colours",
            6,
            Regex("""rememberSaveable\(theme, initial, parent\)""").findAll(bubbleColors).count(),
        )
        assertTrue(
            "Action colour drafts must restart per account and theme",
            "key(accountRef, theme, initial)" in actionColor,
        )
    }

    /** Reads one UI source file from either the module or repository root. */
    private fun source(relativePath: String): String = mainSource("ui/$relativePath")
}
