package dev.ipf.whitenoise.android.ui.common

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerMagnifierShadow
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Invariant gate for #4369: native text selection copies public text through the shared [ClipboardCopier], so
 * Android 12 and earlier confirm the toolbar Copy with the app's Copied notice, as every other public copy does,
 * and Android 13 and later leave the confirmation to the system.
 */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ComposerMagnifierShadow::class])
class PublicSelectionCopyCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    @Config(sdk = [32])
    fun toolbarCopyOfSelectedTextConfirmsOnAndroid12() {
        assertEquals(listOf(R.string.copied), copySelectedErrorMessage())
    }

    @Test
    @Config(sdk = [33])
    fun toolbarCopyOfSelectedTextLeavesConfirmationToAndroid13() {
        assertEquals(emptyList<Int>(), copySelectedErrorMessage())
    }

    /** New selectable text must route its Copy through the shared copier; the listed counts predate this gate. */
    @Test
    fun everySelectionContainerCopiesThroughTheSharedCopier() {
        val root = appModuleFile("src/main/java/dev/ipf/whitenoise/android")
        val unrouted =
            root
                .walkTopDown()
                .filter { it.extension == "kt" }
                .associate { file ->
                    file.relativeTo(root).invariantSeparatorsPath to unroutedSelectionContainers(file.readText())
                }.filterValues { it > 0 }
                .toSortedMap()
        assertEquals(UNROUTED_SELECTION_CONTAINERS, unrouted)
    }

    /** The gate counts a container as routed only when its nearest clipboard provider is the copier's. */
    @Test
    fun theGateUsesTheNearestClipboardProvider() {
        val routed = "CompositionLocalProvider(publicSelectionClipboard()) { SelectionContainer { Text(a) } }"
        val bound =
            "val copy = rememberExitOnCopyClipboard { }\n" +
                "CompositionLocalProvider(LocalClipboard provides copy) { SelectionContainer { Text(a) } }"
        val unbound = "CompositionLocalProvider(LocalClipboard provides other) { SelectionContainer { Text(a) } }"
        val restored =
            "CompositionLocalProvider(publicSelectionClipboard(onCopyCompleted = close)) {\n" +
                "CompositionLocalProvider(LocalClipboard provides platform) { SelectionContainer { Text(a) } }\n" +
                "SelectionContainer { Text(b) }\n}"
        val bare = "SelectionContainer(Modifier) { }"
        val counts = listOf(routed, bound, unbound, restored, bare).map(::unroutedSelectionContainers)
        assertEquals(listOf(0, 0, 1, 1, 1), counts)
    }

    private fun unroutedSelectionContainers(source: String): Int {
        val providers =
            CLIPBOARD_PROVIDER
                .findAll(source)
                .map { match ->
                    val open = match.range.last
                    val block = open until open + source.kotlinBlockFrom(open, "clipboard provider").length
                    block to isCopierProvider(match.groupValues[1].trim(), source)
                }.toList()
        return SELECTION_CONTAINER_CALL.findAll(source).count { call ->
            val nearest =
                providers
                    .filter { (block, _) -> call.range.first in block }
                    .maxByOrNull { (block, _) -> block.first }
            nearest?.second != true
        }
    }

    private fun isCopierProvider(
        arguments: String,
        source: String,
    ): Boolean {
        if (COPIER_PROVIDER.matches(arguments)) return true
        val name = NAMED_PROVIDER.matchEntire(arguments)?.groupValues?.get(1) ?: return false
        return copierVal(name).containsMatchIn(source)
    }

    private fun copySelectedErrorMessage(): List<Int> {
        val clipboard =
            ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        clipboard.clearPrimaryClip()
        val toolbar = CopyToolbar()
        val notices = mutableListOf<Int>()
        val host =
            TopNoticeHost(
                snackbarHostState = SnackbarHostState(),
                notice = { null },
                present = { title, _ -> notices += title },
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalTextToolbar provides toolbar, LocalTopNoticeHost provides host) {
                    ErrorCallout(message = MESSAGE, report = null)
                }
            }
        }

        composeRule.onNodeWithText(MESSAGE).performTouchInput { longClick() }
        composeRule.waitUntil(5_000) { toolbar.status == TextToolbarStatus.Shown }
        composeRule.runOnIdle { toolbar.selectCopy() }
        composeRule.waitUntil(5_000) { clipboard.hasPrimaryClip() }
        composeRule.runOnIdle {
            assertEquals(
                MESSAGE,
                clipboard.primaryClip
                    ?.getItemAt(0)
                    ?.text
                    ?.toString(),
            )
        }
        return composeRule.runOnIdle { notices.toList() }
    }

    private class CopyToolbar : TextToolbar {
        private var copy: (() -> Unit)? = null
        override var status = TextToolbarStatus.Hidden

        override fun showMenu(
            rect: Rect,
            onCopyRequested: (() -> Unit)?,
            onPasteRequested: (() -> Unit)?,
            onCutRequested: (() -> Unit)?,
            onSelectAllRequested: (() -> Unit)?,
        ) {
            copy = onCopyRequested
            status = TextToolbarStatus.Shown
        }

        override fun hide() {
            copy = null
            status = TextToolbarStatus.Hidden
        }

        fun selectCopy() {
            checkNotNull(copy) { "The selection toolbar offers no Copy" }.invoke()
        }
    }

    private companion object {
        const val MESSAGE = "Unreachable"
        val SELECTION_CONTAINER_CALL = Regex("""\bSelectionContainer\s*[({]""")
        val CLIPBOARD_PROVIDER =
            Regex(
                """CompositionLocalProvider\(([^{}]*?(?:LocalClipboard provides|publicSelectionClipboard\()[^{}]*?)""" +
                    """\)\s*\{""",
            )
        val COPIER_PROVIDER = Regex("""publicSelectionClipboard\((?:onCopyCompleted = \w+)?\)""")
        val NAMED_PROVIDER = Regex("""LocalClipboard provides (\w+)""")

        /** A named provider counts only when it holds the copier's selection clipboard. */
        fun copierVal(name: String) = Regex("""\bval $name\s*=\s*remember(?:ExitOnCopy|SelectionCopy)Clipboard\b""")

        val UNROUTED_SELECTION_CONTAINERS =
            sortedMapOf(
                "translation/ComposerTranslation.kt" to 1,
                "ui/chats/ChatRelayFeedbackDialog.kt" to 1,
                "ui/chats/newchat/NewGroupSetupContent.kt" to 1,
                "ui/common/LocalDeleteSnackbar.kt" to 1,
                "ui/common/Snackbar.kt" to 2,
                "ui/common/StatePage.kt" to 1,
                "ui/conversation/AgentOperationRow.kt" to 1,
                "ui/conversation/media/AudioTranscription.kt" to 2,
                "ui/profile/AddProfileFeedbackDialog.kt" to 1,
                "ui/profile/PersonProfileFeedbackDialog.kt" to 1,
                "ui/settings/OpenSourceLicensesScreen.kt" to 1,
            )
    }
}
