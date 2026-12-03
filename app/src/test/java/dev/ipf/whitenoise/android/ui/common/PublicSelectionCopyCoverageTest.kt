package dev.ipf.whitenoise.android.ui.common

import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import android.widget.Magnifier
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * Invariant gate for #4369: native text selection copies public text through the shared [ClipboardCopier], so
 * Android 12 and earlier confirm the toolbar Copy with the app's Copied notice, as every other public copy does,
 * and Android 13 and later leave the confirmation to the system. Chat content selection uses the copier's
 * [privateSelectionClipboard], which confirms the same way; [ChatCopyPrivacyCoverageTest] owns its sensitive flag.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(shadows = [SelectionMagnifierShadow::class])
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
                "CompositionLocalProvider(\nLocalClipboard provides remember { platform },\n" +
                "LocalX provides X(y) { z },\n) {\n" +
                "SelectionContainer { Text(a) }\n}\n" +
                "SelectionContainer { Text(b) }\n}"
        val afterBraceFree =
            "CompositionLocalProvider(LocalContentColor provides color, content = content)\n" +
                "CompositionLocalProvider(publicSelectionClipboard()) { SelectionContainer { Text(a) } }"
        val namedContent =
            "CompositionLocalProvider(LocalClipboard provides other, content = { SelectionContainer { Text(a) } })"
        val labeled =
            "CompositionLocalProvider(publicSelectionClipboard()) {\n" +
                "CompositionLocalProvider(LocalClipboard provides other) content@{ SelectionContainer { Text(a) } }\n}"
        val commented =
            "CompositionLocalProvider(publicSelectionClipboard()) {\n" +
                "CompositionLocalProvider(LocalClipboard provides other) /* reset */ // platform\n" +
                "{ SelectionContainer { Text(a) } }\n}"
        val unparsed =
            "CompositionLocalProvider(publicSelectionClipboard()) {\n" +
                "CompositionLocalProvider(LocalClipboard provides other) /* a /* b */ {} */\n" +
                "{ SelectionContainer { Text(a) } }\n}"
        val bare = "SelectionContainer(Modifier) { }"
        val privateRouted = "CompositionLocalProvider(privateSelectionClipboard()) { SelectionContainer { Text(a) } }"
        val fixtures =
            listOf(
                routed,
                bound,
                unbound,
                restored,
                afterBraceFree,
                namedContent,
                labeled,
                commented,
                unparsed,
                bare,
                privateRouted,
            )
        val counts = fixtures.map(::unroutedSelectionContainers)
        assertEquals(listOf(0, 0, 1, 1, 0, 1, 1, 1, 1, 1, 0), counts)
    }

    private fun unroutedSelectionContainers(source: String): Int {
        val providers = PROVIDER_CALL.findAll(source).mapNotNull { clipboardProvider(source, it.range.last) }.toList()
        return SELECTION_CONTAINER_CALL.findAll(source).count { call ->
            val nearest =
                providers
                    .filter { (scope, _) -> call.range.first in scope }
                    .maxByOrNull { (scope, _) -> scope.first }
            nearest?.second != true
        }
    }

    /** The scope a clipboard-providing call covers, paired with whether it provides the copier's clipboard. */
    private fun clipboardProvider(
        source: String,
        openParen: Int,
    ): Pair<IntRange, Boolean>? {
        val arguments = source.kotlinBlockFrom(openParen, "provider arguments", opening = '(', closing = ')')
        val values = arguments.substring(1, arguments.length - 1).trim()
        if (!CLIPBOARD_VALUE.containsMatchIn(values)) return null
        val afterArguments = openParen + arguments.length
        val body = afterArguments + (TRAILING_GAP.find(source.substring(afterArguments))?.value?.length ?: 0)
        val copier = isCopierProvider(values, source)
        // Without a recognised trailing lambda, a copier covers nothing and any other clipboard covers the rest.
        val scope =
            when {
                source.getOrNull(body) == '{' -> body until body + source.kotlinBlockFrom(body, "provider body").length
                copier -> IntRange.EMPTY
                else -> openParen until source.length
            }
        return scope to copier
    }

    private fun isCopierProvider(
        values: String,
        source: String,
    ): Boolean =
        COPIER_PROVIDER.matches(values) ||
            NAMED_PROVIDER.matchEntire(values)?.let { copierVal(it.groupValues[1]).containsMatchIn(source) } == true

    private fun copySelectedErrorMessage(): List<Int> {
        val clipboard =
            ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        clipboard.clearPrimaryClip()
        val menu = CapturingTextContextMenuProvider()
        val notices = mutableListOf<Int>()
        val host =
            TopNoticeHost(
                snackbarHostState = SnackbarHostState(),
                notice = { null },
                present = { title, _ -> notices += title },
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(
                    LocalTextContextMenuToolbarProvider provides menu,
                    LocalTopNoticeHost provides host,
                ) {
                    ErrorCallout(message = MESSAGE, report = null)
                }
            }
        }

        composeRule.onNodeWithText(MESSAGE).performTouchInput { longClick() }
        composeRule.waitUntil(5_000) { menu.dataProvider != null }
        composeRule.runOnIdle {
            checkNotNull(menu.dataProvider)
                .data()
                .components
                .filterIsInstance<TextContextMenuItem>()
                .single { it.key == TextContextMenuKeys.CopyKey }
                .onClick(MENU_SESSION)
        }
        composeRule.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            clipboard.hasPrimaryClip()
        }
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

    private class CapturingTextContextMenuProvider : TextContextMenuProvider {
        var dataProvider by mutableStateOf<TextContextMenuDataProvider?>(null)
            private set

        override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider): Nothing {
            this.dataProvider = dataProvider
            awaitCancellation()
        }
    }

    private companion object {
        const val MESSAGE = "Unreachable"
        val MENU_SESSION =
            object : TextContextMenuSession {
                override fun close() = Unit
            }
        val SELECTION_CONTAINER_CALL = Regex("""\bSelectionContainer\s*[({]""")
        val PROVIDER_CALL = Regex("""\bCompositionLocalProvider\s*\(""")
        val CLIPBOARD_VALUE = Regex("""\bLocalClipboard\b|\b(?:public|private)SelectionClipboard\s*\(""")
        val COPIER_PROVIDER = Regex("""(?:public|private)SelectionClipboard\((?:onCopyCompleted\s*=\s*\w+)?\)""")
        val NAMED_PROVIDER = Regex("""LocalClipboard\s+provides\s+(\w+)""")

        /** Whitespace, unnested comments and a lambda label between a call's `)` and its trailing `{`. */
        val TRAILING_GAP = Regex("""^(?:\s+|/\*(?:(?!/\*).)*?\*/|//[^\n]*|\w+@)*""", RegexOption.DOT_MATCHES_ALL)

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
                "ui/profile/AddProfileFeedbackDialog.kt" to 1,
                "ui/profile/PersonProfileFeedbackDialog.kt" to 1,
                "ui/settings/OpenSourceLicensesScreen.kt" to 1,
            )
    }
}

/** Robolectric has no Surface for the platform magnifier popup that a selection drag shows. */
@Implements(Magnifier::class)
@Suppress("UnusedParameter")
class SelectionMagnifierShadow {
    @Implementation
    fun show(
        sourceCenterX: Float,
        sourceCenterY: Float,
    ) = Unit

    @Implementation
    fun show(
        sourceCenterX: Float,
        sourceCenterY: Float,
        magnifierCenterX: Float,
        magnifierCenterY: Float,
    ) = Unit

    @Implementation
    fun update() = Unit

    @Implementation
    fun dismiss() = Unit
}
