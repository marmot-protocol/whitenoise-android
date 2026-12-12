package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationCompletionOwner.DraftOperation
import dev.ipf.whitenoise.android.audio.ConversationDictationCompletionOwner.PasteResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationCompletionOwnerTest {
    /** Every explicit choice stays editable until the synchronous policy claim. */
    @Test
    fun latestExplicitChoiceWinsUntilCommitted() {
        val intent = ConversationDictationCompletionIntent()
        assertTrue(intent.choose(ConversationDictationDeliveryMode.SendOnFinish))
        assertTrue(intent.choose(ConversationDictationDeliveryMode.PasteIntoDraft))
        assertFalse(intent.choose(ConversationDictationDeliveryMode.SendOnFinish, automatic = true))
        assertEquals(ConversationDictationDeliveryMode.PasteIntoDraft, intent.mode)
        assertTrue(intent.choose(ConversationDictationDeliveryMode.SendOnFinish))
        intent.commit()
        assertFalse(intent.choose(ConversationDictationDeliveryMode.PasteIntoDraft))
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, intent.mode)
    }

    /** A thrown draft write is not a CAS conflict and must not trigger repeated writes or append fallback. */
    @Test
    fun pasteRetainsAfterOneThrowingWrite() {
        val draft = TextFieldValue("Draft", TextRange(5))
        val target = ConversationDictationTarget("account", "group", draft, 5L, ConversationDictationMode.InApp)
        var reads = 0
        var writes = 0
        val owner =
            ConversationDictationCompletionOwner(
                readDraft = { _, _ ->
                    reads += 1
                    ConversationDictationDraftSnapshot(draft, 5L)
                },
                writeDraft = { _, _, _, _ ->
                    writes += 1
                    throw IllegalStateException("draft store unavailable")
                },
            )
        val valid = { ConversationDictationTargetValidation.Available }
        val result = owner.paste(DraftOperation(7L, target, "recognized", 3, { 7L }, valid))
        assertEquals(PasteResult.Retained, result)
        assertEquals(1, reads)
        assertEquals(1, writes)
    }

    /** Unlock retries the captured CAS exactly; a later editor revision is never rebased. */
    @Test
    fun deferredRetryPreservesCapturedRevisionAndRejectsConcurrentEdits() {
        val f = DeferredDraftFixture()
        assertEquals(PasteResult.DeferredByHost, f.capture())
        f.revision = 6L
        assertEquals(PasteResult.Superseded, f.retry())
        assertEquals(listOf(5L), f.writtenRevisions)
        val exact = DeferredDraftFixture()
        exact.capture()
        exact.defer = false
        assertEquals(PasteResult.Accepted, exact.retry())
        assertEquals(listOf(5L, 5L), exact.writtenRevisions)
        assertEquals(PasteResult.Retained, exact.retry())
        assertEquals(2, exact.writtenRevisions.size)
    }

    /** Unknown, removed and replacement owners cannot turn a deferred draft into a write. */
    @Test
    fun deferredRetryRequiresTheCapturedLiveOwnerAndAvailableTarget() {
        val f = DeferredDraftFixture()
        f.capture()
        f.validation = ConversationDictationTargetValidation.Indeterminate
        assertEquals(PasteResult.DeferredByHost, f.retry())
        f.validation = ConversationDictationTargetValidation.DefinitelyRemoved
        assertEquals(PasteResult.Retained, f.retry())
        f.currentSession = 8L
        assertEquals(PasteResult.Abandoned, f.retry())
        assertEquals(listOf(5L), f.writtenRevisions)
    }

    private class DeferredDraftFixture {
        private val draft = TextFieldValue("Draft", TextRange(5))
        val target = ConversationDictationTarget("account", "group", draft, 5L, ConversationDictationMode.InApp)
        var revision = 5L
        var currentSession = 7L
        var validation: ConversationDictationTargetValidation = ConversationDictationTargetValidation.Available
        var defer = true
        val writtenRevisions = mutableListOf<Long>()
        val owner =
            ConversationDictationCompletionOwner(
                readDraft = { _, _ -> ConversationDictationDraftSnapshot(draft, revision) },
                writeDraft = { _, _, _, _ -> error("Typed completion writer must own this operation") },
                completionWrite = { _, _, expected, _ ->
                    writtenRevisions.add(expected)
                    if (defer) {
                        ConversationDictationDraftWrite.DeferredByHost
                    } else {
                        ConversationDictationDraftWrite.Written(6L)
                    }
                },
            )

        fun capture() = owner.paste(DraftOperation(7L, target, "recognized", 3, { currentSession }, { validation }))

        fun retry() = owner.retryDeferred(7L, target)
    }
}
