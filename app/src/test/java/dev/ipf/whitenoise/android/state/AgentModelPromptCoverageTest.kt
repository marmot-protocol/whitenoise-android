package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_CONTAINER_SIBLINGS
import dev.ipf.whitenoise.android.ui.markdownDocumentPromptProfileReferenceBech32s
import dev.ipf.whitenoise.android.ui.mdCode
import dev.ipf.whitenoise.android.ui.mdCodeBlock
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdMention
import dev.ipf.whitenoise.android.ui.mdNostrUri
import dev.ipf.whitenoise.android.ui.mdParagraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only a matching model receipt can release a prompt for the affected agent and session. */
class AgentModelPromptCoverageTest {
    @Test
    fun onlyTheSameAgentSessionAndRequestCanConfirmTheExactModel() {
        val progress = AgentRequestProgress()
        val change = selection()
        progress.beginModelChange(change)
        progress.admitModelChange(change.target, change.token, AgentRequestAdmission("request"))

        val receipt = AgentModelSettlement(AGENT, "request", "row", "session", "new-model", false, 5L)
        val unrelated =
            listOf(
                receipt.copy(sender = OTHER),
                receipt.copy(requestId = "other-request"),
                receipt.copy(rowId = "new-row"),
                receipt.copy(session = "new-session"),
                receipt.copy(model = "other-model"),
                receipt.copy(version = null),
            )
        unrelated.forEach {
            progress.observeModelSettlements(sequenceOf(it))
            assertEquals(AgentModelChangeStatus.Pending, progress.modelChange(AGENT)?.status)
        }

        progress.confirm(AGENT, sequenceOf("request")) // A generic settlement has no session/model proof.
        assertEquals(AgentModelChangeStatus.Pending, progress.modelChange(AGENT)?.status)

        progress.observeModelSettlements(sequenceOf(receipt))
        val confirmed = requireNotNull(progress.modelChange(AGENT))
        assertEquals(AgentModelChangeStatus.Confirmed, confirmed.status)
        assertFalse(currentSession().copy(version = 4).reports(confirmed))
        assertTrue(currentSession().reports(confirmed))
    }

    @Test
    fun modelHoldsFollowTheRecipientsOfThePrompt() {
        val progress = AgentRequestProgress()
        val change = selection()
        progress.beginModelChange(change)

        assertEquals(listOf(change), progress.modelChangesForPrompt(emptySet(), true, null))
        assertTrue(progress.modelChangesForPrompt(emptySet(), false, OTHER).isEmpty())
        assertEquals(listOf(change), progress.modelChangesForPrompt(emptySet(), false, AGENT))
        assertEquals(listOf(change), progress.modelChangesForPrompt(setOf(AGENT), false, null))
        assertTrue(
            progress.modelChangesForPrompt(setOf(AGENT), false, null, setOf(OTHER)).isEmpty(),
        )
    }

    /** An agent that answers every group message is a recipient of a plain prompt, so its pending model holds it. */
    @Test
    fun anAgentAnsweringEveryMessageHoldsUnaddressedGroupPrompts() {
        val progress = AgentRequestProgress()
        val change = selection()
        progress.beginModelChange(change)
        assertTrue(progress.modelChangesForPrompt(emptySet(), false, null).isEmpty())

        progress.observeModelSession(change, currentSession().copy(answersUnaddressed = true), now = 0L)
        assertEquals(listOf(change), progress.modelChangesForPrompt(emptySet(), false, null))
        assertTrue(progress.modelChangesForPrompt(emptySet(), false, null, setOf(OTHER)).isEmpty())

        progress.observeModelSession(change, currentSession(), now = 0L)
        assertTrue(progress.modelChangesForPrompt(emptySet(), false, null).isEmpty())
    }

    /** A change whose session closed can be discarded, which frees Send and keeps the draft untouched. */
    @Test
    fun anUnconfirmedChangeWithNoOpenSessionCanBeDismissed() {
        val progress = AgentRequestProgress()
        val change = selection()
        progress.beginModelChange(change)
        progress.observeModelSession(change, null, now = 0L)
        val unconfirmed = requireNotNull(progress.modelChange(AGENT))
        assertEquals(AgentModelChangeStatus.Unconfirmed, unconfirmed.status)
        assertEquals(listOf(unconfirmed), progress.modelChangesForPrompt(emptySet(), true, null))

        progress.finishModelPrompt(unconfirmed)
        assertTrue(progress.modelChangesForPrompt(emptySet(), true, null).isEmpty())
    }

    @Test
    fun profileRecipientsComeFromParsedMentionsOutsideCodeAndAcrossTheOutgoingDocument() {
        val profile = "nprofile1profile"
        val document =
            mdDoc(
                List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { mdParagraph("ordinary text") } +
                    listOf(
                        mdCodeBlock("@npub1fenced"),
                        mdParagraph(mdCode("@npub1inline"), mdMention(AGENT_NPUB)),
                        mdParagraph(mdNostrUri(profile, MarkdownNostrHrpFfi.NPROFILE)),
                    ),
            )

        assertEquals(setOf(AGENT_NPUB, profile), markdownDocumentPromptProfileReferenceBech32s(document))
    }

    @Test
    fun timeoutRefusalAndSessionReplacementRequireADeliberateRecovery() {
        val progress = AgentRequestProgress()
        val first = selection()
        progress.beginModelChange(first)
        progress.admitModelChange(first.target, first.token, AgentRequestAdmission("first"))
        progress.expireModelChange(requireNotNull(progress.modelChange(AGENT)), now = first.expiresAt)

        val expired = requireNotNull(progress.modelChange(AGENT))
        assertEquals(AgentModelChangeStatus.Unconfirmed, expired.status)
        assertEquals("first", progress.retiredModelAdmission(first.target.rowId))

        val retry = first.copy(token = "retry")
        progress.beginModelChange(retry)
        progress.admitModelChange(retry.target, first.token, AgentRequestAdmission("first"))
        progress.admitModelChange(retry.target, retry.token, AgentRequestAdmission("retry"))

        val oldReceipt = AgentModelSettlement(AGENT, "first", "row", "session", "new-model", false, 5L)
        progress.observeModelSettlements(sequenceOf(oldReceipt))
        assertEquals(AgentModelChangeStatus.Pending, progress.modelChange(AGENT)?.status)
        val refusal = oldReceipt.copy(requestId = "retry", model = null, refused = true)
        progress.observeModelSettlements(sequenceOf(refusal))
        val refused = requireNotNull(progress.modelChange(AGENT))
        assertEquals(AgentModelChangeStatus.Unconfirmed, refused.status)

        val replacement = currentSession().copy(rowId = "replacement", session = "next", model = "unchanged")
        progress.useCurrentModel(refused, replacement)
        val explicitlyAccepted = requireNotNull(progress.modelChange(AGENT))
        assertTrue(replacement.reports(explicitlyAccepted))
        assertFalse(currentSession().reports(explicitlyAccepted))

        progress.observeModelSession(explicitlyAccepted, currentSession(), now = 0L)
        assertEquals(AgentModelChangeStatus.Unconfirmed, progress.modelChange(AGENT)?.status)
    }

    @Test
    fun onlyASeparateChoiceCanSteerTheExactRunningTurn() {
        val progress = AgentRequestProgress()
        val change = selection().copy(status = AgentModelChangeStatus.Confirmed, confirmedVersion = 5L)
        val active = currentSession().copy(activeTurnRowId = "running")
        progress.beginModelChange(change)

        assertTrue(change.allowsPrompt(currentSession(), allowFollowUp = false))
        assertFalse(change.allowsPrompt(active, allowFollowUp = true))
        progress.setModelFollowUp(change, "running")
        val armed = requireNotNull(progress.modelChange(AGENT))
        assertFalse(armed.allowsPrompt(active, allowFollowUp = false))
        assertFalse(armed.allowsPrompt(active.copy(activeTurnRowId = "another"), allowFollowUp = true))
        assertTrue(armed.allowsPrompt(active, allowFollowUp = true))

        progress.observeModelSession(armed, currentSession(), now = 0L)
        val next = requireNotNull(progress.modelChange(AGENT))
        assertFalse(next.samePromptChoice(armed))
        assertTrue(next.allowsPrompt(currentSession(), allowFollowUp = false))
    }

    @Test
    fun typedAndDictatedTextUseTheGateBeforeOptimismOrNativeAdmission() {
        val mounted = appModuleSource("$MAIN/state/MountedComposerTextSend.kt")
        assertEquals(1, Regex("fun\\s+(\\w+\\.)*sendConversationText\\s*\\(").findAll(mounted).count())
        val app = appModuleSource("$MAIN/state/MountedComposerTextSend.kt").functionBody("sendConversationText")
        val detached = appModuleSource("$MAIN/state/DraftSend.kt").functionBody("sendDetachedDictationText")
        val dictation =
            appModuleSource("$MAIN/state/AppConversationDictation.kt").functionBody("sendDictationThroughMountedController")
        val composer = appModuleSource("$MAIN/ui/conversation/composer/ComposerBar.kt").functionBody("ComposerBar")

        assertTrue(app.indexOf("prepareMountedAgentModelPrompt(") in 0 until app.indexOf("controller.send("))
        assertTrue(detached.indexOf("admitAgentModelPrompt(") in 0 until detached.indexOf("sendComposerTextWithToken("))
        assertTrue("host.sendConversationText(" in dictation)
        assertTrue("rejectDictationDispatchBeforeTransport(request)" in dictation)
        assertTrue("request.onDispatchRejectedBeforeTransport()" in detached)
        assertTrue("allowFollowUp = false" in detached)
        assertTrue(composer.indexOf("modelCheck?.blocks(outgoing") in 0 until composer.indexOf("onSendWithPresentation(outgoing"))
        assertTrue("else submitMessage()" in composer)
    }

    private fun selection(): AgentModelChange =
        AgentModelChange(
            target = AgentRequestTarget("row", AGENT, isSession = true),
            session = "session",
            value = "new-model",
            token = "token",
            expiresAt = 45_000L,
        )

    private fun currentSession(): AgentModelSession =
        AgentModelSession(
            rowId = "row",
            session = "session",
            model = "new-model",
            foldsPromptsIntoActiveTurn = true,
            activeTurnRowId = null,
            version = 5L,
        )

    private companion object {
        const val MAIN = "src/main/java/dev/ipf/whitenoise/android"
        const val AGENT_NPUB = "npub1u0378clru0378clru0378clru0378clru0378clru0378clru03st0eups"
        const val AGENT = "e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3"
        const val OTHER = "other-agent"
    }
}
