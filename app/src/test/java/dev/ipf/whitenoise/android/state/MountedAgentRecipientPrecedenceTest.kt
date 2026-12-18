package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.GROUP_ID
import dev.ipf.whitenoise.android.ui.mdCode
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdMention
import dev.ipf.whitenoise.android.ui.mdNostrUri
import dev.ipf.whitenoise.android.ui.mdParagraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class MountedAgentRecipientPrecedenceTest {
    /** Compares text and captions on the same controller, then changes that route during admission. */
    @Test
    @Suppress("LongMethod")
    fun explicitRecipientsReachTextAndCaptionsWithoutAddingTheDefault() =
        runTest {
            val savedAgent = "a0".repeat(32)
            val otherAgent = "b0".repeat(32)
            val person = "c0".repeat(32)
            val savedNpub = "npub1saved"
            val otherNpub = "npub1other"
            val otherProfile = "nprofile1other"
            val personNpub = "npub1person"
            val toOther = "Please answer nostr:$otherProfile"
            val toBoth = "@$savedNpub and nostr:$otherProfile"
            val toPerson = "For @$personNpub too"
            val withCode = "Show how `@$savedNpub` is formatted"
            val pickedCommand = "@$otherNpub /review"
            val bareCommand = "/compact"
            val otherMention = mdNostrUri(otherProfile, MarkdownNostrHrpFfi.NPROFILE)
            val documents =
                mapOf(
                    toOther to mdDoc(mdParagraph(otherMention)),
                    toBoth to mdDoc(mdParagraph(mdMention(savedNpub), otherMention)),
                    toPerson to mdDoc(mdParagraph(mdMention(personNpub))),
                    withCode to mdDoc(mdParagraph(mdCode("@$savedNpub"))),
                    pickedCommand to mdDoc(mdParagraph(mdMention(otherNpub))),
                )
            val ids =
                mapOf(
                    savedNpub to savedAgent,
                    otherProfile to otherAgent,
                    otherNpub to otherAgent,
                    personNpub to person,
                )
            val roster =
                listOf(AppGroupMemberRecordFfi(ACCOUNT_ID, ACCOUNT_REF, true)) +
                    listOf(savedAgent, otherAgent, person).map { AppGroupMemberRecordFfi(it, null, false) }
            val sent = mutableListOf<String>()
            val captions = mutableListOf<String>()
            val captionRefusals = mutableListOf<Boolean>()
            var onParse: () -> Unit = {}
            val native = parsedProfiles(savedNpub, documents, ids) { onParse() }
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                val app = scriptedMediaSendAppState(dispatcher, native)
                app.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), ACCOUNT_REF)
                app.knownAgentAccountsStore.rememberAll(ACCOUNT_REF, listOf(savedAgent, otherAgent))
                app.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, savedAgent)
                val controller = mountedController(app, roster, sent)
                app.attachConversationController(controller)
                try {
                    for (text in documents.keys + bareCommand) {
                        assertTrue(app.sendConversationText(controller, text))
                        app.sendAgentAddressedCaption(
                            controller,
                            ComposerAgentPrompt(text),
                            captionRefusals::add,
                            captions::add,
                        )
                        runCurrent()
                    }
                    val expected =
                        listOf(
                            toOther,
                            toBoth,
                            "@$savedNpub $toPerson",
                            "@$savedNpub $withCode",
                            pickedCommand,
                            "@$savedNpub $bareCommand",
                        )
                    assertEquals(expected, sent)
                    assertEquals(expected, captions)
                    assertTrue(captionRefusals.isEmpty())

                    assertTrue(
                        app.sendDictationTranscriptIfOriginUnchanged(
                            ConversationDictationSendRequest(
                                accountRef = ACCOUNT_REF,
                                groupIdHex = GROUP_ID,
                                expectedDraftRevision = app.composerDraftGeneration(ACCOUNT_REF, GROUP_ID),
                                expectedDraftText = "",
                                payload = toOther,
                            ),
                        ),
                    )
                    assertEquals(expected + toOther, sent)

                    val reply = StateRecords.messageRecord("b1".repeat(32), groupIdHex = GROUP_ID, sender = otherAgent)
                    controller.replyingTo = reply
                    val replyText = "Thanks for the answer"
                    assertTrue(app.sendConversationText(controller, replyText))
                    controller.replyingTo = reply
                    app.sendAgentAddressedCaption(
                        controller,
                        ComposerAgentPrompt(replyText),
                        captionRefusals::add,
                        captions::add,
                    )
                    runCurrent()
                    assertEquals(expected + toOther + replyText, sent)
                    assertEquals(expected + replyText, captions)
                    assertTrue(captionRefusals.isEmpty())
                    controller.replyingTo = null

                    onParse = { app.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, otherAgent) }
                    app.sendAgentAddressedCaption(
                        controller,
                        ComposerAgentPrompt(toOther),
                        captionRefusals::add,
                        captions::add,
                    )
                    runCurrent()
                    assertEquals(listOf(false), captionRefusals)
                    assertEquals(expected + replyText, captions)

                    onParse = {}
                    app.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, null)
                    val previewIsCurrent = app.captureAgentPromptRoute(controller, hasRecipientPreview = true)
                    app.runtimeMirrors.blocks.install(BlockListSnapshotFfi(2uL, emptyList()), ACCOUNT_REF)
                    val stalePrompt = ComposerAgentPrompt(toOther, recipientPreviewIsCurrent = previewIsCurrent)
                    assertFalse(app.sendConversationText(controller, toOther, composerPrompt = stalePrompt))
                    assertEquals(expected + toOther + replyText, sent)
                } finally {
                    app.detachConversationController(controller)
                    finishMediaFixture(controller, app)
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** A cached roster can omit a newly joined agent mentioned by the draft. */
    @Test
    fun aSeededMemberCanSendWithoutATargetButCannotGuessRecipientsFromACachedRoster() =
        runTest {
            val savedAgent = "a0".repeat(32)
            val otherAgent = "b0".repeat(32)
            val savedNpub = "npub1saved"
            val otherNpub = "npub1other"
            val text = "Please answer @$otherNpub"
            val sent = mutableListOf<String>()
            val native =
                parsedProfiles(
                    savedNpub,
                    mapOf(text to mdDoc(mdParagraph(mdMention(otherNpub)))),
                    mapOf(otherNpub to otherAgent),
                ) {}
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                val app = scriptedMediaSendAppState(dispatcher, native)
                app.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), ACCOUNT_REF)
                app.knownAgentAccountsStore.rememberAll(ACCOUNT_REF, listOf(savedAgent, otherAgent))
                val cachedRoster =
                    listOf(
                        AppGroupMemberRecordFfi(ACCOUNT_ID, ACCOUNT_REF, true),
                        AppGroupMemberRecordFfi(savedAgent, null, false),
                    )
                val controller = mountedController(app, cachedRoster, sent).apply { membersVerified = false }
                try {
                    assertTrue(controller.membersLoaded)
                    assertTrue(app.sendConversationText(controller, text))
                    app.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, savedAgent)
                    val cachedRoute = app.captureAgentPromptRoute(controller, hasRecipientPreview = true)
                    assertFalse(app.sendConversationText(controller, text))
                    assertEquals(listOf(text), sent)

                    controller.membersVerified = true
                    assertFalse(cachedRoute())
                    controller.members = cachedRoster + AppGroupMemberRecordFfi(otherAgent, null, false)
                    assertTrue(app.sendConversationText(controller, text))
                    assertEquals(listOf(text, text), sent)
                } finally {
                    finishMediaFixture(controller, app)
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** Supplies native Markdown and public-key resolution for each assembled draft. */
    private fun parsedProfiles(
        savedNpub: String,
        documents: Map<String, MarkdownDocumentFfi>,
        ids: Map<String, String>,
        onParse: () -> Unit,
    ) = nativeBoundary { name, args ->
        when (name) {
            "npub" -> savedNpub
            "parseMarkdown" -> {
                onParse()
                documents.getValue(args[0] as String)
            }
            "accountIdHex" -> ids.getValue(args[0] as String)
            "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
            "localSendStatus" -> null
            else -> error("Unexpected call $name")
        }
    }

    /** Pins the loaded roster and records the text admitted by the mounted controller. */
    private fun mountedController(
        app: WhiteNoiseAppState,
        roster: List<AppGroupMemberRecordFfi>,
        sent: MutableList<String>,
    ): ConversationController =
        ConversationController(
            appState = app,
            initialGroup =
                StateRecords.groupRecord(
                    groupIdHex = GROUP_ID,
                    name = "Agent group",
                    nostrGroupIdHex = "04".repeat(32),
                    selfMembership = SelfMembershipFfi.MEMBER,
                ),
            initialMemberSnapshot = GroupMemberSnapshot(roster),
            markdownParser = { EMPTY_MARKDOWN_DOCUMENT },
            textPublisher = { _, _, _, text ->
                sent += text
                StateRecords.sendSummary(messageIds = listOf("d0".repeat(32)))
            },
        ).apply { membersVerified = true }
}
