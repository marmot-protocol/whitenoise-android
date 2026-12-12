package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.state.MarkdownTranscriptScope
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** Verifies Markdown confirmation disclosure, cancellation, denied writes, and account-switch fencing (#5161). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MarkdownTranscriptSaveTest {
    @get:Rule
    val composeRule = createComposeRule()

    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun confirmationDialogShowsRangeAndUnencryptedWarningAndGatesPicker() {
        val resources = RuntimeEnvironment.getApplication().resources
        var confirmed = 0
        var dismissed = 0
        val ownerKey = mutableStateOf("owner-1")
        composeRule.setContent {
            WhiteNoiseTheme {
                MarkdownTranscriptConfirmDialog(
                    ownerKey = ownerKey.value,
                    scope = MarkdownTranscriptScope("2023-11-14", "2023-11-16"),
                    confirmEnabled = true,
                    onConfirm = { confirmed++ },
                    onDismiss = { dismissed++ },
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.waitForIdle()

        val expectedMessage =
            resources.getString(R.string.save_markdown_transcript_confirm_range, "2023-11-14", "2023-11-16")
        composeRule.onNodeWithText(expectedMessage).assertIsDisplayed()
        assertTrue(expectedMessage.contains("unencrypted", ignoreCase = true))

        composeRule.onNodeWithText(resources.getString(R.string.cancel)).performClick()
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.waitForIdle()
        assertEquals(0, confirmed)
        assertEquals(1, dismissed)

        ownerKey.value = "owner-2"
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(resources.getString(R.string.save_markdown_transcript_confirm)).performClick()
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.waitForIdle()
        assertEquals(1, confirmed)
    }

    @Test
    fun deniedStorageWriteDiscardsIncompleteOutputAndRemovesTemporaryFile() =
        runTest {
            var discarded = false
            val owner =
                TranscriptSaveOwner(
                    current = { true },
                    export = { dir -> File(dir, "transcript.md").apply { writeText("# Chat\n\nHello\n") } },
                )
            val failingOutput =
                object : OutputStream() {
                    override fun write(b: Int): Unit = throw IOException("storage write denied")

                    override fun write(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ): Unit = throw IOException("storage write denied")
                }

            var caught: Throwable? = null
            try {
                saveConversationTranscript(
                    cacheDir = temporary.root,
                    accountRef = "account-a",
                    owner = owner,
                    openOutput = { failingOutput },
                    discardOutput = { discarded = true },
                )
            } catch (error: IOException) {
                caught = error
            }

            assertTrue(caught is IOException)
            assertTrue("denied write must discard incomplete SAF destination", discarded)
            assertNoTemporaryFiles()
        }

    @Test
    fun switchingAccountWhilePreparingNeverWritesDestinationAndCleansTempFile() =
        runTest {
            var activeAccount = "account-a"
            var destinationOpened = false
            var discarded = false
            val owner =
                TranscriptSaveOwner(
                    current = { activeAccount == "account-a" },
                    export = { dir ->
                        val staged = File(dir, "transcript.md").apply { writeText("# Secret Chat\n") }
                        activeAccount = "account-b"
                        staged
                    },
                )

            var caught: Throwable? = null
            try {
                saveConversationTranscript(
                    cacheDir = temporary.root,
                    accountRef = "account-a",
                    owner = owner,
                    openOutput = {
                        destinationOpened = true
                        ByteArrayOutputStream()
                    },
                    discardOutput = { discarded = true },
                )
            } catch (cancelled: CancellationException) {
                caught = cancelled
            }

            assertTrue(caught is CancellationException)
            assertFalse("account switch during preparation must never open destination", destinationOpened)
            assertTrue("interrupted destination must be discarded", discarded)
            assertNoTemporaryFiles()
        }

    @Test
    fun cancellationWhilePreparingCleansStagedMarkdownDirectory() =
        runTest {
            val staged = CompletableDeferred<Unit>()
            val owner =
                TranscriptSaveOwner(
                    current = { true },
                    export = { dir ->
                        File(dir, "transcript.md").writeText("# Partial\n")
                        staged.complete(Unit)
                        awaitCancellation()
                    },
                )
            val job =
                launch {
                    saveConversationTranscript(
                        cacheDir = temporary.root,
                        accountRef = "account-a",
                        owner = owner,
                        openOutput = { error("Must not open destination after cancel") },
                        discardOutput = {},
                    )
                }
            staged.await()
            job.cancelAndJoin()
            assertNoTemporaryFiles()
        }

    private fun assertNoTemporaryFiles() {
        val dir = File(temporary.root, MediaCacheDirs.TRANSCRIPT_SAVES)
        assertTrue(!dir.exists() || dir.listFiles().orEmpty().isEmpty())
    }
}
