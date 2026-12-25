package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Real-window selection, review and wrapped-key hit testing with a synthetic recipient. */
class AddMemberPickerAndroidTest {
    @get:Rule val rule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val selected = mutableStateListOf<RecipientSearch.Candidate>()
    private val shortKey = IdentityFormatter.short(NPUB, prefix = 10, suffix = 8)

    /** The pasted identity survives review. Only a tap on the text copies it. */
    @Test
    fun pastedKeyStaysCheckedThroughReviewAndGapTapRemovesIt() {
        showPicker()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("Contact", NPUB))
        try {
            val paste = context.getString(R.string.paste)
            rule.waitUntil(timeoutMillis = 5_000) {
                rule.onAllNodesWithContentDescription(paste).fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithContentDescription(paste).performClick()
            rule.waitUntil(timeoutMillis = 5_000) { selected.size == 1 }
            rule.onNodeWithText(shortKey).assertIsSelected().assertIsDisplayed()
            rule.runOnIdle { assertEquals(HEX, selected.single().accountIdHex) }
            rule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).performClick()
            rule.onNode(hasText(shortKey) and hasAnyAncestor(isDialog())).assertIsDisplayed()
            rule.onNodeWithText(context.getString(R.string.cancel)).performClick()
            rule.onNodeWithText(shortKey).assertIsSelected()
            clipboard.clearPrimaryClip()
            checkWrappedKey(clipboard)
        } finally {
            clipboard.clearPrimaryClip()
        }
    }

    /** Use actual glyph bounds so the taps follow the device's font metrics. */
    private fun checkWrappedKey(clipboard: ClipboardManager) {
        val key = rule.onNodeWithText(shortKey, useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        key.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val text = layouts.single()
        val last = text.lineCount - 1
        val left = text.getLineLeft(last)
        val right = text.getLineRight(last)
        val y = (text.getLineTop(last) + text.getLineBottom(last)) / 2
        assertTrue(last > 0 && left > 0f)
        key.performTouchInput { click(Offset((left + right) / 2, y)) }
        rule.onNodeWithText(shortKey).assertIsSelected()
        val copied = requireNotNull(clipboard.primaryClip).getItemAt(0)
        assertEquals(NPUB, copied.text.toString())
        key.performTouchInput { click(Offset(left / 2, y)) }
        rule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).assertIsNotEnabled()
        rule.runOnIdle { assertTrue(selected.isEmpty()) }
    }

    /** Mount the production picker in a narrow RTL window with no directory entries or live service. */
    private fun showPicker() {
        val actor = "aa".repeat(32)
        val account =
            AccountSummaryFfi(
                label = "actor",
                accountIdHex = actor,
                localSigning = true,
                externalSigning = false,
                signedOut = false,
                running = true,
                unlinked = false,
            )
        val app =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { ref -> HEX.takeIf { ref == NPUB } },
                accounts = listOf(account),
                activeAccountRef = account.label,
                profileReader = { null },
                profileRefreshRequest = {},
            )
        app.profiles.npubs.put(actor, "npub1424242424242424242424242424242424242424242424242424qamrcaj")
        app.profiles.npubs.put(HEX, NPUB)
        rule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                ) {
                    Box(Modifier.widthIn(max = 360.dp)) {
                        ContactPickerScreen(
                            appState = app,
                            title = "Add members",
                            selected = selected,
                            onBack = {},
                            onConfirm = { error("Review must not submit an invitation") },
                            autoSelectResolvedIdentifier = true,
                            reviewGroup = MemberReviewGroup("garden", "Garden club", colorSeed = "garden"),
                        )
                    }
                }
            }
        }
    }

    private companion object {
        const val HEX = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
        const val NPUB = "npub1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0st5hsmq"
    }
}
