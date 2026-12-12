package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.core.Nip30Emoji
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.ui.CustomEmojiStore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException

class ConversationEmojiArtworkTest {
    private val source = ConversationEmojiSource("message", 0, reference(0))

    @Test
    fun receivedOriginalsBeyondTheRemainingBudgetStayLiteral() =
        runTest {
            val known = artwork(":local:", 4, "local.png")
            val sources = mapOf(":first:" to source, ":second:" to source.copy(attachmentIndex = 1))
            val budgets = mutableListOf<Long>()
            val result =
                resolveConversationEmojiArtwork(
                    listOf(":first:", ":local:", ":second:"),
                    mapOf(known.shortcode to known),
                    sources,
                    10,
                ) { code, _, remaining ->
                    budgets += remaining
                    if (remaining < 4) throw AttachmentTooLargeToPresentException(remaining, 4)
                    artwork(code, 4)
                }
            assertEquals(listOf(":first:", ":local:"), result.map { it.shortcode })
            assertEquals(listOf(6L, 2L), budgets)
        }

    @Test
    fun receivedReadsUseThePickerImageCap() =
        runTest {
            val budgets = mutableListOf<Long>()
            val sources = mapOf(":first:" to source, ":second:" to source.copy(attachmentIndex = 1))
            resolveConversationEmojiArtwork(listOf(":first:"), emptyMap(), sources) { code, _, limit ->
                budgets += limit
                artwork(code, 1)
            }
            val both = listOf(":first:", ":second:")
            resolveConversationEmojiArtwork(both, emptyMap(), sources, 10, 6) { code, _, limit ->
                budgets += limit
                artwork(code, 5)
            }
            assertEquals(listOf(CustomEmojiStore.MAX_BYTES.toLong(), 6L, 5L), budgets)
        }

    @Test
    fun unreadableReceivedOriginalsStayLiteral() =
        runTest {
            val known = artwork(":local:", 1, "local.png")
            val sources = mapOf(":forged:" to source, ":huge:" to source.copy(attachmentIndex = 1))
            val result =
                resolveConversationEmojiArtwork(
                    listOf(":forged:", ":local:", ":huge:"),
                    mapOf(known.shortcode to known),
                    sources,
                    maxImageBytes = 4,
                ) { code, _, _ ->
                    if (code == ":forged:") error("emoji plaintext hash mismatch")
                    artwork(code, 5, "huge.png")
                }
            assertEquals(listOf(":local:"), result.map { it.shortcode })
        }

    @Test
    fun onlyLostConnectivityFailsTheLookupForRetry() =
        runTest {
            val sources = mapOf(":remote:" to source)

            suspend fun outcome(
                failure: Exception,
                offline: Boolean,
            ): Throwable? =
                runCatching {
                    resolveConversationEmojiArtwork(
                        listOf(":remote:"),
                        emptyMap(),
                        sources,
                        deviceOffline = { offline },
                    ) { _, _, _ -> throw failure }
                }.exceptionOrNull()
            val unresolved = UnknownHostException("Unable to resolve host")
            assertTrue(outcome(unresolved, offline = true) is EmojiArtworkConnectionLost)
            val closed = IllegalStateException("upload", MarmotKitException.TransportClosed())
            assertTrue(outcome(closed, offline = false) is EmojiArtworkConnectionLost)
        }

    @Test
    fun contentFailuresStayLiteralOffline() =
        runTest {
            val sources = mapOf(":huge:" to source, ":forged:" to source.copy(attachmentIndex = 1))
            val skipped = mutableListOf<Throwable>()
            val result =
                resolveConversationEmojiArtwork(
                    listOf(":huge:", ":forged:"),
                    emptyMap(),
                    sources,
                    deviceOffline = { true },
                    onUnreadable = { skipped += it },
                ) { code, _, limit ->
                    if (code == ":huge:") throw AttachmentTooLargeToPresentException(limit, limit + 1)
                    throw ReceivedEmojiMismatchException()
                }
            assertTrue(result.isEmpty())
            assertEquals(
                listOf(AttachmentTooLargeToPresentException::class.java, ReceivedEmojiMismatchException::class.java),
                skipped.map { it.javaClass },
            )
        }

    @Test
    fun lostConnectionIsRetryableAtTheSendBoundary() {
        val lost = EmojiArtworkConnectionLost(UnknownHostException("Unable to resolve host"))
        assertTrue(isRetryableEmojiUploadFailure(EmojiUploadFailure(lost)))
        assertFalse(isRetryableEmojiUploadFailure(EmojiUploadFailure(UnknownHostException("Unable to resolve host"))))
        assertFalse(isRetryableEmojiUploadFailure(lost))
    }

    @Test
    fun deadImageHostOnlineStaysLiteral() =
        runTest {
            val skipped = mutableListOf<Throwable>()
            val result =
                resolveConversationEmojiArtwork(
                    listOf(":remote:"),
                    emptyMap(),
                    mapOf(":remote:" to source),
                    deviceOffline = { false },
                    onUnreadable = { skipped += it },
                ) { _, _, _ -> throw IOException("connection timed out") }
            assertTrue(result.isEmpty())
            assertEquals(listOf(IOException::class.java), skipped.map { it.javaClass })
        }

    @Test
    fun exhaustedBudgetSkipsTheRead() =
        runTest {
            val known = artwork(":local:", 4, "local.png")
            var reads = 0
            val result =
                resolveConversationEmojiArtwork(
                    listOf(":local:", ":remote:"),
                    mapOf(known.shortcode to known),
                    mapOf(":remote:" to source),
                    maxBytes = 4,
                ) { code, _, _ ->
                    reads++
                    artwork(code, 0, "remote.png")
                }
            assertEquals(listOf(":local:"), result.map { it.shortcode })
            assertEquals(0, reads)
        }

    @Test
    fun tagOverflowDoesNotReadOriginals() =
        runTest {
            val sources = (0..Nip30Emoji.MAX_TAGS).associate { ":code$it:" to source }
            var reads = 0
            val result =
                runCatching {
                    resolveConversationEmojiArtwork(sources.keys.toList(), emptyMap(), sources) { _, _, _ ->
                        reads++
                        error("an oversized request must be rejected before this read")
                    }
                }
            assertTrue(result.exceptionOrNull() is EmojiSendLimitException)
            assertEquals(0, reads)
        }

    @Test
    fun unknownAndRepeatedCodesDoNotAddReads() =
        runTest {
            var reads = 0
            val codes = listOf(":remote:", ":unknown:", ":remote:")
            val result =
                resolveConversationEmojiArtwork(codes, emptyMap(), mapOf(":remote:" to source)) { code, _, _ ->
                    reads++
                    artwork(code, 1, "remote.png")
                }
            assertEquals(listOf(":remote:"), result.map { it.shortcode })
            assertEquals(1, reads)
        }

    private fun artwork(
        code: String,
        size: Int,
        name: String = "received.png",
    ) = LocalEmojiArtwork(code, name, "image/png", ByteArray(size))
}
