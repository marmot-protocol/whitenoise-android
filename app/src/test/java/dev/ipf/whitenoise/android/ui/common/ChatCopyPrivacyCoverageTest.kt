package dev.ipf.whitenoise.android.ui.common

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.MessageDigest

/**
 * Invariant gate for #4623: decrypted chat content copied to the clipboard is marked
 * [ClipDescription.EXTRA_IS_SENSITIVE], so Android 13 and later keep it out of the copy preview, while public
 * values stay unmarked; and the scheduled clear of a copied secret stores only a salted HMAC of it, never a
 * plain SHA-256 another reader of WorkManager's database could match.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatCopyPrivacyCoverageTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val copier = ClipboardCopier(context, confirmCopied = {}, reportNotCopied = {})

    @Before
    fun useTestWork() {
        useTestWorkManager(context)
    }

    /** A copied message is hidden from previews but, unlike a secret, is not removed on a deadline. */
    @Test
    fun chatCopyIsMarkedSensitiveWithoutADeadline() {
        assertTrue(copier.copy(MESSAGE, sensitive = true))
        val clip = requireNotNull(clipboard.primaryClip)
        assertEquals(MESSAGE, clip.getItemAt(0).text.toString())
        assertTrue(clip.isMarkedSensitive())
        val pending = WorkManager.getInstance(context).getWorkInfosForUniqueWork(SENSITIVE_CLIP_CLEAR_WORK).get()
        assertTrue(pending.isEmpty())
    }

    /** Public values such as a public key keep the ordinary, previewable clip. */
    @Test
    fun publicCopyStaysUnmarked() {
        assertTrue(copier.copy(NPUB, "Public key", sensitive = false))
        assertFalse(requireNotNull(clipboard.primaryClip).isMarkedSensitive())
    }

    /** Android 11 and 12 ignore the flag, so the copy itself must still succeed there. */
    @Test
    @Config(sdk = [30])
    fun chatCopySucceedsBeforeAndroid13() {
        assertTrue(copier.copy(MESSAGE, sensitive = true))
        assertEquals(MESSAGE, clipboard.primaryClipPlainText(context))
    }

    /** A selection copy keeps its formatting, label and extras and gains only the sensitive flag. */
    @Test
    fun privateSelectionCopyKeepsTheClipAndMarksIt() =
        runTest {
            val delegate = RecordingClipboard()
            val selection = SelectionCopyClipboard(delegate, copier, sensitive = true) {}
            val data = ClipData.newHtmlText("message selection", MESSAGE, "<b>$MESSAGE</b>")
            data.description.extras = PersistableBundle().apply { putString(EXTRA_KEY, "kept") }

            selection.setClipEntry(ClipEntry(data))

            val written = requireNotNull(delegate.clipEntry).clipData
            assertSame(data, written)
            assertEquals("message selection", written.description.label)
            assertEquals("<b>$MESSAGE</b>", written.getItemAt(0).htmlText)
            assertEquals("kept", written.description.extras.getString(EXTRA_KEY))
            assertTrue(written.isMarkedSensitive())

            val report = ClipData.newPlainText("error", MESSAGE)
            SelectionCopyClipboard(delegate, copier, sensitive = false) {}.setClipEntry(ClipEntry(report))
            assertFalse(report.isMarkedSensitive())
        }

    /** The pending clear holds a per-copy salt and HMAC; the plain SHA-256 of the secret appears nowhere. */
    @Test
    fun secretClearStoresOnlyASaltedDigest() {
        val first = sensitiveClipClearInput(SECRET, CLIP_ID)
        val second = sensitiveClipClearInput(SECRET, CLIP_ID)

        val plainDigest = MessageDigest.getInstance("SHA-256").digest(SECRET.toByteArray(Charsets.UTF_8))
        for (input in listOf(first, second)) {
            assertFalse(LEGACY_DIGEST_KEY in input.keyValueMap)
            // Data keeps byte arrays boxed, so compare each stored array through its typed getter.
            assertFalse(input.keyValueMap.keys.any { input.getByteArray(it)?.contentEquals(plainDigest) == true })
            assertFalse(input.keyValueMap.values.any { it == SECRET })
        }
        val firstMac = requireNotNull(first.getByteArray(MAC_KEY))
        val firstSalt = requireNotNull(first.getByteArray(SALT_KEY))
        assertFalse(firstMac.contentEquals(second.getByteArray(MAC_KEY)))
        assertFalse(firstSalt.contentEquals(second.getByteArray(SALT_KEY)))
        val enqueue = appModuleSource("$UI/common/Clipboard.kt").functionBody("copySensitiveToClipboard")
        assertTrue(".setInputData(sensitiveClipClearInput(text, clipId))" in enqueue)
    }

    /** Every action that copies message text, a link from a message or attachment text asks for the flag. */
    @Test
    fun chatCopyActionsRequestTheSensitiveFlag() {
        val actions = appModuleSource("$UI/conversation/messages/MessageBubbleActions.kt")
        assertTrue("clipboard.copy(it, sensitive = true)" in actions.functionBody("copyMessageText"))
        assertTrue("clipboard.copy(url, sensitive = true)" in actions.functionBody("copyMarkdownLink"))
        val batch = appModuleSource("$UI/conversation/ConversationBottomBarSlot.kt")
        assertTrue("batch.clipboard.copy(batch.ui.copyText, sensitive = true)" in batch)
        val attachment = appModuleSource("$UI/conversation/media/TextAttachmentReader.kt")
        assertTrue("clipboard.copy(value, \"text attachment\", sensitive = true)" in attachment)
        val links = appModuleSource("$UI/medialibrary/MediaLibraryUrlTab.kt")
        assertTrue("clipboard.copy(entry.url, sensitive = true)" in links)
        val bubbleSelection = appModuleSource("$UI/conversation/messages/MessageTextSelection.kt")
        assertTrue("sensitive = true" in bubbleSelection.functionBodyOrExpression("rememberExitOnCopyClipboard"))
        val card = appModuleSource("$UI/conversation/nostr/NostrEventCards.kt")
        assertTrue("clipboard.copy(\"nostr:\$authoredReference\", \"Nostr event\", sensitive = true)" in card)
        val reader = appModuleSource("$UI/conversation/nostr/NostrEventViewers.kt")
        assertTrue("clipboard.copy(uri, \"Nostr event\", sensitive = true)" in reader)
    }

    /**
     * Every copy in the conversation and media library asks for the flag except the reviewed public values below, so
     * a new chat copy that passes `sensitive = false` fails here until it is added to [PUBLIC_CHAT_COPIES].
     */
    @Test
    fun conversationCopiesAreSensitiveUnlessListedPublic() {
        val ui = appModuleFile(UI)
        val publicCopies =
            listOf("conversation", "medialibrary")
                .flatMap { appModuleFile("$UI/$it").walkTopDown().filter { file -> file.extension == "kt" } }
                .flatMap { file ->
                    val source = file.readText()
                    COPY_CALL.findAll(source).map { call ->
                        val arguments = source.kotlinBlockFrom(call.range.last, call.value, '(', ')')
                        val path = file.relativeTo(ui).invariantSeparatorsPath
                        "$path: ${call.groupValues[1]}${arguments.replace(WHITESPACE, " ")}"
                    }
                }.filter { "sensitive = true" !in it }
                .sorted()
        assertEquals(PUBLIC_CHAT_COPIES, publicCopies)
    }

    /** Selectable text in a conversation is chat content, so it never uses the public selection clipboard. */
    @Test
    fun conversationSelectionUsesThePrivateClipboard() {
        val root = appModuleFile("$UI/conversation")
        val publicInConversation =
            root
                .walkTopDown()
                .filter { it.extension == "kt" && "publicSelectionClipboard(" in it.readText() }
                .map { it.relativeTo(root).invariantSeparatorsPath }
                .toList()
        assertEquals(emptyList<String>(), publicInConversation)
        val copierSource = appModuleSource("$UI/common/ClipboardCopier.kt")
        assertTrue("sensitive = true" in copierSource.functionBodyOrExpression("privateSelectionClipboard"))
    }

    private fun ClipData.isMarkedSensitive(): Boolean {
        val extras = description.extras ?: return false
        return extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE)
    }

    /** The declaration through its end, for both block and expression bodies. */
    private fun String.functionBodyOrExpression(name: String): String {
        val start = Regex("""\bfun\s+${Regex.escape(name)}\s*\(""").find(this)?.range?.first ?: error("Missing $name")
        val next = indexOf("\nfun ", start + 1).takeIf { it > 0 } ?: length
        val nextInternal = indexOf("\ninternal fun ", start + 1).takeIf { it > 0 } ?: length
        val nextPrivate = indexOf("\nprivate fun ", start + 1).takeIf { it > 0 } ?: length
        return substring(start, minOf(next, nextInternal, nextPrivate))
    }

    private class RecordingClipboard : Clipboard {
        var clipEntry: ClipEntry? = null

        override suspend fun getClipEntry(): ClipEntry? = clipEntry

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            this.clipEntry = clipEntry
        }
    }

    private companion object {
        const val UI = "src/main/java/dev/ipf/whitenoise/android/ui"
        const val MESSAGE = "See you at the usual place at nine"
        const val NPUB = "npub1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq"
        const val SECRET = "nsec1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq"
        const val CLIP_ID = "3f0c6a52-1c1e-4d38-9a39-8f6f3f1d2b77"
        const val EXTRA_KEY = "dev.ipf.whitenoise.android.test_extra"
        const val MAC_KEY = "copied_hmac_sha256"
        const val SALT_KEY = "copied_hmac_salt"
        const val LEGACY_DIGEST_KEY = "copied_sha256"
        val COPY_CALL =
            Regex(
                """\b(\w*(?:[Cc]lipboard|[Cc]opier)\.copy|copyToClipboard|(?:remember)?SelectionCopyClipboard)\s*\(""",
            )
        val WHITESPACE = Regex("""\s+""")

        /** Copies under the conversation that are public values rather than message content. */
        val PUBLIC_CHAT_COPIES =
            listOf(
                // The failed-delete diagnostic report holds counts and error codes, not message text.
                "conversation/ConversationBottomBarSlot.kt: " +
                    "clipboard.copy(batchDeleteDiagnosticReport(retryState), sensitive = false)",
                // Message details from the batch bar and the bubble: the message ID hex and the sender's npub.
                "conversation/ConversationScreen.kt: clipboard.copy(value, sensitive = false)",
                "conversation/messages/MessageBubbleOverlays.kt: clipboard.copy(value, sensitive = false)",
                // Links inside a public Nostr note opened in the reader, and its git clone addresses.
                "conversation/nostr/NostrEventReaderEmoji.kt: " +
                    "clipboard.copy(destination, copyLabel, sensitive = false)",
                "conversation/nostr/NostrEventViewers.kt: clipboard.copy(link, link, sensitive = false)",
            )
    }
}
