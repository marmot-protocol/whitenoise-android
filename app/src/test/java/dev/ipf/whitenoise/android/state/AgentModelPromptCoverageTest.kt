package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_CONTAINER_SIBLINGS
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRequestProgressTest.ModelChat
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerModelSendCheck
import dev.ipf.whitenoise.android.ui.conversation.composer.composerModelSendCheckFor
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
import org.junit.Assert.assertNull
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
        // A known model refusal ends the tap before it can wait for recipients, so Use cannot release a refused draft
        // later. A check still reading the recipients is not a refusal: that tap waits, then submits through the check.
        val refusal = composer.indexOf("modelCheck.refuses(outgoing)")
        val recipientCheck = composer.indexOf("modelCheck.admitsTap(outgoing")
        val composerCheck = composer.indexOf("modelCheck.submissionFor(outgoing")
        assertTrue(refusal in 0 until recipientCheck)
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

    /** A fresh Retry checks the actual model inside the publication boundary. */
    @Test
    fun textRetryUsesTheLiveModelGateAgain() {
        val source = appModuleSource("$MAIN/state/ConversationControllerSend.kt")
        val send = source.functionBody("publishTextWithRetry")
        assertTrue("if (retrying) {" in send)
        assertTrue("admitComposerTextModel(account, trimmed, replyTarget)" in send)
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
     * No send path keeps a draft for an unconfirmed model or sends one on a recovery. Enter and the Send button run one
     * submit, whose model check carries only the outgoing text and whether the draft's choices allow a prompt, and the
     * prompt it hands on carries no release. That check and native admission both decide with
     * [AgentModelChange.allowsPrompt]. Accepting the agent's current model only confirms it, so the recovery only ever
     * reads "Use" and the person sends the draft with a separate Send.
     */
    @Test
    fun noSendPathKeepsADraftForAnUnconfirmedModel() {
        val progress = AgentRequestProgress()
        val change = selection()
        progress.beginModelChange(change)
        progress.observeModelSession(change, null, now = 0L)
        val unconfirmed = requireNotNull(progress.modelChange(AGENT))
        assertFalse(unconfirmed.allowsPrompt(currentSession(), allowFollowUp = false))
        val reported = currentSession().copy(model = "current-model")
        progress.useCurrentModel(unconfirmed, reported)
        assertTrue(requireNotNull(progress.modelChange(AGENT)).allowsPrompt(reported, allowFollowUp = false))
        assertEquals("Use is counted, so it ends a Send waiting for its recipients", 1L, progress.modelAnswers)
        val dismissed = AgentRequestProgress()
        dismissed.beginModelChange(change)
        dismissed.observeModelSession(change, null, now = 0L)
        dismissed.dismissModelChange(requireNotNull(dismissed.modelChange(AGENT)))
        assertNull(dismissed.modelChange(AGENT))
        assertEquals("Dismiss is counted like Use", 1L, dismissed.modelAnswers)
        val blocked = ComposerModelSendCheck("hello", allowed = false)
        assertNull("Enter refuses the draft the disabled Send button refuses", blocked.submission("hello"))
        assertEquals("hola", blocked.submission("hola")?.text)
        assertTrue("a known refusal never waits", blocked.refuses("hello"))
        val reading = composerModelSendCheckFor("hello", mentions = null, modelAnswers = 0L) { true }
        assertFalse("a check still reading the recipients is no refusal, so Send waits", reading.refuses("hello"))
        assertNull("a waiting Send is sent only after a recheck", reading.submission("hello"))
        assertTrue(composerModelSendCheckFor("hello", emptySet(), modelAnswers = 0L) { false }.refuses("hello"))

        val composer = appModuleSource("$MAIN/ui/conversation/composer/ComposerBar.kt").functionBody("ComposerBar")
        assertTrue("the Send button submits", "onSend = { submitMessage() }" in composer)
        assertTrue("Enter submits the same way", "else submitMessage()" in composer)
        assertTrue("the Send button is enabled by the same check", "modelCheck.allowed &&" in composer)
        val check = appModuleSource("$MAIN/ui/conversation/composer/ComposerModelSendCheck.kt")
        // No field can hold a draft for later: the count only ends a Send that waits for its recipients, and the
        // capture only tells whether the draft that Send was pressed on has changed.
        assertEquals(
            listOf("outgoing", "allowed", "modelAnswers", "recipientsKnown", "captureTap"),
            check.constructorFields("data class ComposerModelSendCheck("),
        )
        val prompt = appModuleSource("$MAIN/state/AgentModelChange.kt")
        assertEquals(
            listOf("text", "recipientPreviewIsCurrent", "draftText", "exactText"),
            prompt.constructorFields("data class ComposerAgentPrompt("),
        )
        val gate = appModuleSource("$MAIN/ui/conversation/agent/ComposerAgentChrome.kt")
        assertTrue("allowsPrompt(" in gate.functionBody("buildComposerModelGate"))
        val admission = appModuleSource("$MAIN/state/AgentModelPromptSend.kt")
        assertTrue("allowsPrompt(" in admission.functionBody("admitAgentModelPrompt"))
        val notice = appModuleSource("$MAIN/ui/conversation/agent/AgentModelComposerNotice.kt")
        val labels = Regex("""R\.string\.agent_model_\w+_current""").findAll(notice).map { it.value }.toSet()
        assertEquals("the recovery only accepts the model", setOf("R.string.agent_model_use_current"), labels)
        assertTrue("Dismiss is counted as an answer", "progress.dismissModelChange(selected)" in notice)
    }

    /**
     * Blank-caption targeted attachments and follow-up multi-file chunks keep agent addressing, while current-session
     * settings stay editable on joined and ended sessions with rights enforced and own actions still gated.
     */
    @Test
    fun followUpAttachmentChunksKeepAgentAddressingAndJoinedSessionSettingsStayEditable() {
        val targetSend = appModuleSource("$MAIN/state/AgentMessageTargetSend.kt")
        val captionSend = targetSend.functionBody("sendAgentAddressedCaption")
        assertTrue("attachment captions allow blank targeted sends", "allowBlank = true" in captionSend)

        val launch = appModuleSource("$MAIN/ui/conversation/AttachmentCollectionLaunch.kt")
        val start = launch.functionBody("startCollectionSend")
        val plan = launch.functionBody("planCollectionOperation")
        assertTrue("collection send resolves follow-up agent mentions", "resolveFollowUpAgentMentions(" in start)
        assertTrue("planned operation records follow-up agent mentions", "followUpAgentMentions" in plan)

        val restore = appModuleSource("$MAIN/ui/conversation/AttachmentCollectionRestore.kt")
        val seed = restore.functionBody("seedPreparedChunk")
        assertTrue("follow-up chunks carry operation.followUpCaption", "operation.followUpCaption" in seed)

        val overview = appModuleSource("$MAIN/ui/conversation/agent/AgentOverview.kt")
        val overviewSection = overview.functionBody("AgentOverviewSection")
        assertTrue(
            "overview settings use actions rather than sessionActions",
            "AgentSettingsGroup(body.settings, rights, viewer, actions)" in overviewSection,
        )
        assertTrue(
            "overview own actions stay gated on sessionActions",
            "canRunOwnActions = rights.allowsPrompt(viewer) && sessionActions.canSend" in overviewSection,
        )

        val sessionContent = appModuleSource("$MAIN/ui/conversation/agent/AgentSessionContent.kt")
        val controls = sessionContent.functionBody("AgentSessionControls")
        assertTrue(
            "activity session controls allow settings without sessionCanSend",
            "val allowed = actions.enabled && rights.allowsChange(setting, viewer)" in controls,
        )
        assertTrue(
            "activity session own actions stay gated on sessionCanSend",
            "val canRunOwnActions = canPrompt && sessionCanSend" in controls,
        )

        val selectorModel = appModuleSource("$MAIN/ui/conversation/agent/AgentSelectorModel.kt")
        val selectorSettings = selectorModel.functionBody("agentSelectorSettings")
        assertFalse("selector settings do not require sessionCanSend", "sessionCanSend" in selectorSettings)
        assertTrue("selector settings enforce rights", "allowsChange(setting, viewerPubkeyHex)" in selectorSettings)

        val requests = appModuleSource("$MAIN/state/ConversationControllerAgentRequests.kt")
        val currentSessionCheck = requests.functionBody("isCurrentAgentSession")
        assertTrue(
            "native session check accepts Set on current session",
            "request is AgentRequest.Set" in currentSessionCheck,
        )
    }

    /** The `val` parameters of the class whose declaration starts with [header], in order. */
    private fun String.constructorFields(header: String): List<String> =
        Regex("""^\s+val (\w+):""", RegexOption.MULTILINE)
            .findAll(substringAfter(header).substringBefore("\n)"))
            .map { it.groupValues[1] }
            .toList()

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
