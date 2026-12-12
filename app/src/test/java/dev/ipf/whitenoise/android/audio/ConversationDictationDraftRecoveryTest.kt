package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftRecovery.Options
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftRecovery.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
internal class ConversationDictationDraftRecoveryTest {
    /** A rejected host write preserves the earlier clear's payload restoration until it settles. */
    @Test
    fun deferredRestorationSurvivesUnavailableWriteWithoutAnEarlierReceipt() {
        val f = Fixture()
        f.edit("")
        val emptied = f.draft.revision
        f.reject = true
        assertEquals(
            Result.Unavailable,
            f.recoverResult(1L, "tail", options = Options(restoreCapturedPrefix = true, ownedEmptyRevision = emptied)),
        )
        f.reject = false
        assertTrue(f.recover("tail"))
        assertEquals("Draft tail", f.text)
        assertTrue(f.recover("tail"))
        assertEquals(1, f.writes)
    }

    /** Deferred old-owner restoration cannot replace newer editor content or survive reset/consumption. */
    @Test
    fun deferredRestorationRespectsEditsDiscardAndSubmittedConsumption() {
        for (settlement in listOf("edit", "reset", "submitted", "replacement")) {
            val f = Fixture()
            f.edit("")
            f.reject = true
            assertEquals(Result.Unavailable, f.recoverResult(1L, "tail", options = Options(true, f.draft.revision)))
            f.reject = false
            when (settlement) {
                "edit" -> {
                    f.edit("New edit")
                    assertTrue(f.recover("tail"))
                    assertEquals("New edit Draft tail", f.text)
                }
                "submitted" -> {
                    f.recovery.consumeSubmittedTranscript(1L, f.target, "tail")
                    assertTrue(f.recover("tail next"))
                    assertEquals("next", f.text)
                }
                else -> {
                    if (settlement == "reset") f.recovery.reset()
                    assertTrue(f.recover("tail", session = 2L))
                    assertEquals("tail", f.text)
                }
            }
        }
    }

    @Test
    fun submittedPrefixRemainsConsumedAcrossNewEditsAndTailRecovery() {
        for (edited in listOf("", "another message", "Draft first edited")) {
            val f = Fixture()
            assertTrue(f.recover("first"))
            f.clearDispatch()
            f.recovery.consumeSubmittedTranscript(1, f.target, "first")
            f.edit(edited)
            val expected = listOf(edited, "recovered tail").filter(String::isNotBlank).joinToString(" ")
            assertTrue(f.recover("first recovered tail"))
            assertEquals(expected, f.text)
            assertNull(f.sendTarget())
            assertTrue(f.recover("first recovered tail"))
            assertEquals(expected, f.text)
        }
    }

    /** Finishing Send takes the edited recovered composer; Retry still requires the unedited recovery. */
    @Test
    fun finishingSendHonorsComposerEditsButNeverASubmittedTranscript() {
        val f = Fixture()
        assertEquals(f.target, f.sendTarget(honorEdits = true))
        assertTrue(f.recover("first"))
        f.edit("Pasted Draft first")
        assertNull(f.sendTarget())
        val admission = f.sendTarget(honorEdits = true)
        assertEquals("Pasted Draft first", admission?.capturedDraft?.text)
        assertEquals(f.draft.revision, admission?.capturedDraftRevision)

        f.clearDispatch()
        assertNull(f.sendTarget(honorEdits = true))
        f.recovery.consumeSubmittedTranscript(1, f.target, "first")
        f.edit("another message")
        assertNull(f.sendTarget(honorEdits = true))
        assertTrue(f.recover("first tail"))
        assertEquals("another message tail", f.text)
        assertNull(f.sendTarget(honorEdits = true))
    }

    @Test
    fun repeatedFailureAndNewTailKeepOneTranscript() {
        val f = Fixture()
        assertTrue(f.recover("first"))
        assertTrue(f.recover("first"))
        assertEquals(1, f.writes)
        assertTrue(f.recover("first second"))
        assertEquals("Draft first second", f.text)
        val admission = f.sendTarget()
        assertNotNull(admission)
        assertEquals(f.draft.revision, admission?.capturedDraftRevision)
        assertEquals("Draft first second", conversationDictationSendRequest(f.target, "first second")?.payload)
    }

    @Test
    fun newerEditsReceiveOnlyTheNewSuffixAndAreNotAbsorbedByRetrySend() {
        val f = Fixture()
        f.recover("first")
        f.edit("Draft first edited")
        f.recover("first second")
        f.recover("first second third")
        assertEquals("Draft first edited second third", f.text)
        assertNull(f.sendTarget())
    }

    @Test
    fun repeatedRecoveryReportsOnlyNewAcceptedWrites() {
        val f = Fixture()
        assertEquals(Result.Written, f.recoverResult(1, "first"))
        assertEquals(Result.AlreadyPresent, f.recoverResult(1, "first"))
        assertEquals(1, f.writes)
        assertEquals(Result.Written, f.recoverResult(1, "first second"))
        assertEquals("Draft first second", f.text)
        assertEquals(2, f.writes)
    }

    @Test
    fun editedDraftCannotReuseAnOldTranscriptReceipt() {
        listOf("Draft", "New text", "Draft first", "").forEach { edited ->
            val f = Fixture()
            assertTrue(f.recover("first"))
            f.edit(edited)
            assertEquals(Result.Superseded, f.recoverResult(1, "first"))
            assertTrue(f.hasSaved("first"))
            assertFalse(f.recover("first"))
            assertEquals(edited, f.text)
            assertEquals(1, f.writes)
            assertNull(f.sendTarget())
        }
    }

    @Test
    fun newSuffixRespectsRemovalOfThePreviousInsertion() {
        val f = Fixture()
        assertTrue(f.recover("first"))
        f.edit("New text")
        assertTrue(f.recover("first second"))
        assertEquals("New text second", f.text)
        assertNull(f.sendTarget())
    }

    @Test
    fun editsBeforeTheFailureRemainThroughFurtherRecognition() {
        val f = Fixture()
        f.edit("New draft")
        f.recover("first")
        f.recover("first second")
        assertEquals("New draft first second", f.text)
        assertNull(f.sendTarget())
    }

    @Test
    fun ourOwnClearAndRestoreKeepTheRecoveredSendFence() {
        val f = Fixture()
        f.recover("first")
        val saved = f.text
        f.clearDispatch()
        f.restoreDispatch(saved)
        assertEquals(Result.AlreadyPresent, f.recoverResult(1, "first"))
        assertEquals(1, f.writes)
        assertEquals(saved, f.text)
        assertEquals(f.draft.revision, f.sendTarget()?.capturedDraftRevision)
    }

    @Test
    fun anEditToOurEmptiedDraftPreservesTheEntireUnsentPayloadOnce() {
        val f = Fixture()
        f.recover("first")
        f.clearDispatch()
        f.edit("New draft")
        f.recover("first")
        f.recover("first")
        assertEquals("New draft Draft first", f.text)
        assertNull(f.sendTarget())
    }

    @Test
    fun aFailedFirstSendPreservesItsClearedCapturedPrefix() {
        val f = Fixture()
        f.edit("")
        val empty = f.draft.revision
        assertTrue(f.recover("first", options = Options(restoreCapturedPrefix = true, ownedEmptyRevision = empty)))
        assertEquals("Draft first", f.text)
        assertNotNull(f.sendTarget())
    }

    @Test
    fun ownedEmptyRecoveryBypassesTheSameTranscriptShortcut() {
        val f = Fixture()
        assertTrue(f.recover("first"))
        f.edit("")
        val options = Options(restoreCapturedPrefix = true, ownedEmptyRevision = f.draft.revision)
        assertEquals(Result.Written, f.recoverResult(1, "first", options = options))
        assertEquals("Draft first", f.text)
        assertNotNull(f.sendTarget())
    }

    @Test
    fun rejectedWritesRetainTheTextForAutomaticRecoveryLater() {
        val f = Fixture()
        f.reject = true
        assertFalse(f.recover("first"))
        assertEquals("Draft", f.text)
        f.reject = false
        assertTrue(f.recover("first"))
        assertEquals("Draft first", f.text)
    }

    @Test
    fun replayWordingChangesDoNotRepeatARepresentedPrefixAfterEditing() {
        val f = Fixture()
        f.recover("first second")
        f.edit("Draft first second edited")
        assertTrue(f.recover("First, SECOND third"))
        assertEquals("Draft first second edited third", f.text)
        assertTrue(f.recover("first second third fourth"))
        assertEquals("Draft first second edited third fourth", f.text)
        assertTrue(f.recover("FIRST, second, third fourth fifth"))
        assertEquals("Draft first second edited third fourth fifth", f.text)
        assertNull(f.sendTarget())
    }

    @Test
    fun aDifferentUnrepresentedResultIsNotBlindlyAppendedAfterEditing() {
        val f = Fixture()
        f.recover("first preview")
        f.edit("Draft first preview edited")
        assertFalse(f.recover("first corrected result"))
        assertEquals("Draft first preview edited", f.text)
        assertNull(f.sendTarget())
    }

    @Test
    fun aFullyRewrittenProviderResultCannotDuplicateAnEditedDraft() {
        val f = Fixture()
        f.recover("blue sky")
        f.edit("Draft blue sky edited")
        assertFalse(f.recover("green fields"))
        assertEquals("Draft blue sky edited", f.text)
        assertNull(f.sendTarget())
    }

    @Test
    fun historicalSaveDoesNotCoverAnotherTranscriptOrAnUnrestoredDispatchClear() {
        val f = Fixture()
        assertFalse(f.hasSaved("first"))
        f.recover("first")
        assertTrue(f.hasSaved(" first "))
        assertFalse(f.recovery.hasSavedTranscript(2, f.target, "first"))
        assertFalse(f.recovery.hasSavedTranscript(1, f.target.copy(groupIdHex = "other"), "first"))
        assertFalse(f.hasSaved("first second"))
        assertFalse(f.hasSaved("rewritten"))
        f.clearDispatch()
        f.reject = true
        assertEquals(Result.Unavailable, f.recoverResult(1, "first"))
        assertFalse(f.hasSaved("first"))
        assertFalse(f.hasSaved("first", verified = false))
        f.reject = false
        assertTrue(f.recover("first"))
        assertEquals("Draft first", f.text)
        assertTrue(f.hasSaved("first"))
    }

    @Test
    fun failedReadKeepsOwnershipButProtectsRecoveryUntilTheDraftCanBeVerified() {
        listOf(null, "Edited text", "", "Draft first").forEach { edited ->
            val f = Fixture()
            f.recover("first")
            if (edited != null) f.edit(edited)
            f.rejectRead = true
            assertEquals(Result.Unavailable, f.recoverResult(1, "first"))
            assertTrue(f.recovery.owns(1, f.target))
            assertFalse(f.hasSaved("first"))
            assertTrue(f.hasSaved("first", verified = false))
            assertFalse(f.recovery.hasSavedTranscript(2, f.target, "first", requireVerifiedRecovery = false))
            assertFalse(f.hasSaved("first second", verified = false))
            assertNull(f.sendTarget())
            assertEquals(1, f.writes)
            f.rejectRead = false
            assertEquals(if (edited == null) Result.AlreadyPresent else Result.Superseded, f.recoverResult(1, "first"))
            assertTrue(f.hasSaved("first"))
            assertEquals(edited ?: "Draft first", f.text)
            assertEquals(1, f.writes)
            if (edited != null) assertNull(f.sendTarget())
        }
    }

    @Test
    fun unavailableAttemptsForOtherIdentitiesCannotChangeTheSavedReceipt() {
        val f = Fixture()
        f.recover("first")
        f.rejectRead = true
        listOf(
            Triple(2L, f.target, "first"),
            Triple(1L, f.target.copy(groupIdHex = "other"), "first"),
            Triple(1L, f.target, "first second"),
        ).forEach { (session, target, transcript) ->
            assertEquals(Result.Unavailable, f.recovery.recoverWithResult(session, target, transcript))
            assertTrue(f.hasSaved("first"))
            assertTrue(f.recovery.owns(1, f.target))
            assertEquals(1, f.writes)
        }
    }

    @Test
    fun acceptedDispatchRestorationSettlesAnUnavailableRecoveryAttempt() {
        val f = Fixture()
        f.recover("first")
        val saved = f.text
        f.clearDispatch()
        f.rejectRead = true
        assertEquals(Result.Unavailable, f.recoverResult(1, "first"))
        assertFalse(f.hasSaved("first"))
        assertEquals("", f.text)
        f.restoreDispatch(saved)
        assertTrue(f.hasSaved("first"))
        f.rejectRead = false
        assertEquals(Result.AlreadyPresent, f.recoverResult(1, "first"))
        assertEquals(f.draft.revision, f.sendTarget()?.capturedDraftRevision)
        assertEquals(1, f.writes)
    }

    private class Fixture {
        var draft = ConversationDictationDraftSnapshot(TextFieldValue("Draft", TextRange(5)), 0)
        val target = ConversationDictationTarget("account", "group", draft.value, 0, ConversationDictationMode.InApp)
        var writes = 0
        var reject = false
        var rejectRead = false
        val text: String get() = draft.value.text
        val recovery =
            ConversationDictationDraftRecovery(
                read = { account, group ->
                    check(!rejectRead)
                    assertEquals("account", account)
                    assertEquals("group", group)
                    draft
                },
                write = { _, _, expected, value ->
                    if (reject || expected != draft.revision) {
                        null
                    } else {
                        writes++
                        draft = ConversationDictationDraftSnapshot(value, expected + 1)
                        draft.revision
                    }
                },
            )

        fun recover(
            transcript: String,
            session: Long = 1L,
            options: Options = Options(),
        ): Boolean = recovery.recover(session, target, transcript, options = options)

        fun recoverResult(
            session: Long,
            transcript: String,
            target: ConversationDictationTarget = this.target,
            options: Options = Options(),
        ): Result = recovery.recoverWithResult(session, target, transcript, options)

        fun hasSaved(
            transcript: String,
            verified: Boolean = true,
        ): Boolean = recovery.hasSavedTranscript(1, target, transcript, requireVerifiedRecovery = verified)

        fun sendTarget(honorEdits: Boolean = false) = recovery.sendTarget(1, target, honorEdits = honorEdits)

        fun clearDispatch() {
            edit("")
            recovery.updateDispatch(1, target, clearedRevision = draft.revision)
        }

        fun restoreDispatch(saved: String) {
            edit(saved)
            recovery.updateDispatch(1, target, restoredRevision = draft.revision)
        }

        fun edit(text: String) {
            draft = ConversationDictationDraftSnapshot(TextFieldValue(text, TextRange(text.length)), draft.revision + 1)
        }
    }
}
