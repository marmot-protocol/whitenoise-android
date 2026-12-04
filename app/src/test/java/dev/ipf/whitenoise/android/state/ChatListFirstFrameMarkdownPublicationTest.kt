package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.TimelinePageFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ChatListFirstFrameMarkdownPublicationTest {
    /** Verifies projected Markdown is attached before a hidden list publishes its first visible row. */
    @Test
    fun projectedMarkdownIsAttachedBeforeTheFirstVisiblePublication() =
        runTest {
            val tokens = richMarkdown()
            val controller = controller()
            try {
                controller.setChatListVisible(false)
                controller.applyChatListRow(
                    notificationChatListRow().copy(
                        lastMessage =
                            notifiedMessagePreview().copy(
                                plaintext = "**Rendered first**",
                                contentTokens = tokens,
                            ),
                    ),
                )

                controller.setChatListVisible(true)

                assertSame(tokens, controller.items.single().previewTokens)
            } finally {
                controller.onCleared()
            }
        }

    /** Verifies returning to the list exposes the newest projected document without a stale frame. */
    @Test
    fun returningToTheListPublishesTheLatestProjectedDocument() =
        runTest {
            val first = markdown("First")
            val latest = markdown("Latest")
            val controller = controller()
            try {
                controller.setChatListVisible(false)
                controller.applyChatListRow(
                    notificationChatListRow().copy(
                        lastMessage = notifiedMessagePreview().copy(plaintext = "*First*", contentTokens = first),
                    ),
                )
                controller.setChatListVisible(true)
                assertSame(first, controller.items.single().previewTokens)

                controller.setChatListVisible(false)
                controller.applyChatListRow(
                    notificationChatListRow().copy(
                        lastMessage =
                            notifiedMessagePreview().copy(
                                messageIdHex = "e3".repeat(32),
                                plaintext = "**Latest**",
                                contentTokens = latest,
                                timelineAt = 3uL,
                            ),
                        activitySortAt = 3uL,
                        updatedAt = 3uL,
                    ),
                )
                controller.setChatListVisible(true)

                assertSame(latest, controller.items.single().previewTokens)
            } finally {
                controller.onCleared()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun lateFallbacksCannotPublishOrReleaseTheNextBindingsReservations() =
        runTest {
            val row = notificationChatListRow()
            val textPreview = notifiedMessagePreview()
            val mediaPreview = textPreview.copy(messageIdHex = "e3".repeat(32), plaintext = "")
            val mediaRow = row.copy(groupIdHex = "a3".repeat(32), lastMessage = mediaPreview)
            val rows = listOf(row.copy(lastMessage = textPreview), mediaRow)
            val parseRequests = mutableListOf<CompletableDeferred<MarkdownDocumentFfi>>()
            val mediaRequests = mutableListOf<CompletableDeferred<TimelinePageFfi>>()
            var epoch = 1L
            var publications = 0
            val enrichment =
                ChatListPreviewEnrichment(
                    scope = backgroundScope,
                    isActiveBindEpoch = { it == epoch },
                    scheduleRecompute = { publications++ },
                    parseMarkdown = {
                        CompletableDeferred<MarkdownDocumentFfi>().also { parseRequests.add(it) }.await()
                    },
                    loadLatestMessagePage = { _, _ ->
                        CompletableDeferred<TimelinePageFfi>().also { mediaRequests.add(it) }.await()
                    },
                )

            enrichment.schedule(rows, ACCOUNT_REF, epoch)
            runCurrent()
            assertEquals(1, parseRequests.size)
            assertEquals(1, mediaRequests.size)
            epoch++
            enrichment.clear()
            enrichment.schedule(rows, "bob", epoch)
            runCurrent()
            assertEquals(2, parseRequests.size)
            assertEquals(2, mediaRequests.size)

            val media =
                timelineRecord(mediaPreview.messageIdHex, mediaPreview.timelineAt, plaintext = "").copy(
                    groupIdHex = mediaRow.groupIdHex,
                    tags = listOf(MessageTagFfi(listOf("imeta", "filename current.pdf"))),
                )
            val currentPage = timelinePage(media)
            parseRequests.first().complete(markdown("Old"))
            mediaRequests.first().complete(currentPage)
            runCurrent()
            assertTrue(enrichment.previewTokensByText.isEmpty())
            assertTrue(enrichment.mediaPreviewFallbackByMessageId.isEmpty())
            assertEquals(0, publications)
            enrichment.schedule(rows, "bob", epoch)
            runCurrent()
            assertEquals(2, parseRequests.size)
            assertEquals(2, mediaRequests.size)

            val current = markdown("Current")
            parseRequests.last().complete(current)
            mediaRequests.last().complete(currentPage)
            runCurrent()
            assertSame(current, enrichment.previewTokensByText.values.single())
            val mediaFallback = enrichment.mediaPreviewFallbackByMessageId.getValue(mediaPreview.messageIdHex)
            assertEquals("current.pdf", mediaFallback.filename)
            assertEquals(2, publications)
        }

    /** Creates an account-bound controller without member-fetch side effects. */
    private fun controller() =
        ChatsController(
            appState = appState(),
            initialAccountRef = ACCOUNT_REF,
            memberSnapshotLoader = { _, _ -> emptyList() },
        )

    /** Creates the minimal active-account state required to project chat rows. */
    private fun appState() =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext<Context>(),
            draftStore = DraftStore(EmptyDraftPersistence),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts =
                listOf(
                    AccountSummaryFfi(
                        label = ACCOUNT_REF,
                        accountIdHex = ACCOUNT_ID,
                        localSigning = true,
                        externalSigning = false,
                        signedOut = false,
                        running = true,
                        unlinked = false,
                    ),
                ),
            activeAccountRef = ACCOUNT_REF,
        )

    /** Wraps [text] in a non-empty projected paragraph document. */
    private fun markdown(text: String) =
        MarkdownDocumentFfi(
            truncated = false,
            blocks = listOf(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(text)))),
            blankLinesBefore = ByteArray(0),
        )

    /** Builds a mixed-format document that exercises structured first-frame ownership. */
    private fun richMarkdown() =
        MarkdownDocumentFfi(
            truncated = false,
            blocks =
                listOf(
                    MarkdownBlockFfi.Heading(2u, listOf(MarkdownInlineFfi.Text("Release 🚀"))),
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text("bold"))),
                            MarkdownInlineFfi.Text(" "),
                            MarkdownInlineFfi.Emph(listOf(MarkdownInlineFfi.Text("مهم"))),
                            MarkdownInlineFfi.Text(" "),
                            MarkdownInlineFfi.Code("v1"),
                            MarkdownInlineFfi.Text(" "),
                            MarkdownInlineFfi.Link(
                                dest = "https://example.com/release",
                                title = null,
                                children = listOf(MarkdownInlineFfi.Text("details")),
                                classification = MarkdownLinkDestinationKindFfi.WEB,
                            ),
                            MarkdownInlineFfi.Text(" "),
                            MarkdownInlineFfi.NostrMention(
                                MarkdownNostrEntityFfi(
                                    MarkdownNostrHrpFfi.NPUB,
                                    "npub1" + "q".repeat(58),
                                ),
                            ),
                        ),
                    ),
                ),
            blankLinesBefore = ByteArray(0),
        )

    private object EmptyDraftPersistence : DraftPersistence {
        /** Starts each projection test without lifecycle draft state. */
        override fun read(): Map<String, String> = emptyMap()

        /** Ignores unrelated lifecycle writes during chat-list projection tests. */
        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    private companion object {
        const val ACCOUNT_REF = "alice"
        val ACCOUNT_ID = "aa".repeat(32)
    }
}
