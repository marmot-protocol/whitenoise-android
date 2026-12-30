package dev.ipf.whitenoise.android.ui.conversation.stickers

import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import dev.ipf.marmotkit.StickerFfi
import dev.ipf.marmotkit.StickerPackFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AccountInventory
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_REF
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.appState
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.controller
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.native
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn

/** An add or remove tapped on a pack's page finishes, or reports its failure, after the page closes (#6178). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StickerPackChangeAfterCloseTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Finishes the held native change: with a value it succeeds, with a throwable it fails. */
    private val answer = CompletableDeferred<Unit>()
    private val changes = CopyOnWriteArrayList<String>()

    @Volatile
    private var stored = false
    private var open by mutableStateOf(true)
    private lateinit var state: WhiteNoiseAppState
    private lateinit var conversation: ConversationController

    /** Closing the sheet during an add still installs the pack. */
    @Test
    fun anAddFinishesAfterTheSheetCloses() {
        openPackPage(installed = false)
        tapToggle()

        closeSheet()
        answer.complete(Unit)

        awaitMain { conversation.stickerLibrary.isInstalled(COORDINATE) }
        assertEquals(listOf("installStickerPack"), changes)
        assertNull(state.toast)
    }

    /** Closing the sheet during a removal still uninstalls the pack. */
    @Test
    fun aRemovalFinishesAfterTheSheetCloses() {
        openPackPage(installed = true)
        tapToggle()

        closeSheet()
        answer.complete(Unit)

        awaitMain { !conversation.stickerLibrary.isInstalled(COORDINATE) }
        assertEquals(listOf("uninstallStickerPack"), changes)
        assertNull(state.toast)
    }

    /** An add that fails after the sheet closed says so and leaves the pack out. */
    @Test
    fun aFailureAfterTheSheetClosesIsReported() {
        openPackPage(installed = false)
        tapToggle()

        closeSheet()
        answer.completeExceptionally(IllegalStateException("relays"))

        awaitMain { state.toast != null }
        assertEquals(AppText.Resource(R.string.sticker_pack_add_failed), state.toast?.title)
        assertFalse(conversation.stickerLibrary.isInstalled(COORDINATE))
    }

    /** An add that fails after its account signed out ends without a message. */
    @Test
    fun aFailureAfterTheAccountSignsOutIsNotReported() {
        openPackPage(installed = false)
        tapToggle()

        closeSheet()
        signOutConversationAccount()
        assertTrue(conversation.stickerLibrary.changes.isChanging(COORDINATE))
        answer.completeExceptionally(IllegalStateException("relays"))

        // The change ends only after its failure was offered to the reporter.
        awaitMain { !conversation.stickerLibrary.changes.isChanging(COORDINATE) }
        assertNull(state.toast)
        assertFalse(conversation.stickerLibrary.isInstalled(COORDINATE))
    }

    /** A pack page reopened during its add shows progress and can't start a second one. */
    @Test
    fun aReopenedPageWaitsForTheChangeUnderWay() {
        openPackPage(installed = false)
        tapToggle()

        closeSheet()
        open = true
        openPackFromBrowser()
        composeRule.onNodeWithTag(TOGGLE).assertIsNotEnabled()
        composeRule.onNode(PROGRESS and hasAnyAncestor(hasTestTag(TOGGLE)), useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag(TOGGLE).performClick()

        answer.complete(Unit)
        awaitMain { composeRule.onAllNodesWithText("Remove").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf("installStickerPack"), changes)
    }

    /** Shows the sheet for a library whose only pack is [installed] or cached, then opens that pack's page. */
    private fun openPackPage(installed: Boolean) {
        stored = installed
        state =
            appState(
                native { name, args ->
                    when (name) {
                        "stickerPacks" -> listOf(pack()).filter { it.installed || args[1] == false }
                        "syncStickerPacks" -> Unit
                        "installStickerPack" ->
                            held(args, name) {
                                pack().also { stored = true }.copy(installed = true)
                            }
                        "uninstallStickerPack" -> held(args, name) { stored = false }
                        else -> throw UnsupportedOperationException("Unused native test call: $name")
                    }
                },
            )
        conversation = runBlocking { controller(state) }
        composeRule.setContent {
            WhiteNoiseTheme {
                if (open) StickerSheet(conversation, state, onSend = {}, onDismiss = { open = false })
            }
        }
        openPackFromBrowser()
    }

    /** Goes from the picker through the pack browser to the only pack's page. */
    private fun openPackFromBrowser() {
        // Each page resizes the sheet when its first reads finish, which moves the target of a tap made meanwhile.
        awaitMain { conversation.stickerLibrary.hasLoadedInstalled }
        composeRule.onNodeWithTag("sticker.browse").performClick()
        awaitMain { browserHasLoaded() }
        composeRule.onNodeWithTag(BROWSER).performScrollToNode(hasText(TITLE))
        composeRule.onNode(hasText(TITLE)).performClick()
        composeRule.onNodeWithTag(TOGGLE).assertExists()
    }

    /** Whether the browser is open and shows its packs or their absence instead of progress. */
    private fun browserHasLoaded(): Boolean {
        val progress = PROGRESS and hasAnyAncestor(hasTestTag(BROWSER))
        return composeRule.onAllNodes(hasTestTag(BROWSER)).fetchSemanticsNodes().isNotEmpty() &&
            composeRule.onAllNodes(progress, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
    }

    /** Taps Add or Remove and waits until the change reached the native engine. */
    private fun tapToggle() {
        composeRule.onNodeWithTag(TOGGLE).performClick()
        awaitMain { changes.isNotEmpty() }
    }

    /** Takes the sheet away as closing it does, which ends every scope its pages own. */
    private fun closeSheet() {
        open = false
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sticker.sheet").assertDoesNotExist()
    }

    /** Lists the conversation's account, which is not the active one, as signed out. */
    private fun signOutConversationAccount() {
        val field = WhiteNoiseAppState::class.java.getDeclaredField("accountInventory").apply { isAccessible = true }
        (field.get(state) as AccountInventory).accounts =
            state.accounts.map { if (it.label == TARGET_REF) it.copy(signedOut = true) else it }
    }

    /** Runs main-thread work until [condition] holds. */
    private fun awaitMain(condition: () -> Boolean) =
        composeRule.waitUntil(WAIT_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }

    /**
     * Suspends the native call [name] until [answer], then runs [save]. Like MDK, a caller that is cancelled first
     * abandons the change before it is saved.
     */
    private fun held(
        args: Array<out Any?>,
        name: String,
        save: () -> Any?,
    ): Any? {
        changes += name
        val call: suspend () -> Any? = {
            answer.await()
            save()
        }
        @Suppress("UNCHECKED_CAST")
        return call.startCoroutineUninterceptedOrReturn(args.last() as Continuation<Any?>)
    }

    /** The only pack, installed when the scripted engine has it stored. */
    private fun pack() =
        StickerPackFfi(
            COORDINATE,
            "cd".repeat(32),
            "cats",
            "ef".repeat(32),
            1uL,
            TITLE,
            null,
            null,
            listOf(sticker(COORDINATE)),
            null,
            stored,
        )

    private companion object {
        const val WAIT_MS = 15_000L
        const val TOGGLE = "sticker.pack.toggle"
        const val BROWSER = "sticker.browser"
        const val TITLE = "Office cats"
        val COORDINATE = "30031:${"cd".repeat(32)}:cats"
        val PROGRESS = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)

        /** The pack's only sticker; its picture never loads here. */
        fun sticker(coordinate: String) =
            StickerFfi(
                coordinate,
                "wave",
                "https://example.invalid/wave.png",
                "ab".repeat(32),
                "image/png",
                null,
                null,
                null,
                null,
            )
    }
}
