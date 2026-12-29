package dev.ipf.whitenoise.android.ui.conversation.stickers

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteractionCollection
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import dev.ipf.marmotkit.StickerPackFfi
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.appState
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.controller
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.native
import dev.ipf.whitenoise.android.ui.navigation.TwoPaneChatFrame
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/** Back in the sticker sheet's own window goes back through its pages before it closes the sheet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StickerSheetBackTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var open by mutableStateOf(true)

    /** Back goes from a pack to the browser, to the picker, and then closes the sheet. */
    @Test
    fun backReturnsThroughThePagesAndThenCloses() {
        openPackPage()

        pressBack()
        awaitMain { shows(BROWSER) && !shows(PACK) }
        pressBack()
        awaitMain { shows(BROWSE) && !shows(BROWSER) }
        pressBack()
        awaitMain { !open }
    }

    /** Opens the sheet from a conversation pane and goes through the pack browser to its only pack. */
    private fun openPackPage() {
        val state =
            appState(
                native { name, args ->
                    when (name) {
                        "stickerPacks" -> if (args[1] == false) listOf(PACK_ROW) else emptyList<StickerPackFfi>()
                        "syncStickerPacks" -> Unit
                        else -> throw UnsupportedOperationException("Unused native test call: $name")
                    }
                },
            )
        val conversation = runBlocking { controller(state) }
        composeRule.setContent {
            WhiteNoiseTheme {
                TwoPaneChatFrame(twoPane = false, listPane = {}) {
                    if (open) StickerSheet(conversation, state, onSend = {}, onDismiss = { open = false })
                }
            }
        }
        // Each page resizes the sheet when its first reads finish, which moves the target of a tap made meanwhile.
        awaitMain { conversation.stickerLibrary.hasLoadedInstalled }
        composeRule.onNodeWithTag(BROWSE).performClick()
        awaitMain { shows(BROWSER) && composeRule.onAllNodes(LOADING, useUnmergedTree = true).isEmpty() }
        composeRule.onNodeWithTag(BROWSER).performScrollToNode(hasText(TITLE))
        composeRule.onNode(hasText(TITLE)).performClick()
        awaitMain { shows(PACK) }
    }

    /** Presses Back in the sheet's window, where the system sends it. */
    @Suppress("DEPRECATION")
    private fun pressBack() {
        val sheet = ShadowDialog.getLatestDialog() as ComponentDialog
        composeRule.runOnIdle { sheet.onBackPressed() }
    }

    /** Whether something tagged [tag] is on screen. */
    private fun shows(tag: String) = !composeRule.onAllNodes(hasTestTag(tag)).isEmpty()

    /** Whether nothing matches. */
    private fun SemanticsNodeInteractionCollection.isEmpty() = fetchSemanticsNodes().isEmpty()

    /** Runs main-thread work until [condition] holds. */
    private fun awaitMain(condition: () -> Boolean) =
        composeRule.waitUntil(WAIT_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }

    private companion object {
        const val WAIT_MS = 15_000L
        const val BROWSE = "sticker.browse"
        const val BROWSER = "sticker.browser"
        const val PACK = "sticker.pack.toggle"
        const val TITLE = "Office cats"
        val LOADING =
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo) and
                hasAnyAncestor(hasTestTag(BROWSER))
        val PACK_ROW =
            StickerPackFfi(
                "30031:${"cd".repeat(32)}:cats",
                "cd".repeat(32),
                "cats",
                "ef".repeat(32),
                1uL,
                TITLE,
                null,
                null,
                emptyList(),
                null,
                false,
            )
    }
}
