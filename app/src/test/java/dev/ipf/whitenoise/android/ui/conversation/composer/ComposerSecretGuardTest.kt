package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.OutgoingSecretKind
import dev.ipf.whitenoise.android.state.ComposerAgentPrompt
import dev.ipf.whitenoise.android.translation.ComposerTranslationEdit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerSecretGuardTest {
    private val sampleNsec = "nsec1" + "q".repeat(58)
    private val sampleNcryptsec = "ncryptsec1" + "q".repeat(152)

    /** Verifies safe text bypasses the dialog and reaches the send callback immediately. */
    @Test
    fun safeTextSendsImmediatelyWithoutPausing() {
        val textState = ComposerTextState(TextFieldValue("hello world"))
        val guard = ComposerSecretGuard("chat", textState, isEditing = { false }, onDraftChange = { _, _ -> })
        var sentText: String? = null
        val wrapped = guard.wrapSend<() -> Unit> { text, _ -> sentText = text }

        wrapped("hello world") {}

        assertEquals("hello world", sentText)
        assertNull(guard.pendingSend)
    }

    /** Verifies sending an nsec pauses for confirmation, stays unsent on dismiss, and sends on confirm. */
    @Test
    fun nsecSendPausesUntilConfirmedOrDismissed() {
        val draft = "Check this: $sampleNsec"
        val textState = ComposerTextState(TextFieldValue(draft))
        var persistedDraft: TextFieldValue? = null
        val guard =
            ComposerSecretGuard(
                ownerKey = "chat",
                textState = textState,
                isEditing = { false },
                onDraftChange = { value, _ -> persistedDraft = value },
            )
        var sentCount = 0
        val wrapped = guard.wrapSend<() -> Unit> { _, _ -> sentCount++ }

        wrapped(draft) {}
        assertEquals(0, sentCount)
        assertEquals(OutgoingSecretKind.PrivateKey, guard.pendingSend?.kind)

        // Cancel leaves draft intact and does not send.
        guard.dismissPendingSend()
        assertNull(guard.pendingSend)
        assertEquals(0, sentCount)
        assertEquals(draft, textState.valueState.value.text)

        // Confirm sends anyway.
        wrapped(draft) {}
        guard.confirmPendingSend()
        assertNull(guard.pendingSend)
        assertEquals(1, sentCount)
        assertNull(persistedDraft)
    }

    /** Verifies Remove key strips secrets from the editor and persists the scrubbed draft outside edit mode. */
    @Test
    fun removeKeyStripsSecretAndPersistsDraftOutsideEditMode() {
        val textState = ComposerTextState(TextFieldValue("Help $sampleNsec please"))
        val draftUpdates = mutableListOf<Pair<String, Boolean>>()
        val guard =
            ComposerSecretGuard(
                ownerKey = "chat",
                textState = textState,
                isEditing = { false },
                onDraftChange = { value, changed -> draftUpdates += value.text to changed },
            )

        guard.requestSend(textState.valueState.value.text, onProceed = {})
        guard.removeKeyFromDraft()

        assertNull(guard.pendingSend)
        assertEquals("Help please", textState.valueState.value.text)
        assertEquals(listOf("Help please" to true), draftUpdates)
    }

    /** Verifies Remove key also strips a secret that only the edited translation carries, which Send would deliver. */
    @Test
    fun removeKeyStripsTheEditedTranslation() {
        val textState = ComposerTextState(TextFieldValue("Help"))
        textState.unsavedEdits.translation = ComposerTranslationEdit("Help", "de", "Hilfe $sampleNsec bitte")
        val guard = ComposerSecretGuard("chat", textState, isEditing = { false }, onDraftChange = { _, _ -> })

        guard.removeKeyFromDraft()

        assertEquals("Hilfe bitte", textState.unsavedEdits.translation?.text)
        assertEquals("Help", textState.valueState.value.text)
    }

    /** Verifies Remove key during an in-place message edit does not overwrite the persisted draft. */
    @Test
    fun removeKeyWhileEditingDoesNotOverwritePersistedDraft() {
        val textState = ComposerTextState(TextFieldValue(sampleNsec))
        var draftChanged = false
        val guard =
            ComposerSecretGuard(
                ownerKey = "chat",
                textState = textState,
                isEditing = { true },
                onDraftChange = { _, _ -> draftChanged = true },
            )

        guard.removeKeyFromDraft()

        assertEquals("", textState.valueState.value.text)
        assertFalse(draftChanged)
    }

    /** Verifies attachment captions containing a secret reset the in-flight callback on dismiss and send on confirm. */
    @Test
    fun attachmentCaptionSecretCancelsInFlightCallbackOnDismiss() {
        val textState = ComposerTextState(TextFieldValue(sampleNcryptsec))
        val prompt = ComposerAgentPrompt(sampleNcryptsec)
        val guard = ComposerSecretGuard("chat", textState, isEditing = { false }, onDraftChange = { _, _ -> })
        var delegateCalled = false
        var acceptedResult: Boolean? = null
        val wrapped =
            requireNotNull(
                guard.wrapSendAttachments { _, onResult ->
                    delegateCalled = true
                    onResult(true)
                },
            )

        wrapped(prompt) { acceptedResult = it }
        assertFalse(delegateCalled)
        assertEquals(OutgoingSecretKind.EncryptedPrivateKey, guard.pendingSend?.kind)

        guard.dismissPendingSend()
        assertFalse(delegateCalled)
        assertEquals(false, acceptedResult)

        // Confirming invokes the underlying attachment sender.
        wrapped(prompt) { acceptedResult = it }
        guard.confirmPendingSend()
        assertTrue(delegateCalled)
        assertEquals(true, acceptedResult)
    }
}
