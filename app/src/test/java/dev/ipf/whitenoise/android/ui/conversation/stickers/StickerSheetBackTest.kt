package dev.ipf.whitenoise.android.ui.conversation.stickers

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import dev.ipf.marmotkit.StickerAssetFfi
import dev.ipf.marmotkit.StickerFfi
import dev.ipf.marmotkit.StickerPackFfi
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.appState
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.controller
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.native
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.resolveNpubForDisplay
import dev.ipf.whitenoise.android.ui.navigation.TwoPaneChatFrame
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Back in the sticker sheet's own window goes back through its pages before it closes the sheet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StickerSheetBackTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var open by mutableStateOf(true)
    private val authorLookup = CountDownLatch(1)
    private val linkAsked = CountDownLatch(1)
    private val linkLookup = CountDownLatch(1)

    /** Runs the pack lookups one after another, so a later task here knows an earlier one has finished. */
    private val transfers = Executors.newSingleThreadExecutor()
    private lateinit var state: WhiteNoiseAppState

    /** Lets a lookup that a failed test left waiting finish. */
    @After
    fun releaseLookups() {
        authorLookup.countDown()
        linkLookup.countDown()
        transfers.shutdown()
    }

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

    /** An author lookup that finishes while its pack is open closes the sheet and opens the author's profile. */
    @Test
    fun anAuthorLookupOpensTheProfileFromThePack() {
        openPackPage()
        val lookup = tapAuthor()

        finish(lookup)

        awaitMain { !open && state.pendingProfileNpub == AUTHOR_NPUB }
    }

    /** An author lookup that finishes after Back neither closes the sheet nor opens the author's profile. */
    @Test
    fun backDropsAnAuthorLookupStillRunning() {
        openPackPage()
        val lookup = tapAuthor()

        pressBack()
        awaitMain { shows(BROWSER) && !shows(PACK) }
        finish(lookup)
        composeRule.waitForIdle()

        assertBrowserWithoutProfile()
    }

    /** Back also drops a lookup that finishes before the next frame takes the pack page away. */
    @Test
    fun backDropsAnAuthorLookupBeforeTheNextFrame() {
        openPackPage()
        val lookup = tapAuthor()
        composeRule.mainClock.autoAdvance = false

        composeRule.runOnUiThread { pressBackNow() }
        finish(lookup)
        composeRule.mainClock.scheduler.runCurrent()
        assertTrue("the pack page is already gone", shows(PACK))
        composeRule.mainClock.autoAdvance = true

        awaitMain { shows(BROWSER) && !shows(PACK) }
        assertBrowserWithoutProfile()
    }

    /** A pasted link opens its pack while the browser is still open. */
    @Test
    fun aPackLinkOpensItsPack() {
        openBrowser()
        openPackLink()

        finishPackLink()

        awaitMain { shows(PACK) }
    }

    /** Back drops a pasted link whose pack is found before the next frame takes the browser away. */
    @Test
    fun backDropsAPackLinkBeforeTheNextFrame() {
        openBrowser()
        openPackLink()
        composeRule.mainClock.autoAdvance = false

        composeRule.runOnUiThread { pressBackNow() }
        finishPackLink()
        composeRule.mainClock.scheduler.runCurrent()
        assertTrue("the browser is already gone", shows(BROWSER))
        composeRule.mainClock.autoAdvance = true

        awaitMain { !shows(BROWSER) }
        composeRule.waitForIdle()
        assertTrue("the picker is gone", shows(BROWSE))
        assertTrue("the pack opened after Back", !shows(PACK))
    }

    /** Closing the sheet drops a lookup that finishes while the sheet still slides away. */
    @Test
    fun closingDropsAnAuthorLookupWhileTheSheetHides() {
        openPackPage()
        val lookup = tapAuthor()
        composeRule.mainClock.autoAdvance = false

        startClosing()
        finish(lookup)
        composeRule.mainClock.scheduler.runCurrent()
        assertTrue("the lookup closed the sheet", open)
        composeRule.mainClock.autoAdvance = true

        awaitMain { !open }
        assertNull(state.pendingProfileNpub)
    }

    /** Closing also drops a pasted link whose pack is found while the sheet still slides away. */
    @Test
    fun closingDropsAPackLinkWhileTheSheetHides() {
        openBrowser()
        openPackLink()
        composeRule.mainClock.autoAdvance = false

        startClosing()
        finishPackLink()
        composeRule.mainClock.scheduler.runCurrent()
        composeRule.mainClock.advanceTimeByFrame()
        assertTrue("the sheet already closed", open)
        assertTrue("the pack opened in a closing sheet", !shows(PACK))
        composeRule.mainClock.autoAdvance = true

        awaitMain { !open }
    }

    /** Closes the sheet and stops while it still slides away. */
    private fun startClosing() {
        composeRule
            .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        composeRule.mainClock.advanceTimeBy(HIDE_START_MS)
        assertTrue("the sheet already closed", open)
    }

    /** Taps the pack's author and joins the lookup that is now waiting. */
    private fun tapAuthor(): Deferred<String> {
        composeRule.onNodeWithTag(AUTHOR).performClick()
        composeRule.waitForIdle()
        return CoroutineScope(Dispatchers.Unconfined).async { state.resolveNpubForDisplay(AUTHOR_HEX) }
    }

    /** Lets the lookup finish. The sheet joined it before [lookup], so its own result is queued by now. */
    private fun finish(lookup: Deferred<String>) {
        assertTrue("the lookup was not waiting", lookup.isActive)
        authorLookup.countDown()
        assertEquals(AUTHOR_NPUB, runBlocking { withTimeout(WAIT_MS) { lookup.await() } })
    }

    /** Pastes a pack link in the browser and leaves its lookup waiting. */
    private fun openPackLink() {
        composeRule.onNodeWithTag(LINK_TOGGLE).performClick()
        composeRule.onNodeWithTag(LINK_FIELD).performTextInput(LINK)
        composeRule.onNodeWithTag(LINK_FIELD).performImeAction()
        composeRule.waitForIdle()
        assertTrue("the lookup did not start", linkAsked.await(WAIT_MS, TimeUnit.MILLISECONDS))
    }

    /** Lets the link's lookup finish. Its result is queued for the sheet once a later task has run. */
    private fun finishPackLink() {
        linkLookup.countDown()
        transfers.submit {}.get(WAIT_MS, TimeUnit.MILLISECONDS)
    }

    /** The sheet is still open on the browser and no profile was asked for. */
    private fun assertBrowserWithoutProfile() {
        assertTrue("the sheet closed", open)
        assertTrue("the browser is gone", shows(BROWSER))
        assertNull(state.pendingProfileNpub)
    }

    /** Opens the sheet and goes through the pack browser to its only pack. */
    private fun openPackPage() {
        openBrowser()
        composeRule.onNode(hasText(TITLE)).performClick()
        awaitMain { shows(PACK) }
    }

    /** Opens the sheet from a conversation pane and goes to the pack browser with its only pack. */
    private fun openBrowser() {
        state =
            appState(
                marmotTransferDispatcher = transfers.asCoroutineDispatcher(),
                native =
                    native { name, args ->
                        when (name) {
                            "stickerPacks" -> if (args[1] == false) listOf(PACK_ROW) else emptyList<StickerPackFfi>()
                            "syncStickerPacks" -> Unit
                            "npub" -> AUTHOR_NPUB.also { authorLookup.await() }
                            "fetchStickerPack" -> if (args[1] == LINK) linkedPack() else error("Not on the relays")
                            "fetchStickerAsset" -> StickerAssetFfi(STICKER, ByteArray(0))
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
        // The first read resizes the sheet, which moves the target of a tap made meanwhile.
        awaitMain { conversation.stickerLibrary.hasLoadedInstalled }
        composeRule.onNodeWithTag(BROWSE).performClick()
        awaitMain { shows(BROWSER) && scrollsToPack() }
    }

    /** The pack behind [LINK], once the test lets its lookup finish. */
    private fun linkedPack(): StickerPackFfi {
        linkAsked.countDown()
        linkLookup.await()
        return PACK_ROW
    }

    /** Presses Back in the sheet's window, where the system sends it. */
    private fun pressBack() = composeRule.runOnIdle { pressBackNow() }

    /** Presses Back on the main thread without waiting for the app to settle. */
    @Suppress("DEPRECATION")
    private fun pressBackNow() = (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressed()

    /** Whether something tagged [tag] is on screen. */
    private fun shows(tag: String) = composeRule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    /** Scrolls the browser to its pack, or returns false while the pack is still being read. */
    private fun scrollsToPack() =
        runCatching { composeRule.onNodeWithTag(BROWSER).performScrollToNode(hasText(TITLE)) }
            .onFailure { if (it !is AssertionError) throw it }
            .isSuccess

    /** Runs main-thread work until [condition] holds. */
    private fun awaitMain(condition: () -> Boolean) =
        composeRule.waitUntil(WAIT_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }

    private companion object {
        const val WAIT_MS = 15_000L
        const val HIDE_START_MS = 48L
        const val BROWSE = "sticker.browse"
        const val BROWSER = "sticker.browser"
        const val PACK = "sticker.pack.toggle"
        const val AUTHOR = "sticker.pack.author"
        const val AUTHOR_NPUB = "npub1author"
        const val TITLE = "Office cats"
        const val LINK_TOGGLE = "sticker.link.toggle"
        const val LINK_FIELD = "sticker.link"
        const val LINK = "naddr1cats"
        val AUTHOR_HEX = "cd".repeat(32)
        val COORDINATE = "30031:$AUTHOR_HEX:cats"
        val STICKER =
            StickerFfi(
                COORDINATE,
                "wave",
                "https://example.invalid/wave.png",
                "ab".repeat(32),
                "image/png",
                null,
                null,
                null,
                null,
            )

        /** A pack without stickers is left out of the browser. */
        val PACK_ROW =
            StickerPackFfi(
                COORDINATE,
                AUTHOR_HEX,
                "cats",
                "ef".repeat(32),
                1uL,
                TITLE,
                null,
                null,
                listOf(STICKER),
                null,
                false,
            )
    }
}
