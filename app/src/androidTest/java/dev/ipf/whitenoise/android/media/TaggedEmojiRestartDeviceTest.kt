package dev.ipf.whitenoise.android.media

import android.content.Context
import android.os.Process
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.state.DraftSendClearToken
import dev.ipf.whitenoise.android.state.EmojiUploadCache
import dev.ipf.whitenoise.android.state.LocalEmojiArtwork
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.captureDraftForSend
import dev.ipf.whitenoise.android.state.page
import dev.ipf.whitenoise.android.state.recoverOrRecordTaggedComposerDraft
import dev.ipf.whitenoise.android.state.recoverTaggedComposerDraft
import dev.ipf.whitenoise.android.state.requireCreatedGroupId
import dev.ipf.whitenoise.android.state.sendConversationText
import dev.ipf.whitenoise.android.state.sendTextWithCustomEmoji
import dev.ipf.whitenoise.android.ui.conversation.restoreCollectionOperations
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64
import java.util.UUID

/** Proves that the production tagged-media adapter recovers both kinds of emoji send across app processes. */
@RunWith(AndroidJUnit4::class)
class TaggedEmojiRestartDeviceTest {
    /** Each invocation opens real MarmotKit state for the generated sender and receiver. */
    @Test
    fun retryPreservesBothMessageIdsAcrossProcessRestart() =
        runBlocking {
            val args = InstrumentationRegistry.getArguments()
            val phase = args.getString("taggedEmojiPhase")
            assumeTrue(phase == "prepare" || phase == "read")
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            check(context.packageName == "dev.ipf.whitenoise.android.medialatency")
            val session = args.getString("fixtureRestartSession")
            val root = RestartAttachmentRetentionProbe.createRoot(context, phase, session)
            val blobPort = requireNotNull(args.getString("fixtureBlobPort")).toInt()
            val relayPort = requireNotNull(args.getString("fixtureRelayPort")).toInt()
            require(blobPort in 1..65535 && relayPort in 1..65535)
            val relays = listOf("ws://127.0.0.1:$relayPort")
            MarmotAndroid.initialize(context)
            val marmot =
                Marmot.newWithConfiguration(
                    root.absolutePath,
                    relays,
                    MarmotOptions(
                        deployment = marmotDeploymentWhiteNoise(),
                        relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
                    ),
                )
            val receipt = File(root, "emoji-receipt.json")
            try {
                withTimeout(90_000L) {
                    marmot.start()
                    if (phase == "prepare") {
                        receipt.writeText(prepare(context, root, marmot, relays, blobPort).toString())
                    } else {
                        retry(context, root, marmot, blobPort, JSONObject(receipt.readText()))
                    }
                }
            } finally {
                marmot.shutdownAndClose()
                if (phase == "read" || !receipt.isFile) check(root.deleteRecursively())
            }
        }

    /** Leaves an accepted send and its persisted composer save behind for each case. */
    private suspend fun prepare(
        context: Context,
        root: File,
        marmot: Marmot,
        relays: List<String>,
        blobPort: Int,
    ): JSONObject {
        val sender = marmot.createIdentity(relays, relays)
        val receiver = marmot.createIdentity(relays, relays)
        val receipt =
            JSONObject()
                .put("pid", Process.myPid())
                .put("sender", sender.label)
                .put("receiver", receiver.label)
        for (case in EmojiSendCase.entries) {
            val group =
                marmot
                    .createGroup(sender.label, "Emoji restart fixture", listOf(receiver.accountIdHex), null)
                    .requireCreatedGroupId()
            ControlledAttachmentProbe.awaitReceivedGroup(marmot, receiver.label, group)
            val parent = marmot.sendText(receiver.label, group, "Reply target").messageIds.single()
            awaitHistory(marmot, sender.label, group, parent)
            val harness = openSenderHarness(context, root, marmot, sender, group, blobPort, holdHostCopy = false)
            try {
                val token = UUID.randomUUID().toString()
                withContext(Dispatchers.Main.immediate) {
                    val state = harness.state
                    state.setDraft(sender.label, group, TextFieldValue("Earlier draft :fixture:"))
                    val earlier = state.captureDraftForSend(sender.label, group)
                    state.setDraft(sender.label, group, TextFieldValue(case.draft))
                    state.composerDraftExpansionBridge.flushText(sender.label, group)
                    val capture = state.hideDraftForSend(sender.label, group)
                    val stale =
                        state.recoverOrRecordTaggedComposerDraft(earlier, case.caption, token, replyTarget = null)
                    assertNull(stale)
                    val oldRecords = state.attachmentCollections.operations.value.values
                    assertTrue(oldRecords.none { it.sentCaption?.clientToken == token })
                    val replyTarget = parent.takeIf { case == EmojiSendCase.REPLY }
                    val recorded =
                        state.recoverOrRecordTaggedComposerDraft(capture, case.caption, token, replyTarget)
                    assertNull(recorded)
                    val records = state.attachmentCollections.operations.value.values
                    assertTrue(records.any { it.sentCaption?.clientToken == token })
                }
                val sent = send(marmot, sender.label, group, case, token, parent)
                // Simulate the process stopping before Android can clear the accepted composer save.
                val saved =
                    JSONObject()
                        .put("group", group)
                        .put("parent", parent)
                        .put("id", sent.single())
                receipt.put(case.name, saved)
            } finally {
                harness.close()
            }
        }
        return receipt
    }

    /** Retries each persisted draft with a fresh caller token in a different Android process. */
    private suspend fun retry(
        context: Context,
        root: File,
        marmot: Marmot,
        blobPort: Int,
        receipt: JSONObject,
    ) {
        assertNotEquals("The fixture must restart the Android process", receipt.getInt("pid"), Process.myPid())
        val sender = marmot.listAccounts().single { it.label == receipt.getString("sender") }
        val receiver = receipt.getString("receiver")
        for (case in EmojiSendCase.entries) {
            val saved = receipt.getJSONObject(case.name)
            val group = saved.getString("group")
            val expectedId = saved.getString("id")
            val harness = openSenderHarness(context, root, marmot, sender, group, blobPort, holdHostCopy = false)
            try {
                val retryToken = UUID.randomUUID().toString()
                val recovered =
                    withContext(Dispatchers.Main.immediate) {
                        val state = harness.state
                        state.loadDraft(sender.label, group)
                        state.awaitDraft(sender.label, group, case.draft)
                        state.restoreCollectionOperations(sender.label, group, readable = { false })
                        val capture = state.hideDraftForSend(sender.label, group)
                        if (case == EmojiSendCase.REPLY) {
                            state.checkDifferentReplyTarget(capture, case.caption, expectedId)
                        }
                        val beforeArtwork =
                            harness.controller.recoverTaggedComposerDraft(capture, case.caption, null)
                        assertEquals(listOf(expectedId), beforeArtwork?.messageIds)
                        val result =
                            state.recoverOrRecordTaggedComposerDraft(
                                capture,
                                case.caption,
                                retryToken,
                                replyTarget = null,
                            )
                        state.composerDraftExpansionBridge.restoreAfterTerminalFailure(capture)
                        result
                    }
                assertEquals("Retry should reuse the recorded admission", listOf(expectedId), recovered?.messageIds)
                assertNull(marmot.localSendStatus(sender.label, group, retryToken))
                val freshToken = retryThroughComposer(harness, case.caption)
                assertNull(marmot.localSendStatus(sender.label, group, freshToken))
                val received = awaitHistory(marmot, receiver, group, expectedId)
                val receivedIds = received.filter { it.plaintext == case.caption }.map { it.messageIdHex }
                assertEquals(listOf(expectedId), receivedIds)
                val tags = received.single { it.messageIdHex == expectedId }.tags.map { it.values }
                val parent = saved.getString("parent")
                assertEquals(case == EmojiSendCase.REPLY, listOf("e", parent) in tags)
                assertEquals(case == EmojiSendCase.REPLY, listOf("q", parent) in tags)
                assertEquals(1, tags.count { it.firstOrNull() == "emoji" && it.getOrNull(1) == "fixture" })
            } finally {
                harness.close()
            }
        }
    }

    /** Exercises the reopened composer with its normal fresh token and no custom emoji installed locally. */
    private suspend fun retryThroughComposer(
        harness: SenderHarness,
        caption: String,
    ): String =
        withContext(Dispatchers.Main.immediate) {
            val controller = harness.controller
            controller.retryMembers()
            controller.start()
            withTimeout(15_000L) {
                while (!controller.hasPublishedAuthoritativeTimeline || !controller.canSendMessages) delay(25L)
            }
            var key: String? = null
            assertTrue(harness.state.sendConversationText(controller, caption, onPresentationAccepted = { key = it }))
            val optimisticKey = requireNotNull(key)
            check(optimisticKey.startsWith("msg:"))
            optimisticKey.removePrefix("msg:")
        }

    /** A new selection is its own send intent even when the saved caption still matches. */
    private suspend fun WhiteNoiseAppState.checkDifferentReplyTarget(
        capture: DraftSendClearToken,
        caption: String,
        differentTarget: String,
    ) {
        val token = UUID.randomUUID().toString()
        assertNull(recoverOrRecordTaggedComposerDraft(capture, caption, token, differentTarget))
        val records = attachmentCollections.operations.value.values
        val pending = records.single { it.sentCaption?.clientToken == token }
        assertEquals(differentTarget, pending.sentCaption?.replyTarget)
        attachmentCollections.discard(pending.id)
    }

    /** Waits for the composer to receive the persisted native draft before retrying the send. */
    private suspend fun WhiteNoiseAppState.awaitDraft(
        account: String,
        group: String,
        caption: String,
    ) = withTimeout(10_000L) {
        while (draftSnapshotFor(account, group)?.textFieldValue?.text != caption) delay(25L)
    }

    /** Captures the same pending draft presentation as a Send tap. */
    private fun WhiteNoiseAppState.hideDraftForSend(
        account: String,
        group: String,
    ): DraftSendClearToken {
        val capture = requireNotNull(captureDraftForSend(account, group))
        assertTrue(composerDraftExpansionBridge.hideForPendingSend(capture))
        return capture
    }

    /** Submits the real tagged-media adapter once, without running the UI's post-admission draft cleanup. */
    private suspend fun send(
        marmot: Marmot,
        account: String,
        group: String,
        case: EmojiSendCase,
        token: String,
        parent: String,
    ): List<String> =
        marmot
            .sendTextWithCustomEmoji(
                account,
                group,
                case.caption,
                listOf(LocalEmojiArtwork(":fixture:", "emoji.png", "image/png", EMOJI_PNG)),
                EmojiUploadCache(),
                clientToken = token,
                replyTarget = parent.takeIf { case == EmojiSendCase.REPLY },
            ).messageIds

    /** Waits for relay delivery to become observable in the recipient's own native history. */
    private suspend fun awaitHistory(
        marmot: Marmot,
        account: String,
        group: String,
        id: String,
    ): List<TimelineMessageRecordFfi> =
        withTimeout(30_000L) {
            val query = TimelineMessageQueryFfi.page(group, null, null, null, null, null, 30u)
            var messages = marmot.timelineMessages(account, query).messages
            while (messages.none { it.messageIdHex == id }) {
                delay(100L)
                messages = marmot.timelineMessages(account, query).messages
            }
            messages
        }

    private enum class EmojiSendCase(
        val draft: String,
        val caption: String,
    ) {
        MESSAGE("Original message :fixture:", "A message :fixture:"),
        REPLY("A reply :fixture:", "A reply :fixture:"),
    }

    private companion object {
        val EMOJI_PNG: ByteArray =
            Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC",
            )
    }
}
