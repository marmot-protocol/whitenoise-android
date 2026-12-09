package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.MediaUploadAttachmentResultFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MediaUploadResultFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.core.Nip30Emoji
import dev.ipf.whitenoise.android.ui.CustomEmojiStore
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume

private const val TOKEN = "custom-emoji-send-token"

private val RED_PNG =
    java.util.Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC",
    )
private val BLUE_PNG =
    java.util.Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGNgYPgPAAEDAQAIicLsAAAAAElFTkSuQmCC",
    )

/** Robolectric supplies the codec transport and ExifInterface that read-time metadata cleaning uses. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CustomEmojiSendTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** A reference whose first locator is [url], as the upload would return it. */
    private fun reference(url: String) =
        MediaAttachmentReferenceFfi(
            locators = listOf(MediaLocatorFfi("blossom", url), MediaLocatorFfi("blossom", "https://mirror/$url")),
            ciphertextSha256 = "",
            plaintextSha256 = "",
            nonceHex = "",
            fileName = "emoji.png",
            mediaType = "image/png",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 7uL,
            dim = null,
            thumbhash = null,
        )

    private val sent = pendingLocalSend(listOf("event"))

    /**
     * A recording native boundary that uploads each image to `https://blob/<fileName>`. [publish]
     * decides what `submitTaggedMedia` does for the n-th call (starting at 1).
     */
    private fun recordingEngine(
        calls: MutableList<Pair<String, List<Any?>>>,
        publish: (Int) -> SendSummaryFfi = { sent },
    ): MarmotInterface {
        var publishes = 0
        return nativeBoundary { method, args ->
            calls += method to args.toList()
            when (method) {
                "uploadMedia" ->
                    MediaUploadResultFfi(
                        (args[2] as MediaUploadRequestFfi).attachments.map {
                            MediaUploadAttachmentResultFfi(reference("https://blob/${it.fileName}"), 1uL)
                        },
                        null,
                    )
                "submitTaggedMedia" -> {
                    val id = publish(++publishes).messageIds.single()
                    LocalSendAcceptanceFfi(args[5] as String, id)
                }
                "reactWithMedia" -> publish(++publishes)
                "localSendStatus" -> null
                else -> error(method)
            }
        }
    }

    /** The user's `:code:` emoji, distinguished by [bytes], as a small PNG-named file. */
    private fun artwork(
        code: String,
        bytes: ByteArray = byteArrayOf(1, 2, 3, code.length.toByte()),
    ) = LocalEmojiArtwork(":$code:", "$code.png", "image/png", bytes)

    /** Artwork replies preserve both reply references alongside the original emoji definition. */
    @Test
    fun repliesCarryEmojiAndReplyTags() =
        runTest {
            val calls = mutableListOf<Pair<String, List<Any?>>>()
            recordingEngine(calls).sendTextWithCustomEmoji(
                "a",
                "g",
                "hi :party:",
                listOf(artwork("party")),
                EmojiUploadCache(),
                clientToken = TOKEN,
                currentEpoch = { 7uL },
                replyTarget = "parent",
            )
            val sent = calls.single { it.first == "submitTaggedMedia" }.second
            assertEquals(
                listOf(
                    listOf("emoji", "party", "https://blob/party.png"),
                    listOf("e", "parent"),
                    listOf("q", "parent"),
                ),
                sent[4],
            )
        }

    /** A reaction uses MDK's media reaction entry point with one matching image definition. */
    @Test
    fun reactionsCarryArtworkThroughTheNativeReactionApi() =
        runTest {
            val calls = mutableListOf<Pair<String, List<Any?>>>()
            recordingEngine(calls).sendReactionWithCustomEmoji(
                "a",
                "g",
                "parent",
                ":party:",
                listOf(artwork("party")),
                EmojiUploadCache(),
                currentEpoch = { 7uL },
            )
            val sent = calls.single { it.first == "reactWithMedia" }.second
            assertEquals("parent", sent[2])
            assertEquals(":party:", sent[3])
            assertEquals(listOf(listOf("emoji", "party", "https://blob/party.png")), sent[4])
            assertEquals(listOf(reference("https://blob/party.png")), sent[5])
            assertTrue(calls.none { it.first == "submitTaggedMedia" })
        }

    /** Reply reference rows count toward the native limit before any image upload begins. */
    @Test
    fun replyTagOverflowFailsBeforeUploading() =
        runTest {
            val calls = mutableListOf<Pair<String, List<Any?>>>()
            val result =
                runCatching {
                    recordingEngine(calls).sendTextWithCustomEmoji(
                        "a",
                        "g",
                        "reply",
                        List(Nip30Emoji.MAX_TAGS - 1) { artwork("code$it") },
                        EmojiUploadCache(),
                        clientToken = TOKEN,
                        currentEpoch = { 7uL },
                        replyTarget = "parent",
                    )
                }
            assertTrue(result.exceptionOrNull() is EmojiSendLimitException)
            assertTrue(calls.isEmpty())
        }

    /** Sends `hi :party:` with [artwork] through [cache], reporting [epoch] as the group's current epoch. */
    private suspend fun MarmotInterface.send(
        artwork: List<LocalEmojiArtwork>,
        cache: EmojiUploadCache = EmojiUploadCache(),
        epoch: ULong = 7uL,
        ensureCurrent: () -> Unit = {},
    ) = sendTextWithCustomEmoji("a", "g", "hi :party:", artwork, cache, TOKEN, { epoch }, ensureCurrent)

    /** Only the user's real, supported, bounded, sendable image files are returned, in the order asked. */
    @Test
    fun readsOnlyUsableEmojiFilesInRequestedOrder() {
        val directory = folder.newFolder("emoji")
        directory.resolve("party.png").writeBytes(RED_PNG)
        directory.resolve("wave.webp").writeBytes(RED_PNG)
        directory.resolve("odd.img").writeBytes(byteArrayOf(4))
        directory.resolve("huge.png").writeBytes(ByteArray(CustomEmojiStore.MAX_BYTES + 1))
        directory.resolve("bad.code.png").writeBytes(byteArrayOf(6))
        directory.resolve(".staged.tmp").writeBytes(byteArrayOf(5))
        val read =
            readLocalEmojiArtwork(
                directory,
                listOf(":wave:", ":odd:", ":huge:", ":absent:", ":party:", ":staged:", ":bad.code:"),
            )
        assertEquals(listOf(":wave:", ":party:"), read.map { it.shortcode })
        assertEquals(listOf("image/webp", "image/png"), read.map { it.mediaType })
        assertArrayEquals(RED_PNG, read.last().bytes)
        assertTrue(readLocalEmojiArtwork(folder.root.resolve("missing"), listOf(":party:")).isEmpty())
    }

    /** A directory that lists [names] in exactly that order, whatever order the filesystem would use. */
    private fun directoryListing(
        directory: File,
        vararg names: String,
    ): File =
        object : File(directory.path) {
            /** The fixed listing, so the test never depends on the filesystem's own order. */
            override fun listFiles(): Array<File> = names.map { File(directory, it) }.toTypedArray()
        }

    /** A legacy `party.img` listed ahead of `party.png` never shadows it, whatever order the files list in. */
    @Test
    fun staleUnsendableFileDoesNotShadowTheSendableOne() {
        val directory = folder.newFolder("emoji")
        directory.resolve("party.img").writeBytes(byteArrayOf(8))
        directory.resolve("party.png").writeBytes(RED_PNG)
        val listed = directoryListing(directory, "party.img", "party.png")
        assertEquals("party.img", listed.listFiles()!!.first().name)
        val read = readLocalEmojiArtwork(listed, listOf(":party:")).single()
        assertEquals("party.png", read.fileName)
        assertArrayEquals(RED_PNG, read.bytes)
    }

    /** An oversized first match falls through to the next sendable file, as the picker does. */
    @Test
    fun oversizedFirstMatchFallsThroughToTheNextSendableFile() {
        val directory = folder.newFolder("emoji")
        directory.resolve("party.gif").writeBytes(ByteArray(CustomEmojiStore.MAX_BYTES + 1))
        directory.resolve("party.png").writeBytes(RED_PNG)
        val listed = directoryListing(directory, "party.png", "party.gif")
        val read = readLocalEmojiArtwork(listed, listOf(":party:")).single()
        assertEquals("party.png", read.fileName)
        directory.resolve("party.png").writeBytes(ByteArray(CustomEmojiStore.MAX_BYTES + 1))
        assertTrue(readLocalEmojiArtwork(listed, listOf(":party:")).isEmpty())
    }

    /** A second read after the file changed returns the new bytes and digest, so nothing stale is sent. */
    @Test
    fun rereadingAfterAnEditReturnsTheCurrentImage() {
        val directory = folder.newFolder("emoji")
        directory.resolve("party.png").writeBytes(RED_PNG)
        val first = readLocalEmojiArtwork(directory, listOf(":party:")).single()
        directory.resolve("party.png").writeBytes(BLUE_PNG)
        val second = readLocalEmojiArtwork(directory, listOf(":party:")).single()
        assertArrayEquals(RED_PNG, first.bytes)
        assertArrayEquals(BLUE_PNG, second.bytes)
        assertFalse(first.sha256 == second.sha256)
        assertEquals(64, first.sha256.length)
    }

    /** The image identity is the SHA-256 of its bytes, so aliases of one image can share an upload. */
    @Test
    fun digestIsTheSha256OfTheBytes() {
        assertEquals(
            "ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb",
            LocalEmojiArtwork(":a:", "a.png", "image/png", "a".toByteArray()).sha256,
        )
    }

    /** A chat uploads without sending, then sends one tagged media message naming each image. */
    @Test
    fun chatUploadsUnsentThenSendsTaggedMedia() =
        runTest {
            val calls = mutableListOf<Pair<String, List<Any?>>>()
            val result = recordingEngine(calls).send(listOf(artwork("party"), artwork("wave")))
            assertEquals(sent, result)
            assertEquals(listOf("uploadMedia", "submitTaggedMedia"), calls.map { it.first })
            val upload = calls[0].second[2] as MediaUploadRequestFfi
            assertFalse(upload.send)
            assertEquals(listOf("party.png", "wave.png"), upload.attachments.map { it.fileName })
            val tagged = calls[1].second
            assertEquals("hi :party:", tagged[3])
            assertEquals(TOKEN, tagged[5])
            assertEquals(
                listOf(
                    listOf("emoji", "party", "https://blob/party.png"),
                    listOf("emoji", "wave", "https://blob/wave.png"),
                ),
                tagged[4],
            )
            assertEquals(2, (tagged[2] as List<*>).size)
        }

    /** A retried admission with native ownership skips both a fresh upload and a second send. */
    @Test
    fun retryRecoversNativeOwnershipBeforeUploading() =
        runTest {
            val calls = mutableListOf<String>()
            val engine =
                nativeBoundary { method, args ->
                    calls += method
                    check(method == "localSendStatus")
                    assertEquals(TOKEN, args[2])
                    LocalSendStatusFfi.Queued("event")
                }
            val result =
                engine.sendTextWithCustomEmoji(
                    "a",
                    "g",
                    "hi :party:",
                    listOf(artwork("party")),
                    EmojiUploadCache(),
                    TOKEN,
                    probeExistingAdmission = true,
                )
            assertEquals(pendingLocalSend(listOf("event")), result)
            assertEquals(listOf("localSendStatus"), calls)
        }

    /** Two shortcodes for one image send one attachment and one tag each. */
    @Test
    fun aliasesOfOneImageShareOneAttachment() =
        runTest {
            val calls = mutableListOf<Pair<String, List<Any?>>>()
            val same = byteArrayOf(5, 5)
            recordingEngine(calls).send(listOf(artwork("party", same), artwork("parrot", same)))
            val upload = calls[0].second[2] as MediaUploadRequestFfi
            assertEquals(1, upload.attachments.size)
            val tagged = calls[1].second
            assertEquals(1, (tagged[2] as List<*>).size)
            assertEquals(2, (tagged[4] as List<*>).size)
            // The receiver maps both aliases onto the one attachment the sender attached.
            @Suppress("UNCHECKED_CAST")
            val receiverTags = (tagged[4] as List<List<String>>).map { MessageTagFfi(it) }

            @Suppress("UNCHECKED_CAST")
            val receiverAttachments = (tagged[2] as List<MediaAttachmentReferenceFfi>).withIndex().toList()
            assertEquals(
                mapOf(0 to listOf(":party:", ":parrot:")),
                Nip30Emoji.attachmentShortcodes(receiverTags, receiverAttachments),
            )
        }

    /** A second send of the same image under the same epoch reuses the upload, and a new epoch re-uploads. */
    @Test
    fun uploadsAreReusedWithinAnEpochAndRepeatedAfterOne() =
        runTest {
            val calls = mutableListOf<Pair<String, List<Any?>>>()
            val engine = recordingEngine(calls)
            val cache = EmojiUploadCache()
            engine.send(listOf(artwork("party")), cache)
            engine.send(listOf(artwork("party")), cache)
            assertEquals(1, calls.count { it.first == "uploadMedia" })
            engine.send(listOf(artwork("party")), cache, epoch = 8uL)
            assertEquals(2, calls.count { it.first == "uploadMedia" })
        }

    /** A reference MDK rejects is dropped and re-uploaded once, then the send reports a changed chat. */
    @Test
    fun rejectedReferenceIsReuploadedOnceThenReportedAsAChangedChat() =
        runTest {
            val calls = mutableListOf<Pair<String, List<Any?>>>()
            val stale = staleEpochRejection()
            val recovered = recordingEngine(calls) { n -> if (n == 1) throw stale else sent }
            assertEquals(sent, recovered.send(listOf(artwork("party"))))
            assertEquals(2, calls.count { it.first == "uploadMedia" })
            assertEquals(listOf(TOKEN, TOKEN), calls.filter { it.first == "submitTaggedMedia" }.map { it.second[5] })

            val failing = mutableListOf<Pair<String, List<Any?>>>()
            val rejection = staleEpochRejection()
            val engine = recordingEngine(failing) { throw rejection }
            val failure = runCatching { engine.send(listOf(artwork("party"))) }.exceptionOrNull()
            assertTrue(failure is EmojiChatChangedException)
            assertEquals(2, failing.count { it.first == "submitTaggedMedia" })
        }

    /**
     * Chat A uses cached X plus new Y. While A's upload of Y is held, chat B fills the 64-entry cache and
     * evicts X. A must still publish exactly once more, because it captured X before the upload began.
     */
    @Test
    fun anotherChatEvictingACachedReferenceDoesNotFailAnInFlightSend() =
        runTest {
            val sends = mutableListOf<String>()
            val held = mutableListOf<Continuation<Any?>>()
            val engine =
                nativeBoundary { method, args ->
                    when (method) {
                        "uploadMedia" -> {
                            val request = args[2] as MediaUploadRequestFfi
                            if (args[1] == "chat-a" && request.attachments.any { it.fileName == "y.png" }) {
                                @Suppress("UNCHECKED_CAST")
                                held += args.last() as Continuation<Any?>
                                COROUTINE_SUSPENDED
                            } else {
                                uploaded(request)
                            }
                        }
                        "submitTaggedMedia" -> {
                            sends += args[1] as String
                            LocalSendAcceptanceFfi(args[5] as String, "event")
                        }
                        else -> error(method)
                    }
                }
            val cache = EmojiUploadCache()
            val x = artwork("x", byteArrayOf(1, 1))
            val y = artwork("y", byteArrayOf(2, 2))

            /** Sends `hi` with [emoji] in [group] through the shared cache. */
            suspend fun sendIn(
                group: String,
                emoji: List<LocalEmojiArtwork>,
            ) = engine.sendTextWithCustomEmoji("a", group, "hi", emoji, cache, TOKEN, { 7uL })

            sendIn("chat-a", listOf(x))
            val inFlight = async { sendIn("chat-a", listOf(x, y)) }
            runCurrent()
            assertEquals(1, held.size)
            sendIn("chat-b", (0 until 64).map { artwork("b$it", byteArrayOf(it.toByte(), 9)) })
            held.single().resume(
                MediaUploadResultFfi(
                    listOf(MediaUploadAttachmentResultFfi(reference("https://blob/y.png"), 1uL)),
                    null,
                ),
            )
            assertEquals(sent, inFlight.await())
            assertEquals(listOf("chat-a", "chat-b", "chat-a"), sends)
        }

    /** The upload result the fake blob server returns for [request]: one stored reference per image. */
    private fun uploaded(request: MediaUploadRequestFfi) =
        MediaUploadResultFfi(
            request.attachments.map { MediaUploadAttachmentResultFfi(reference("https://blob/${it.fileName}"), 1uL) },
            null,
        )

    /** Eviction never removes a reference the current send needs, even when it is the oldest cached one. */
    @Test
    fun evictionNeverRemovesAReferenceTheSendNeeds() =
        runTest {
            val calls = mutableListOf<Pair<String, List<Any?>>>()
            val engine = recordingEngine(calls)
            val cache = EmojiUploadCache()
            val first = (0 until 64).map { artwork("old$it", byteArrayOf(it.toByte(), 1)) }
            engine.send(first, cache)
            val next = listOf(first.first(), artwork("fresh", byteArrayOf(99, 99)))
            assertEquals(sent, engine.send(next, cache))
            assertEquals(2, calls.count { it.first == "submitTaggedMedia" })
            assertEquals(2, calls.count { it.first == "uploadMedia" })
        }

    /**
     * Only MDK's typed epoch rejections are stale: a locator-policy rejection, or an untyped one that merely reads
     * like an epoch problem, is not re-uploaded or called a changed chat.
     */
    @Test
    fun onlyEpochRejectionsAreTreatedAsStale() =
        runTest {
            val unsettled = MarmotKitException.MediaReferenceEpochUnsettled(sourceEpoch = 3uL)
            val untyped = MarmotKitException.InvalidMediaReference("media reference was encrypted at epoch 3")
            val policy = MarmotKitException.InvalidMediaReference("no locator this client may fetch")
            assertTrue(isStaleMediaReferenceEpoch(staleEpochRejection()))
            assertTrue(isStaleMediaReferenceEpoch(IllegalStateException("wrapped", unsettled)))
            assertFalse(isStaleMediaReferenceEpoch(untyped))
            assertFalse(isStaleMediaReferenceEpoch(policy))
            val calls = mutableListOf<Pair<String, List<Any?>>>()
            val engine = recordingEngine(calls) { throw policy }
            val failure = runCatching { engine.send(listOf(artwork("party"))) }.exceptionOrNull()
            assertFalse(failure is EmojiChatChangedException)
            assertEquals(1, calls.count { it.first == "uploadMedia" })
            assertEquals(1, calls.count { it.first == "submitTaggedMedia" })
        }

    /** Each failure kind has its own notice: over the limit and a changed chat are not the generic failure. */
    @Test
    fun limitAndChangedChatHaveSpecificNotices() {
        val generic = sendFailureMessageRes(IllegalStateException("x"))
        val limit = sendFailureMessageRes(EmojiSendLimitException("too many"))
        val changed = sendFailureMessageRes(EmojiChatChangedException(IllegalStateException("x")))
        assertFalse(limit == generic)
        assertFalse(changed == generic)
        assertFalse(limit == changed)
    }

    /** A send over MDK's tag limits, or with an unsendable code, fails before any native call. */
    @Test
    fun limitsAreCheckedBeforeAnyUpload() =
        runTest {
            val calls = mutableListOf<Pair<String, List<Any?>>>()
            val engine = recordingEngine(calls)
            val tooMany = (0..64).map { artwork("c$it") }
            assertTrue(runCatching { engine.send(tooMany) }.exceptionOrNull() is EmojiSendLimitException)
            val unsendable = listOf(LocalEmojiArtwork(":bad.code:", "x.png", "image/png", byteArrayOf(1)))
            assertTrue(runCatching { engine.send(unsendable) }.exceptionOrNull() is EmojiSendLimitException)
            assertEquals(emptyList<String>(), calls.map { it.first })
            engine.send((0 until 64).map { artwork("c$it") })
            assertEquals(2, calls.size)
        }

    /** Tag values over the byte limit are refused once the URLs are known, before publishing. */
    @Test
    fun oversizedTagValuesAreRefused() {
        val tags = listOf(listOf("emoji", "party", "u".repeat(17 * 1024)))
        assertTrue(runCatching { checkEmojiTagBytes(tags) }.exceptionOrNull() is EmojiSendLimitException)
        checkEmojiTagBytes(listOf(listOf("emoji", "party", "https://blob/party.png")))
    }

    /** When the account, chat or send changed during the upload, nothing is published. */
    @Test
    fun scopeChangeAfterUploadStopsBeforePublishing() =
        runTest {
            val calls = mutableListOf<Pair<String, List<Any?>>>()
            val failure =
                runCatching {
                    recordingEngine(calls).send(
                        listOf(artwork("party")),
                        ensureCurrent = { check(calls.none { it.first == "uploadMedia" }) { "account changed" } },
                    )
                }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(listOf("uploadMedia"), calls.map { it.first })
        }

    /** A retired owner is refused before uploading any artwork. */
    @Test
    fun retiredOwnerStartsNoUpload() =
        runTest {
            val calls = mutableListOf<Pair<String, List<Any?>>>()
            val result =
                runCatching {
                    recordingEngine(calls).send(listOf(artwork("party")), ensureCurrent = { error("owner retired") })
                }
            assertTrue(result.exceptionOrNull() is IllegalStateException)
            assertTrue(calls.isEmpty())
        }

    /** Reaction tokens include both colons within MDK's content limit, before any upload occurs. */
    @Test
    fun oversizedReactionStartsNoUpload() =
        runTest {
            val calls = mutableListOf<Pair<String, List<Any?>>>()
            val code = "a".repeat(63)
            val result =
                runCatching {
                    recordingEngine(calls).sendReactionWithCustomEmoji(
                        "a",
                        "g",
                        "parent",
                        ":$code:",
                        listOf(artwork(code)),
                        EmojiUploadCache(),
                        currentEpoch = { 7uL },
                    )
                }
            assertTrue(result.exceptionOrNull() is EmojiSendLimitException)
            assertTrue(calls.isEmpty())
        }

    /** A failed upload sends nothing, so no message can reference an image that is not stored. */
    @Test
    fun failedUploadSendsNothing() =
        runTest {
            val calls = mutableListOf<String>()
            val engine =
                nativeBoundary { method, _ ->
                    calls += method
                    error("upload failed")
                }
            val failure = runCatching { engine.send(listOf(artwork("party"))) }
            assertTrue(failure.exceptionOrNull() is EmojiUploadFailure)
            assertEquals(listOf("uploadMedia"), calls)
        }

    /** A connection loss during upload is a definite failure, never an uncertain delivery. */
    @Test
    fun uploadStageTransportLossIsADefiniteFailure() =
        runTest {
            val engine = nativeBoundary { _, _ -> throw MarmotKitException.TransportClosed() }
            val failure = runCatching { engine.send(listOf(artwork("party"))) }.exceptionOrNull()
            assertTrue(failure is EmojiUploadFailure)
            assertFalse(isAmbiguousRelayDeliveryError(failure!!))
            assertTrue(isRetryableEmojiUploadFailure(failure))
        }

    /** Loss of the publish call itself stays ambiguous and is never retried. */
    @Test
    fun publicationStageTransportLossStaysUncertain() =
        runTest {
            val engine = recordingEngine(mutableListOf()) { throw MarmotKitException.TransportClosed() }
            val failure = runCatching { engine.send(listOf(artwork("party"))) }.exceptionOrNull()
            assertFalse(failure is EmojiUploadFailure)
            assertTrue(isAmbiguousRelayDeliveryError(failure!!))
            assertFalse(isRetryableEmojiUploadFailure(failure))
        }

    /** Only upload failures that look like connectivity are retried by the recovery loop. */
    @Test
    fun retryPolicyAcceptsConnectivityUploadFailuresOnly() {
        assertTrue(isRetryableEmojiUploadFailure(EmojiUploadFailure(MarmotKitException.TransportClosed())))
        assertTrue(isRetryableEmojiUploadFailure(EmojiUploadFailure(java.io.IOException("connection reset"))))
        assertFalse(isRetryableEmojiUploadFailure(EmojiUploadFailure(IllegalStateException("blob rejected"))))
        assertFalse(isRetryableEmojiUploadFailure(MarmotKitException.TransportClosed()))
        assertFalse(isRetryableEmojiUploadFailure(EmojiSendLimitException("too many")))
    }

    /** Composer artwork is used for messages and replies while an injected text publisher keeps its own contract. */
    @Test
    fun emojiSendAppliesWithoutAnInjectedPublisher() {
        assertTrue(emojiSendApplies(customPublisherInjected = false))
        assertFalse(emojiSendApplies(customPublisherInjected = true))
    }

    /** The tag always names the first locator, so peers resolve the same blob across epochs. */
    @Test
    fun tagsNameTheFirstLocatorRegardlessOfEpoch() {
        val art = artwork("party")
        val tags = emojiTags(listOf(art), mapOf(art.sha256 to reference("https://blob/party.png")))
        assertEquals(listOf(listOf("emoji", "party", "https://blob/party.png")), tags)
    }
}

/** MDK's typed refusal of a media reference encrypted at an epoch the group has left. */
internal fun staleEpochRejection() = MarmotKitException.MediaReferenceStaleEpoch(sourceEpoch = 3uL, currentEpoch = 4uL)
