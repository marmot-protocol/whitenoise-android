package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_CONTAINER_SIBLINGS
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRequestProgressTest.ModelChat
import dev.ipf.whitenoise.android.ui.markdownDocumentPromptProfileReferenceBech32s
import dev.ipf.whitenoise.android.ui.mdCode
import dev.ipf.whitenoise.android.ui.mdCodeBlock
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdMention
import dev.ipf.whitenoise.android.ui.mdNostrUri
import dev.ipf.whitenoise.android.ui.mdParagraph
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only a matching model receipt can release a prompt for the affected agent and session. */
class AgentModelPromptCoverageTest {
    /** Requires a receipt for the exact request, agent, session, model and reported version. */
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

    /** Send leaves a pending draft to the live observer. Leaving the chat restores detached recovery. */
    @Test
    fun onlyPendingModelsWithLiveObservationSkipSendTimeReplay() =
        runTest {
            val progress = AgentRequestProgress()
            val change = selection().copy(eventId = "request")
            assertFalse(progress.awaitingLiveModel(selection()))
            assertFalse(progress.awaitingLiveModel(change))
            val observer =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    progress.observeLiveSettlements { awaitCancellation() }
                }
            assertTrue(progress.awaitingLiveModel(change))
            assertFalse(progress.awaitingLiveModel(change.copy(status = AgentModelChangeStatus.Confirmed)))
            assertFalse(progress.awaitingLiveModel(change.copy(status = AgentModelChangeStatus.Unconfirmed)))
            observer.cancelAndJoin()
            assertFalse(progress.awaitingLiveModel(change))
        }

    /**
     * A Stop sent while the chat listens for replies keeps the read that confirms a model to the newest page, even
     * unanswered in a long chat. After a stream gap, the Stop goes back to the full read, which finds an older reply.
     */
    @Test
    fun anUnansweredStopCannotWidenTheReadThatConfirmsAModel() =
        runTest {
            val chat = ModelChat(progress = AgentRequestProgress { 0L })
            val progress = chat.progress
            val turn = AgentRequestTarget("turn", chat.agent)
            progress.begin(turn.rowId, turn.agent)
            progress.completeAdmission(turn.rowId, AgentRequestAdmission("stop"))
            val stop =
                chat.request.copy(
                    messageIdHex = "stop",
                    tags =
                        listOf(
                            MessageTagFfi(listOf("p", chat.agent)),
                            MessageTagFfi(listOf("e", turn.rowId)),
                            MessageTagFfi(listOf("details", """{"action":"interrupt"}""")),
                        ),
                )
            val refusal = chat.row.record.copy(kind = 9uL, tags = listOf(MessageTagFfi(listOf("settles", "stop"))))
            val history = listOf(refusal) + List(10_000) { chat.row.record } + chat.receipt
            val targets = listOf(chat.target, turn)
            val reads = mutableListOf<UInt>()
            val recover: suspend () -> Unit = {
                val revision = progress.historyRevision
                val native =
                    readAgentRequestHistory(listOf(chat.request, stop), targets, progress.requestReplay()) { limit ->
                        reads += limit
                        history.takeLast(limit.toInt())
                    }
                progress.reconcileHistory(native, targets, revision)
            }

            recover()
            assertEquals(listOf(32u), reads)
            assertEquals(AgentModelChangeStatus.Confirmed, progress.modelChange(chat.agent)?.status)
            assertEquals(AgentRequestStatus.AwaitingAgent, progress.status(turn.rowId))

            progress.watchSettlementStream { error("Failed to open") }
            recover()
            assertEquals(AgentRequestStatus.Idle, progress.status(turn.rowId))
            assertTrue(progress.admittedEventIds.isEmpty())
        }

    /** Keeps an unrelated group recipient available while the selected agent waits. */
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

    /** The initial session choice holds plain group text even before the first session observation. */
    @Test
    fun anAgentAnsweringEveryMessageHoldsUnaddressedGroupPrompts() {
        val progress = AgentRequestProgress()
        val change = selection()
        progress.beginModelChange(change, answersUnaddressed = true)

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

    /** Uses all native profile references outside code, including those past the renderer limit. */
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

    /** Keeps failed choices held until the person explicitly accepts a live model or dismisses the choice. */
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

    /** Only lets an explicit follow-up steer the same turn that was active when it was selected. */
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

    /** Pins prompt validation ahead of optimism and ahead of the detached native send. */
    @Test
    fun typedAndDictatedTextUseTheGateBeforeOptimismOrNativeAdmission() {
        val mounted = appModuleSource("$MAIN/state/MountedComposerTextSend.kt")
        assertEquals(1, Regex("fun\\s+(\\w+\\.)*sendConversationText\\s*\\(").findAll(mounted).count())
        val app = appModuleSource("$MAIN/state/MountedComposerTextSend.kt").functionBody("sendConversationText")
        val draft = appModuleSource("$MAIN/state/DraftSend.kt")
        val detached = draft.functionBody("sendDetachedDictationText")
        val dictation =
            appModuleSource("$MAIN/state/AppConversationDictation.kt")
                .functionBody("sendDictationThroughMountedController")
        val composer = appModuleSource("$MAIN/ui/conversation/composer/ComposerBar.kt").functionBody("ComposerBar")

        assertTrue(app.indexOf("prepareAgentAddressedComposerPrompt(") in 0 until app.indexOf("controller.send("))
        val detachedCheck = detached.indexOf("admitAgentModelPrompt(")
        assertTrue(detachedCheck in 0 until detached.indexOf("admitDetachedDictationText("))
        val admission = appModuleSource("$MAIN/state/DetachedDictationAdmission.kt")
        assertTrue("sendComposerTextWithToken(" in admission.functionBody("admitDetachedDictationText"))
        assertTrue("host.sendConversationText(" in dictation)
        assertTrue("rejectDictationDispatchBeforeTransport(request)" in dictation)
        assertTrue("request.rejectDetachedSend()" in detached)
        assertTrue("onDispatchRejectedBeforeTransport()" in admission.functionBody("rejectDetachedSend"))
        assertTrue("allowFollowUp = false" in detached)
        val recipientCheck = composer.indexOf("recipientPreview.allowsSubmission(outgoing)")
        val composerCheck = composer.indexOf("modelCheck.submissionFor(outgoing")
        assertTrue(recipientCheck in 0 until composerCheck)
        assertTrue(composerCheck in 0 until composer.indexOf("onSendWithPresentation(prompt"))
        assertTrue("else submitMessage()" in composer)
    }

    /** Attachment Send keeps the gate after final caption addressing and before the handoff. */
    @Test
    fun addressedAttachmentCaptionWaitsForModelBeforeHandoff() {
        val source = appModuleSource("$MAIN/state/AgentMessageTargetSend.kt")
        val caption = source.functionBody("sendAgentAddressedCaption")
        val prepare = source.functionBody("prepareAgentAddressedComposerPrompt")
        val address = prepare.indexOf("addressGroupTextForAgent(")
        val gate = prepare.indexOf("prepareMountedAgentModelPrompt(")
        val recheck = prepare.indexOf("takeIf { sameRoute() }")
        assertTrue(address in 0 until gate)
        assertTrue(gate in 0 until recheck)
        val preview =
            appModuleSource("$MAIN/ui/conversation/agent/AgentModelComposerNotice.kt")
                .functionBody("rememberComposerAgentMentions")
        val previewAddress = preview.indexOf("addressGroupTextForAgent(")
        val previewMentions = preview.indexOf("readAgentPromptMentions(")
        assertTrue(previewAddress in 0 until previewMentions)
        val prepareCaption = caption.indexOf("prepareAgentAddressedComposerPrompt(")
        assertTrue(prepareCaption in 0 until caption.indexOf("send(prompt.text)"))
        assertTrue("allowFollowUp = false" in caption)
        val staged =
            appModuleSource("$MAIN/ui/conversation/ConversationStagedAttachments.kt").functionBody("confirmAndSend")
        val consent = staged.indexOf("confirmThen(")
        val addressCaption = staged.indexOf("sendAgentAddressedCaption(")
        val submitCaption = staged.indexOf("sendWithCaption(addressed,")
        assertTrue(consent in 0 until addressCaption && addressCaption < submitCaption)
        val upload = appModuleSource("$MAIN/state/ConversationControllerMedia.kt").functionBody("performMediaUpload")
        assertTrue(upload.indexOf("uploadComposerMediaWithToken(") in 0 until upload.indexOf("publishQueuedMedia("))
        val media = appModuleSource("$MAIN/state/AgentModelMediaSend.kt").functionBody("publishQueuedMedia")
        assertTrue(media.indexOf("admitComposerMediaAgentPrompt(") in 0 until media.indexOf("admitRetainedMedia("))
    }

    /** Both a recovered Send and a fresh Retry check the actual model inside the publication boundary. */
    @Test
    fun textRetryUsesTheLiveModelGateAgain() {
        val source = appModuleSource("$MAIN/state/ConversationControllerSend.kt")
        val send = source.functionBody("publishTextWithRetry")
        assertTrue("expectedModelChoices != null || retrying" in send)
        assertTrue(send.indexOf("commitLockUnless(") in 0 until send.indexOf("publishAdmittedComposerText("))
        val publication =
            appModuleSource("$MAIN/state/ConversationControllerTextSend.kt").functionBody("publishAdmittedComposerText")
        val publicationCheck = publication.indexOf("checkModel?.invoke()")
        assertTrue(publicationCheck in 0 until publication.indexOf("publishComposerTextOnce("))
        val emoji = source.functionBody("commitPublishLock")
        assertTrue(emoji.indexOf("withGroupCommitLock(") in 0 until emoji.indexOf("checkModel?.let"))
        assertTrue(emoji.indexOf("checkModel?.let") in 0 until emoji.indexOf("publish()"))
    }

    /**
     * The recovery that accepts an agent's current model says it sends only while a Send is held for that exact choice
     * and the draft still owns it. Accepting the model then releases that Send once.
     */
    @Test
    fun onlyAHeldSendMakesTheModelRecoverySendAndItSaysSo() {
        val progress = AgentRequestProgress()
        val change = selection()
        progress.beginModelChange(change)
        progress.observeModelSession(change, null, now = 0L)
        val unconfirmed = requireNotNull(progress.modelChange(AGENT))
        val held = progress.heldSend
        val composer = Any()
        val draft = AgentModelPromptChoices(setOf(AGENT), listOf(unconfirmed))
        held.showOutgoing(composer, "hello", draft)
        assertFalse("nothing was sent, so recovery only accepts the model", held.sends(unconfirmed, composer))

        var draftOwnsSend = true
        held.captureRefusal("hello", composer) { draftOwnsSend }(draft)
        assertTrue(held.sends(unconfirmed, composer))
        draftOwnsSend = false
        assertFalse("an edited or retargeted draft is never sent by recovery", held.sends(unconfirmed, composer))
        draftOwnsSend = true
        val retried = AgentModelPromptChoices(setOf(AGENT), listOf(unconfirmed.copy(token = "retry")))
        held.showOutgoing(composer, "hello", retried)
        assertFalse("a Send held for an older choice is not sent", held.sends(unconfirmed, composer))
        held.showOutgoing(composer, "hola", draft)
        assertFalse("a Send held for other outgoing text is not sent", held.sends(unconfirmed, composer))
        held.showOutgoing(composer, null, draft)
        assertFalse("a composer with nothing to send now sends nothing", held.sends(unconfirmed, composer))
        held.release(unconfirmed, unconfirmed.copy(value = "current-model"))
        assertEquals("a release the label called Use drops the Send, so it never sends later", 0L, held.releases)

        held.showOutgoing(composer, "hello", draft)
        held.captureRefusal("hello", composer) { true }(draft)
        assertTrue(held.sends(unconfirmed, composer))
        progress.useCurrentModel(unconfirmed, currentSession().copy(model = "current-model"))
        assertEquals(1L, held.releases)
        assertFalse(held.sends(unconfirmed, composer))

        val notice = appModuleSource("$MAIN/ui/conversation/agent/AgentModelComposerNotice.kt")
        val status = notice.functionBody("ComposerAgentModelStatus")
        assertTrue("progress.recoverySends(selected, textState, recipients)" in status)
        assertTrue("progress.useCurrentModel(selected, session)" in status)
        val recovery = appModuleSource("$MAIN/ui/conversation/agent/AgentModelRecoverySend.kt")
        assertTrue("heldSend.sends(selected, composer)" in recovery.functionBody("recoverySends"))
        // The label, the release and the claim share one check, so they can't drift apart.
        val heldSend = appModuleSource("$MAIN/state/AgentModelHeldSend.kt")
        assertTrue("goesOut(prompt, now?.text, now?.choices)" in heldSend.functionBody("sends"))
        assertTrue("goesOut(prompt, now?.text, now?.choices)" in heldSend.functionBody("release"))
        assertTrue("goesOut(it, outgoing, choices)" in heldSend.functionBody("take"))
        assertTrue("prompt.sendsAs(prompt.composer, text, choices)" in heldSend)
        // The composer that sends a released draft publishes the text and choices the label and the release compare.
        val composerCheck = appModuleSource("$MAIN/ui/conversation/composer/ComposerModelSendCheck.kt")
        val release = composerCheck.functionBody("SendReleasedDraft")
        assertTrue("held.showOutgoing(composer, sendable, choices)" in release)
        assertTrue("held.take(sendable, readChoices(), composer)" in release)
        // A pending translation leaves nothing to send, as Send itself decides.
        val observer = composerCheck.functionBody("ComposerModelSendObserver")
        assertTrue("translation.outgoingForSubmission(textState.valueState.value.text, null)" in observer)
        val actions = notice.functionBody("AgentModelNoticeActions")
        assertTrue("R.string.agent_model_send_with_current" in actions)
    }

    /**
     * Every input the held Send's owner, its recovery label, the release and the claim read is Compose snapshot state,
     * so a change the composition cannot see never leaves "Send with" on a draft the release would not send. A new
     * owner field fails here until its backing state is checked below.
     */
    @Test
    fun everyHeldSendInputIsSnapshotState() {
        val chrome = appModuleSource("$MAIN/ui/conversation/agent/ComposerAgentChrome.kt")
        val ownerFields =
            Regex("""^\s+val (\w+):""", RegexOption.MULTILINE)
                .findAll(chrome.substringAfter("data class ComposerModelSendOwner(").substringBefore("\n)"))
                .map { it.groupValues[1] }
                .toList()
        val expectedFields =
            listOf("account", "group", "runtime", "draftRevision", "replyVersion", "target", "roster", "direct")
        assertEquals(expectedFields + "sendWaits", ownerFields)
        val owner = chrome.functionBody("modelSendOwner")
        val reads =
            listOf(
                "account = boundAccountRef",
                "group = group.groupIdHex",
                "runtime = appState.runtimeGeneration",
                "draftRevision = textState.contentGeneration",
                "replyVersion = replySelectionVersion",
                "target = appState.currentControllerTargetHex(this)",
                "direct = isDirectConversation",
                "textState.agentAnswerPending",
                "conversationDictation.requiresComposerCompletion(",
            )
        reads.forEach { assertTrue("the owner reads $it", it in owner) }
        heldSendInputBacking().forEach { (file, declarations) ->
            val source = appModuleSource("$MAIN/$file")
            declarations.forEach { assertTrue("$file keeps $it", it in source) }
        }
        val targets = appModuleSource("$MAIN/state/AgentMessageTargetPreferences.kt")
        assertTrue(Regex("""\n\s+revision\n""").containsMatchIn(targets.functionBody("targetPubkeyHex")))
        assertTrue("revision += 1L" in targets.functionBody("updateTarget"))
        assertTrue("revision += 1L" in targets.functionBody("moveGroup"))
        // The timeline's cleared and teardown flags stay plain: they only turn true, which ends the owner for good, and
        // the release and the claim read them live.
        val heldSend = appModuleSource("$MAIN/state/AgentModelHeldSend.kt")
        val plainFields = Regex("""\bvar \w+(: [^=\n]+)? =""").findAll(heldSend).map { it.value }.toList()
        assertEquals("the held Send keeps every field in snapshot state", emptyList<String>(), plainFields)
    }

    /**
     * The state behind each held-Send owner field, including the shelf part of the owner, as source declarations that
     * must stay Compose snapshot state, keyed by file under the app's main source.
     */
    private fun heldSendInputBacking(): Map<String, List<String>> =
        mapOf(
            "state/ConversationController.kt" to
                listOf(
                    "var group by mutableStateOf(",
                    "var members by mutableStateOf<",
                    "var membersVerified by mutableStateOf(",
                    "var replySelectionVersion by mutableLongStateOf(",
                    "latestConversationKind: ChatConversationKindFfi? by derivedStateOf",
                    "val memberCount: Int by derivedStateOf",
                    "var editingMessageId by unsavedEdits::messageId",
                ),
            "state/ConversationUnsavedEdits.kt" to listOf("editedMessageId by mutableStateOf"),
            "state/AppState.kt" to
                listOf("var activeAccountRef by mutableStateOf(", "var runtimeGeneration by mutableIntStateOf("),
            "ui/conversation/composer/ComposerTextState.kt" to
                listOf("contentRevision by mutableLongStateOf(", "contentGeneration: Long get() = contentRevision"),
            "state/AgentAnswerWrites.kt" to listOf("pending by mutableIntStateOf("),
            "audio/ConversationDictationController.kt" to
                listOf("observedState: ConversationDictationState by mutableStateOf("),
            "state/AgentMessageTargetPreferences.kt" to listOf("revision by mutableLongStateOf("),
            "state/ScopedSettingsStore.kt" to listOf("composeView by mutableStateOf("),
            "state/BlockList.kt" to listOf("composeSnapshot by mutableStateOf("),
            "ui/conversation/ConversationMediaDraft.kt" to
                listOf(
                    "inputsRevision by mutableStateOf(",
                    "editsRevision by mutableStateOf(",
                    "currentAccountRef: String? by mutableStateOf(",
                ),
        )

    /** Creates a pending change with a fixed timeout relative to the test clock. */
    private fun selection(): AgentModelChange =
        AgentModelChange(
            target = AgentRequestTarget("row", AGENT, isSession = true),
            session = "session",
            value = "new-model",
            token = "token",
            expiresAt = 45_000L,
        )

    /** Reports the selected model with the same row, session and version as the test receipt. */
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
