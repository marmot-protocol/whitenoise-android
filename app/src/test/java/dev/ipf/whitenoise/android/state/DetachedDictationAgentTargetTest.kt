package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReplyRevisionStub
import dev.ipf.whitenoise.android.ui.mdCode
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdMention
import dev.ipf.whitenoise.android.ui.mdNostrUri
import dev.ipf.whitenoise.android.ui.mdParagraph
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DetachedDictationAgentTargetTest {
    /** A retry with no native acceptance leaves the transcript pending if the target leaves. */
    @Test
    fun unownedRetryHoldsTheTranscriptIfTheSavedAgentDeparted() =
        runTest {
            val savedAgent = "a0".repeat(32)
            val person = "b0".repeat(32)
            val roster = listOf(ACCOUNT_ID, savedAgent, person).map { AppGroupMemberRecordFfi(it, null, false) }
            val revision = mediaReplyRevisionStub()
            var memberReads = 0
            var sendAttempts = 0
            var ownershipChecks = 0
            val native =
                nativeBoundary { name, args ->
                    when (name) {
                        "chatListRow" -> groupRow()
                        "groupMembers" -> {
                            memberReads += 1
                            if (sendAttempts == 0) roster else roster.filterNot { it.memberIdHex == savedAgent }
                        }
                        "npub" -> "npub1saved"
                        "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                        "selectedMessageDraft" -> SelectedMessageDraftFfi(revision, null)
                        "localSendStatus" -> {
                            ownershipChecks += 1
                            null
                        }
                        "sendTextWithClientToken" -> {
                            sendAttempts += 1
                            if (sendAttempts == 1) {
                                failSuspendedNativeCall(args, MarmotKitException.TransportClosed())
                            } else {
                                LocalSendAcceptanceFfi(clientToken = args[3] as String, messageIdHex = "d0".repeat(32))
                            }
                        }
                        else -> error("Unexpected call $name")
                    }
                }
            val app = scriptedMediaSendAppState(StandardTestDispatcher(testScheduler), native)
            app.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), ACCOUNT_REF)
            app.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, savedAgent)
            var rejected = 0
            assertFalse(app.sendDetachedDictationText(dictation("spoken prompt") { rejected += 1 }))
            assertEquals(2, ownershipChecks)
            assertEquals(3, memberReads)
            assertEquals(1, sendAttempts)
            assertEquals(1, rejected)
        }

    /** Uses native profile references to distinguish addressed agents from people and code. */
    @Test
    @Suppress("LongMethod") // All reference cases use the same persistent target and native send fixture.
    fun explicitAgentRecipientsOverrideTheSavedTargetButCodeAndHumanReferencesDoNot() =
        runTest {
            val savedAgent = "a0".repeat(32)
            val otherAgent = "b0".repeat(32)
            val person = "c0".repeat(32)
            val savedNpub = "npub1saved"
            val otherProfile = "nprofile1other"
            val personNpub = "npub1person"
            val toOther = "Please answer nostr:$otherProfile"
            val toBoth = "@$savedNpub and nostr:$otherProfile"
            val toPerson = "For @$personNpub too"
            val withCode = "Show how `@$savedNpub` is formatted"
            val otherMention = mdNostrUri(otherProfile, MarkdownNostrHrpFfi.NPROFILE)
            val documents =
                mapOf(
                    toOther to mdDoc(mdParagraph(otherMention)),
                    toBoth to mdDoc(mdParagraph(mdMention(savedNpub), otherMention)),
                    toPerson to mdDoc(mdParagraph(mdMention(personNpub))),
                    withCode to mdDoc(mdParagraph(mdCode("@$savedNpub"))),
                )
            val ids = mapOf(savedNpub to savedAgent, otherProfile to otherAgent, personNpub to person)
            val roster =
                listOf(ACCOUNT_ID, savedAgent, otherAgent, person).map { AppGroupMemberRecordFfi(it, null, false) }
            val sent = mutableListOf<String>()
            val draft = SelectedMessageDraftFfi(mediaReplyRevisionStub(), null)
            var onSelectedDraftRead: () -> Unit = {}
            val native =
                nativeBoundary { name, args ->
                    when (name) {
                        "chatListRow" -> groupRow()
                        "groupMembers" -> roster
                        "npub" -> savedNpub
                        "parseMarkdown" -> documents.getValue(args[0] as String)
                        "accountIdHex" -> ids.getValue(args[0] as String)
                        "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                        "selectedMessageDraft" -> {
                            onSelectedDraftRead()
                            draft
                        }
                        "sendTextWithClientToken" -> {
                            sent += args[2] as String
                            LocalSendAcceptanceFfi(clientToken = args[3] as String, messageIdHex = "d0".repeat(32))
                        }
                        else -> error("Unexpected call $name")
                    }
                }
            val app = scriptedMediaSendAppState(StandardTestDispatcher(testScheduler), native)
            app.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), ACCOUNT_REF)
            app.knownAgentAccountsStore.rememberAll(ACCOUNT_REF, listOf(savedAgent, otherAgent))
            app.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, savedAgent)

            // The refused send goes first: an accepted send clears its draft in the background, and that read of the
            // draft would unblock the agent before the refused send resolves its recipient.
            var refused = 0
            app.runtimeMirrors.blocks.install(
                BlockListSnapshotFfi(2uL, listOf(BlockedUserFfi(otherAgent, isPrivate = false, createdAtMs = 1L))),
                ACCOUNT_REF,
            )
            onSelectedDraftRead = {
                app.runtimeMirrors.blocks.install(BlockListSnapshotFfi(3uL, emptyList()), ACCOUNT_REF)
            }
            assertFalse(app.sendDetachedDictationText(dictation(toOther) { refused += 1 }))
            assertEquals(1, refused)
            assertTrue(sent.isEmpty())

            onSelectedDraftRead = {}
            for (text in documents.keys) assertTrue(app.sendDetachedDictationText(dictation(text)))
            assertEquals(listOf(toOther, toBoth, "@$savedNpub $toPerson", "@$savedNpub $withCode"), sent)
        }

    /** Exercises roster, saved target and block changes at different stages of the same native send. */
    @Test
    @Suppress("LongMethod")
    fun changedTargetOrUnavailableRosterLeavesDictationUnsent() =
        runTest {
            val first = "a0".repeat(32)
            val second = "b0".repeat(32)
            var readMembers: () -> List<AppGroupMemberRecordFfi> = { error("Roster unavailable") }
            var onSelectedDraftRead: () -> Unit = {}
            val roster = listOf(ACCOUNT_ID, first, second).map { AppGroupMemberRecordFfi(it, null, false) }
            var admissionReads = 0
            val sent = mutableListOf<String>()
            val native =
                nativeBoundary { name, args ->
                    when (name) {
                        "chatListRow" -> groupRow()
                        "groupMembers" -> readMembers()
                        "npub" -> "npub1fixture"
                        "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                        "selectedMessageDraft" -> {
                            admissionReads += 1
                            onSelectedDraftRead()
                            SelectedMessageDraftFfi(mediaReplyRevisionStub(), null)
                        }
                        "sendTextWithClientToken" -> {
                            sent += args[2] as String
                            LocalSendAcceptanceFfi(clientToken = args[3] as String, messageIdHex = "d0".repeat(32))
                        }
                        else -> error("Unexpected call $name")
                    }
                }
            val app = scriptedMediaSendAppState(StandardTestDispatcher(testScheduler), native)
            app.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), ACCOUNT_REF)
            var rejected = 0
            val dictation = dictation("spoken prompt") { rejected += 1 }

            app.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, first)
            assertFalse(app.sendDetachedDictationText(dictation))
            assertEquals(first, app.agentMessageTargetPreferences.targetPubkeyHex(ACCOUNT_REF, GROUP_ID))
            for (target in listOf(second, null)) {
                app.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, first)
                readMembers = {
                    app.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, target)
                    roster
                }
                assertFalse(app.sendDetachedDictationText(dictation))
                assertEquals(target, app.agentMessageTargetPreferences.targetPubkeyHex(ACCOUNT_REF, GROUP_ID))
            }
            assertEquals(3, rejected)
            assertEquals(0, admissionReads)

            app.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, first)
            readMembers = { roster }
            onSelectedDraftRead = { app.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, second) }
            assertFalse(app.sendDetachedDictationText(dictation))
            assertEquals(1, admissionReads)
            assertEquals(4, rejected)
            assertTrue(sent.isEmpty())

            app.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, first)
            onSelectedDraftRead = {}
            readMembers = {
                app.runtimeMirrors.blocks.install(
                    BlockListSnapshotFfi(2uL, listOf(BlockedUserFfi(first, isPrivate = false, createdAtMs = 1L))),
                    ACCOUNT_REF,
                )
                error("Roster unavailable after block")
            }
            assertTrue(app.sendDetachedDictationText(dictation))
            assertEquals(listOf("spoken prompt"), sent)
        }

    /** Keeps an agent reply directed to its author and allows a human reply to use the default. */
    @Test
    fun aReplyToAnAgentDoesNotAlsoAddressTheSavedAgent() =
        runTest {
            val savedAgent = "a0".repeat(32)
            val otherAgent = "b0".repeat(32)
            val person = "c0".repeat(32)
            val agentReply = StateRecords.messageRecord("b1".repeat(32), groupIdHex = GROUP_ID, sender = otherAgent)
            val humanReply = StateRecords.messageRecord("c1".repeat(32), groupIdHex = GROUP_ID, sender = person)
            val roster =
                listOf(ACCOUNT_ID, savedAgent, otherAgent, person).map { AppGroupMemberRecordFfi(it, null, false) }
            val sent = mutableListOf<Pair<String, String>>()
            val native =
                nativeBoundary { name, args ->
                    when (name) {
                        "chatListRow" -> groupRow()
                        "groupMembers" -> roster
                        "messages" -> listOf(agentReply, humanReply)
                        "npub" -> "npub1saved"
                        "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                        "selectedMessageDraft" -> SelectedMessageDraftFfi(mediaReplyRevisionStub(), null)
                        "replyToMessageWithClientToken" -> {
                            sent += (args[2] as String) to (args[3] as String)
                            LocalSendAcceptanceFfi(clientToken = args[4] as String, messageIdHex = "d0".repeat(32))
                        }
                        else -> error("Unexpected call $name")
                    }
                }
            val app = scriptedMediaSendAppState(StandardTestDispatcher(testScheduler), native)
            app.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), ACCOUNT_REF)
            app.knownAgentAccountsStore.rememberAll(ACCOUNT_REF, listOf(savedAgent, otherAgent))
            app.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, savedAgent)
            val text = "Thanks for the answer"
            for (reply in listOf(agentReply, humanReply)) {
                val request = dictation(text).copy(replyToMessageIdHex = reply.messageIdHex)
                assertTrue(app.sendDetachedDictationText(request))
            }
            assertFalse(app.sendDetachedDictationText(dictation(text).copy(replyToMessageIdHex = "d1".repeat(32))))
            assertEquals(listOf(agentReply.messageIdHex to text, humanReply.messageIdHex to "@npub1saved $text"), sent)
        }

    /** Supplies the native group identity used by the detached admission path. */
    private fun groupRow() =
        StateRecords.chatListRow(
            groupIdHex = GROUP_ID,
            groupName = "Agent group",
            conversationKind = ChatConversationKindFfi.GROUP,
        )

    /** Builds a completed transcript linked to the fixture draft. */
    private fun dictation(
        text: String,
        onRejected: () -> Unit = {},
    ) = ConversationDictationSendRequest(
        accountRef = ACCOUNT_REF,
        groupIdHex = GROUP_ID,
        expectedDraftRevision = 0L,
        expectedDraftText = "",
        payload = text,
        onDispatchRejectedBeforeTransport = onRejected,
    )
}
