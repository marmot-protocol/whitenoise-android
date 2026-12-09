package dev.ipf.whitenoise.android.media

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.state.EmojiUploadCache
import dev.ipf.whitenoise.android.state.LocalEmojiArtwork
import dev.ipf.whitenoise.android.state.page
import dev.ipf.whitenoise.android.state.requireCreatedGroupId
import dev.ipf.whitenoise.android.state.sendTextWithCustomEmoji
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64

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
                        receipt.writeText(prepare(marmot, relays, blobPort).toString())
                    } else {
                        retry(marmot, JSONObject(receipt.readText()))
                    }
                }
            } finally {
                marmot.shutdownAndClose()
                if (phase == "read" || !receipt.isFile) check(root.deleteRecursively())
            }
        }

    /** Publishes a plain emoji message and a reply, and saves only the fixture's retry inputs and accepted IDs. */
    private suspend fun prepare(
        marmot: Marmot,
        relays: List<String>,
        blobPort: Int,
    ): JSONObject {
        val sender = marmot.createIdentity(relays, relays)
        val receiver = marmot.createIdentity(relays, relays)
        val account = sender.label
        val members = listOf(receiver.accountIdHex)
        val group = marmot.createGroup(account, "Emoji restart fixture", members, null).requireCreatedGroupId()
        ControlledAttachmentProbe.awaitReceivedGroup(marmot, receiver.label, group)
        val endpoint = AppBlobEndpointFfi("blossom-v1", "http://127.0.0.1:$blobPort")
        marmot.replaceEncryptedMediaBlobEndpoints(account, group, listOf(endpoint))
        val parent = marmot.sendText(receiver.label, group, "Reply target").messageIds.single()
        awaitHistory(marmot, account, group, parent)
        val receipt =
            JSONObject()
                .put("pid", Process.myPid())
                .put("sender", account)
                .put("receiver", receiver.label)
                .put("group", group)
                .put("parent", parent)
        for (case in EmojiSendCase.entries) {
            val sent = send(marmot, receipt, case, retry = false)
            receipt.put(case.name, sent.single())
        }
        return receipt
    }

    /** Proves a different process recovered both original messages and a single receiver row for each send. */
    private suspend fun retry(marmot: Marmot, receipt: JSONObject) {
        assertNotEquals("The fixture must restart the Android process", receipt.getInt("pid"), Process.myPid())
        val group = receipt.getString("group")
        val sender = receipt.getString("sender")
        val receiver = receipt.getString("receiver")
        for (case in EmojiSendCase.entries) {
            val expectedId = receipt.getString(case.name)
            withTimeout(30_000L) {
                while (marmot.localSendStatus(sender, group, case.token) !is LocalSendStatusFfi.Completed) delay(100L)
            }
            assertEquals(listOf(expectedId), send(marmot, receipt, case, retry = true))
            val received = awaitHistory(marmot, receiver, group, expectedId)
            assertEquals(listOf(expectedId), received.filter { it.plaintext == case.caption }.map { it.messageIdHex })
            val tags = received.single { it.messageIdHex == expectedId }.tags.map { it.values }
            val parent = receipt.getString("parent")
            assertEquals(case == EmojiSendCase.REPLY, listOf("e", parent) in tags)
            assertEquals(case == EmojiSendCase.REPLY, listOf("q", parent) in tags)
            assertEquals(1, tags.count { it.firstOrNull() == "emoji" && it.getOrNull(1) == "fixture" })
        }
    }

    /** Uses the same tagged-media admission and status recovery as the production composer. */
    private suspend fun send(
        marmot: Marmot,
        receipt: JSONObject,
        case: EmojiSendCase,
        retry: Boolean,
    ): List<String> =
        marmot
            .sendTextWithCustomEmoji(
                receipt.getString("sender"),
                receipt.getString("group"),
                case.caption,
                listOf(LocalEmojiArtwork(":fixture:", "emoji.png", "image/png", EMOJI_PNG)),
                EmojiUploadCache(),
                clientToken = case.token,
                replyTarget = receipt.getString("parent").takeIf { case == EmojiSendCase.REPLY },
                probeExistingAdmission = retry,
            ).messageIds

    /** Waits for relay delivery to become observable in the recipient's own native history. */
    private suspend fun awaitHistory(
        marmot: Marmot,
        account: String,
        group: String,
        id: String,
    ): List<AppMessageRecordFfi> =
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
        val token: String,
        val caption: String,
    ) {
        MESSAGE("fixture-emoji-message", "A message :fixture:"),
        REPLY("fixture-emoji-reply", "A reply :fixture:"),
    }

    private companion object {
        val EMOJI_PNG: ByteArray =
            Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC",
            )
    }
}
