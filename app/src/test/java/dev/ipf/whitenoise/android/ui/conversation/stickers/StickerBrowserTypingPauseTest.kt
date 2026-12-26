package dev.ipf.whitenoise.android.ui.conversation.stickers

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.StickerPackFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.STICKER_PACK_LIST_LIMIT
import dev.ipf.whitenoise.android.state.StickerLibrary
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.time.measureTime

/** Sticker search reads the packs on this device sooner while its reads are quick. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StickerBrowserTypingPauseTest {
    @get:Rule val composeRule = createComposeRule()

    private val clock = TestTimeSource()
    private val searches = mutableListOf<String>()
    private var open by mutableStateOf(true)
    private var release = CompletableDeferred(Unit)
    private var relaySyncs = 0
    private var readMillis = 0L
    private var failReads = false
    private var blankRead = CompletableDeferred(Unit)
    private var cached = emptyList<StickerPackFfi>()
    private val library =
        StickerLibrary(
            packs = { installedOnly, search ->
                if (!installedOnly) delay(readMillis)
                if (!installedOnly && !search.isNullOrBlank()) {
                    searches += search
                    withContext(NonCancellable) { release.await() }
                    check(!failReads) { "read failed" }
                    return@StickerLibrary emptyList()
                }
                if (installedOnly) return@StickerLibrary emptyList()
                blankRead.await()
                cached
            },
            syncPacks = { relaySyncs++ },
            fetchPack = { error("unused") },
            installPack = { error("unused") },
            uninstallPack = { error("unused") },
        )

    /** The first letter reads at once, the next one after the short wait. */
    @Test fun quickReadsShortenTheWait() {
        show()
        type("c")
        assertEquals(listOf("c"), searches)
        type("ca")
        assertEquals("the letter waits first", listOf("c"), searches)
        advance(SOONER_MILLIS)
        assertEquals(listOf("c", "ca"), searches)
    }

    /** A read that cannot be stopped is never overlapped; afterwards only the last text is read, without a sync. */
    @Test fun aSlowReadIsNeverOverlapped() {
        release = CompletableDeferred()
        show()
        val syncs = relaySyncs
        for (text in listOf("c", "ca", "cat")) {
            type(text)
            advance(LONG_AFTER_MILLIS)
        }
        assertEquals(listOf("c"), searches)
        release.complete(Unit)
        advance(LONG_AFTER_MILLIS)
        assertEquals(listOf("c", "cat"), searches)
        assertEquals("typing asks no relay", syncs, relaySyncs)
    }

    /** Clearing a search without matches shows the spinner, not "no packs", until the blank read answers. */
    @Test fun clearingANoMatchSearchNeverSaysThereAreNoPacks() {
        show()
        type("zz")
        advance(LONG_AFTER_MILLIS)
        composeRule.onNodeWithText(string(R.string.sticker_packs_no_matches)).assertExists()
        blankRead = CompletableDeferred()
        type("")
        composeRule.onNodeWithText(string(R.string.sticker_packs_none_on_relays)).assertDoesNotExist()
        blankRead.complete(Unit)
        advance(FRAMES_MILLIS)
        composeRule.onNodeWithText(string(R.string.sticker_packs_none_on_relays)).assertExists()
    }

    /** A quick read cut off at the native limit keeps the slow wait, although none of its packs are shown. */
    @Test fun aCappedReadDoesNotShortenTheWait() =
        runTest {
            val results = DiscoveryResults(testScheduler.timeSource)
            readMillis = SLOW_READ_MILLIS
            results.readAfterPause(library, "c")
            readMillis = 0L
            // Packs without stickers are filtered out here, after MDK counted them against its limit.
            cached = List(STICKER_PACK_LIST_LIMIT.toInt()) { emptyPack(it) }
            results.readAfterPause(library, "")
            assertTrue(results.packs.isEmpty())
            val waited = testScheduler.timeSource.measureTime { results.readAfterPause(library, "ca") }
            assertEquals(LONGEST_WAIT_MILLIS.milliseconds, waited)
        }

    /** The app's text for [id]. */
    private fun string(id: Int) = ApplicationProvider.getApplicationContext<Context>().getString(id)

    /** A cached pack that holds no sticker, so Discover leaves it out. */
    private fun emptyPack(index: Int) =
        StickerPackFfi(
            "30031:${"cd".repeat(32)}:$index",
            "cd".repeat(32),
            "$index",
            "ef".repeat(32),
            1uL,
            "$index",
            null,
            null,
            emptyList(),
            null,
            false,
        )

    /** Closing the browser while a letter waits drops its read. */
    @Test fun closingDropsAWaitingRead() {
        show()
        type("c")
        type("ca")
        composeRule.runOnIdle { open = false }
        composeRule.waitForIdle()
        advance(LONG_AFTER_MILLIS)
        assertEquals(listOf("c"), searches)
    }

    /** Clearing the field, and reloading while it is blank, read at once although the last read was slow. */
    @Test fun aBlankFieldNeverWaits() =
        runTest {
            val results = DiscoveryResults(testScheduler.timeSource)
            readMillis = SLOW_READ_MILLIS
            results.readAfterPause(library, "c")
            for (step in listOf("clear", "reload")) {
                val took = testScheduler.timeSource.measureTime { results.readAfterPause(library, "") }
                assertEquals(step, SLOW_READ_MILLIS.milliseconds, took)
            }
        }

    /** A failed read ends early, so the next letter still waits as long as the slow read before it asks. */
    @Test fun aFailedReadDoesNotShortenTheWait() =
        runTest {
            val results = DiscoveryResults(testScheduler.timeSource)
            readMillis = SLOW_READ_MILLIS
            results.readAfterPause(library, "c")
            readMillis = 0L
            failReads = true
            results.readAfterPause(library, "ca")
            assertTrue(results.failed)
            failReads = false
            val waited = testScheduler.timeSource.measureTime { results.readAfterPause(library, "cat") }
            assertEquals(LONGEST_WAIT_MILLIS.milliseconds, waited)
        }

    /** Shows the browser until it is closed, holding time still between the steps of a test. */
    private fun show() {
        composeRule.setContent {
            WhiteNoiseTheme {
                if (open) {
                    Column {
                        StickerBrowserPage(
                            library,
                            { _, _, _ -> },
                            onOpen = {},
                            onBack = {},
                            onClose = {},
                            clock = clock,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
    }

    /** Replaces the typed text and shows a few frames, far less than the wait before a read. */
    private fun type(text: String) {
        composeRule.onNodeWithTag("sticker.search").performTextReplacement(text)
        advance(FRAMES_MILLIS)
    }

    /** Lets [millis] of typing time pass. */
    private fun advance(millis: Long) {
        clock += millis.milliseconds
        composeRule.mainClock.advanceTimeBy(millis)
        composeRule.waitForIdle()
    }

    private companion object {
        const val FRAMES_MILLIS = 48L
        const val SOONER_MILLIS = 210L
        const val LONG_AFTER_MILLIS = 1_000L
        const val SLOW_READ_MILLIS = 600L
        const val LONGEST_WAIT_MILLIS = 250L
    }
}
