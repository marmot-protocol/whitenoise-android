package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.GroupSystemEventFfi
import dev.ipf.marmotkit.GroupSystemEventProvenanceFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class ConversationMarkdownTranscriptTest {
    @Test
    fun pagedTimelineExcludesHiddenDeletedExpiredAndRendersDatesSendersAndEscapedAttachments() =
        runTest {
            val pages = pagedFixturePages()
            val reader =
                object : ConversationTranscriptTimelineReader {
                    override suspend fun timelineMessages(
                        accountRef: String,
                        query: TimelineMessageQueryFfi,
                    ): TimelinePageFfi = pages.removeFirst()
                }

            val all = ConversationTranscriptExport.fetchAllMessages(reader, "account-a", GROUP_ID)
            val visible =
                ConversationMarkdownTranscript.visibleMessages(
                    messages = all,
                    hiddenIds = setOf("33".repeat(32)),
                    nowSeconds = 1_700_100_000uL,
                )

            assertEquals(listOf("11".repeat(32), "44".repeat(32)), visible.map { it.messageIdHex })

            val markdown =
                ConversationMarkdownTranscript.render(
                    group = groupRecord(name = "Design *Team* [Core]"),
                    messages = visible,
                    senderNames = mapOf(ALICE to "Alice [Lead]"),
                    exportedAt = Instant.parse("2023-11-16T12:00:00Z"),
                    zoneId = ZoneOffset.UTC,
                    selfAccountIdHex = SELF,
                    selfLabel = "You",
                )

            assertTrue(markdown.startsWith("# Design \\*Team\\* \\[Core\\]\n"))
            assertTrue(markdown.contains("- Messages: 2\n"))
            assertTrue(markdown.contains("- Range: 2023-11-14 – 2023-11-16\n"))
            assertTrue(markdown.contains("## 2023-11-14\n"))
            assertTrue(markdown.contains("**You** (22:13)\n\n> First visible message\n"))
            assertTrue(markdown.contains("## 2023-11-16\n"))
            assertTrue(markdown.contains("**Alice \\[Lead\\]** (00:00)\n\n> See attached summary.\n\n"))
            assertTrue(
                markdown.contains(
                    "- Attachment: \\[Q4\\]\\*report\\_final\\_\\(1\\)\\`\\~\\#\\|.pdf\n",
                ),
            )
            assertFalse(markdown.contains("Hidden by delete for me"))
            assertFalse(markdown.contains("Expired disappearing note"))
            assertFalse(markdown.contains("Deleted for everyone"))
        }

    @Test
    fun unterminatedCodeFenceInOneMessageDoesNotSwallowLaterDatesSendersOrAttachments() {
        val markdown =
            ConversationMarkdownTranscript.render(
                group = groupRecord(name = "Engineering"),
                messages = unterminatedFenceFixtureMessages(),
                senderNames = mapOf(ALICE to "Alice", BOB to "Bob"),
                exportedAt = Instant.parse("2023-11-16T12:00:00Z"),
                zoneId = ZoneOffset.UTC,
                selfAccountIdHex = SELF,
                selfLabel = "You",
            )

        val topLevelLines = topLevelMarkdownLines(markdown)
        assertTrue(
            "Attachment after unterminated backtick fence must stay top-level",
            "- Attachment: after-fence.pdf" in topLevelLines,
        )
        assertTrue(
            "Sender after unterminated backtick fence must stay top-level",
            "**Bob** (22:15)" in topLevelLines,
        )
        assertTrue(
            "Date header after unterminated tilde fence must stay top-level",
            "## 2023-11-16" in topLevelLines,
        )
        assertTrue(
            "Sender after unterminated tilde fence must stay top-level",
            "**You** (00:00)" in topLevelLines,
        )
        assertTrue(
            "Next entry attachment must stay top-level",
            "- Attachment: summary.txt" in topLevelLines,
        )
        assertTrue(markdown.contains("> ```\n\n- Attachment: after-fence.pdf\n"))
        assertTrue(markdown.contains("> ~~~~\n\n## 2023-11-16\n"))
    }

    private fun unterminatedFenceFixtureMessages(): List<TimelineMessageRecordFfi> =
        listOf(
            record(
                id = "11".repeat(32),
                sender = ALICE,
                plaintext = "Broken snippet:\n```kotlin\nval secret = 1",
                timelineAt = 1_700_000_000uL, // 2023-11-14 22:13 UTC
                media = listOf(acceptedAttachment(fileName = "after-fence.pdf", mediaType = "application/pdf")),
            ),
            record(
                id = "22".repeat(32),
                sender = BOB,
                plaintext = "Tilde fence:\n~~~~\nline inside tilde",
                timelineAt = 1_700_000_120uL, // 2023-11-14 22:15 UTC
            ),
            record(
                id = "33".repeat(32),
                sender = SELF,
                direction = "sent",
                plaintext = "Next day message renders cleanly.",
                timelineAt = 1_700_092_800uL, // 2023-11-16 00:00 UTC
                media = listOf(acceptedAttachment(fileName = "summary.txt", mediaType = "text/plain")),
            ),
        )

    /** Tracks CommonMark blockquote and fenced code block state to return only top-level document lines. */
    private fun topLevelMarkdownLines(markdown: String): List<String> {
        val topLevel = mutableListOf<String>()
        var openFenceChar: Char? = null
        var openFenceLength = 0
        for (line in markdown.lines()) {
            val trimmedStart = line.trimStart(' ')
            if (trimmedStart.startsWith(">")) continue
            val fenceChar = trimmedStart.firstOrNull()?.takeIf { it == '`' || it == '~' }
            val fenceLen = if (fenceChar != null) trimmedStart.takeWhile { it == fenceChar }.length else 0
            val closesFence =
                fenceChar == openFenceChar &&
                    fenceLen >= openFenceLength &&
                    trimmedStart.drop(fenceLen).isBlank()
            if (openFenceChar == null) {
                if (fenceChar != null && fenceLen >= 3) {
                    openFenceChar = fenceChar
                    openFenceLength = fenceLen
                } else {
                    topLevel.add(line)
                }
            } else if (closesFence) {
                openFenceChar = null
                openFenceLength = 0
            }
        }
        return topLevel
    }

    private fun pagedFixturePages(): ArrayDeque<TimelinePageFfi> =
        ArrayDeque(
            listOf(firstFixturePage(), secondFixturePage()),
        )

    private fun firstFixturePage(): TimelinePageFfi =
        TimelinePageFfi(
            messages =
                listOf(
                    record(
                        id = "44".repeat(32),
                        sender = ALICE,
                        plaintext = "See attached summary.",
                        timelineAt = 1_700_092_800uL, // 2023-11-16 00:00 UTC
                        media =
                            listOf(
                                acceptedAttachment(
                                    fileName = "[Q4]*report_final_(1)`~#|.pdf",
                                    mediaType = "application/pdf",
                                ),
                            ),
                    ),
                    record(
                        id = "33".repeat(32),
                        sender = BOB,
                        plaintext = "Hidden by delete for me",
                        timelineAt = 1_700_010_000uL,
                    ),
                ),
            hasMoreBefore = true,
            hasMoreAfter = false,
        )

    private fun secondFixturePage(): TimelinePageFfi =
        TimelinePageFfi(
            messages =
                listOf(
                    record(
                        id = "22".repeat(32),
                        sender = BOB,
                        plaintext = "Expired disappearing note",
                        timelineAt = 1_700_005_000uL,
                        retentionSeconds = 60uL,
                        retentionExpiresAt = 1_700_005_060uL,
                    ),
                    record(
                        id = "11".repeat(32),
                        sender = SELF,
                        direction = "sent",
                        plaintext = "First visible message",
                        timelineAt = 1_700_000_000uL, // 2023-11-14 22:13 UTC
                    ),
                    record(
                        id = "15".repeat(32),
                        sender = ALICE,
                        plaintext = "Deleted for everyone",
                        timelineAt = 1_700_002_000uL,
                        deleted = true,
                    ),
                ),
            hasMoreBefore = false,
            hasMoreAfter = false,
        )

    @Test
    fun directChatUsesTitleOverrideAndRendersSystemEventsAndAttachmentOnlyMessages() {
        val systemEvent =
            GroupSystemEventFfi(
                provenance = GroupSystemEventProvenanceFfi.AUTHENTICATED_GROUP_STATE,
                actorDisplayName = "Alice",
                subjectDisplayName = null,
                systemType = "retention_changed",
                text = "Alice turned off disappearing messages",
                actorAccountIdHex = ALICE,
                subjectAccountIdHex = null,
                name = null,
                oldName = null,
                oldRetentionSeconds = 3600uL,
                newRetentionSeconds = 0uL,
            )
        val messages =
            listOf(
                record(
                    id = "01".repeat(32),
                    sender = ALICE,
                    plaintext = "",
                    kind = 1210uL,
                    timelineAt = 1_700_000_000uL,
                    groupSystem = systemEvent,
                ),
                record(
                    id = "02".repeat(32),
                    sender = ALICE,
                    plaintext = "",
                    timelineAt = 1_700_000_120uL,
                    media =
                        listOf(
                            acceptedAttachment(
                                fileName = "invoice_[2026](1).pdf",
                                mediaType = "application/pdf",
                            ),
                        ),
                ),
            )

        val visible =
            ConversationMarkdownTranscript.visibleMessages(
                messages = messages,
                hiddenIds = emptySet(),
                nowSeconds = 1_700_500_000uL,
            )
        val markdown =
            ConversationMarkdownTranscript.render(
                group = groupRecord(name = "Direct"),
                messages = visible,
                senderNames = mapOf(ALICE to "Alice"),
                exportedAt = Instant.parse("2023-11-14T23:00:00Z"),
                zoneId = ZoneOffset.UTC,
                groupTitleOverride = "Alice",
            )

        assertTrue(markdown.startsWith("# Alice\n"))
        assertTrue(markdown.contains("- *[22:13] Alice turned off disappearing messages*\n"))
        assertTrue(markdown.contains("**Alice** (22:15)\n- Attachment: invoice\\_\\[2026\\]\\(1\\).pdf\n"))
    }

    @Test
    fun suggestedFileNameSanitizesPunctuationAndFallsBackToGroupPrefix() {
        assertEquals(
            "white-noise-transcript-design-team.md",
            ConversationMarkdownTranscript.suggestedFileName(groupRecord(name = "Design *Team*!")),
        )
        assertEquals(
            "white-noise-transcript-${GROUP_ID.take(12)}.md",
            ConversationMarkdownTranscript.suggestedFileName(groupRecord(name = "!!!")),
        )
    }

    private fun acceptedAttachment(
        fileName: String,
        mediaType: String,
    ): MediaAttachmentOutcomeFfi.Accepted =
        MediaAttachmentOutcomeFfi.Accepted(
            attachmentIndex = 0u,
            reference =
                MediaAttachmentReferenceFfi(
                    locators = listOf(MediaLocatorFfi(kind = "blossom-v1", value = "https://blossom.example/blob")),
                    ciphertextSha256 = "dd".repeat(32),
                    plaintextSha256 = "cc".repeat(32),
                    nonceHex = "ee".repeat(24),
                    fileName = fileName,
                    mediaType = mediaType,
                    version = dev.ipf.marmotkit.EncryptedMediaVersionFfi.V1,
                    sourceEpoch = 1uL,
                    dim = null,
                    thumbhash = null,
                ),
        )

    private fun groupRecord(name: String) =
        AppGroupRecordFfi(
            selfMembership = SelfMembershipFfi.MEMBER,
            groupIdHex = GROUP_ID,
            protocolProfile = dev.ipf.marmotkit.AppProtocolProfileFfi.LEGACY,
            profilePresent = false,
            endpoint = "",
            name = name,
            description = "",
            admins = emptyList(),
            relays = emptyList(),
            nostrGroupIdHex = "bb".repeat(32),
            avatarUrl = null,
            avatarDim = null,
            avatarThumbhash = null,
            imageHashHex = null,
            encryptedMedia =
                AppGroupEncryptedMediaComponentFfi(
                    componentId = 0x8008u,
                    component = "marmot.group.encrypted-media.v1",
                    required = true,
                    version = dev.ipf.marmotkit.EncryptedMediaVersionFfi.V1,
                    mediaFormat = "encrypted-media-v1",
                    allowedLocatorKinds = listOf("blossom-v1"),
                    defaultBlobEndpoints =
                        listOf(
                            AppBlobEndpointFfi(
                                locatorKind = "blossom-v1",
                                baseUrl = "https://blossom.primal.net",
                            ),
                        ),
                ),
            archived = false,
            pendingConfirmation = false,
            unrecoverable = false,
            welcomerAccountIdHex = null,
            viaWelcomeMessageIdHex = null,
            disappearingMessageSecs = 0uL,
            leaveRequestPending = false,
            leaveRequestedAtMs = null,
            leaveBlocked = false,
            disbanding = false,
            disbanded = false,
            disbandRequest = null,
        )

    @Suppress("LongParameterList")
    private fun record(
        id: String,
        sender: String,
        direction: String = "received",
        plaintext: String,
        kind: ULong = 9uL,
        timelineAt: ULong,
        media: List<MediaAttachmentOutcomeFfi> = emptyList(),
        groupSystem: GroupSystemEventFfi? = null,
        deleted: Boolean = false,
        retentionSeconds: ULong? = null,
        retentionExpiresAt: ULong? = null,
    ) = TimelineMessageRecordFfi(
        agentItem = null,
        agentItemFirstEventMissing = false,
        clientToken = null,
        messageIdHex = id,
        sourceMessageIdHex = null,
        direction = direction,
        groupIdHex = GROUP_ID,
        sender = sender,
        plaintext = plaintext,
        contentTokens = MarkdownDocumentFfi(truncated = false, blocks = emptyList(), blankLinesBefore = ByteArray(0)),
        kind = kind,
        tags = emptyList(),
        timelineAt = timelineAt,
        receivedAt = timelineAt,
        replyToMessageIdHex = null,
        replyPreview = null,
        mediaJson = null,
        media = media,
        thread = null,
        poll = null,
        groupSystem = groupSystem,
        hasReports = false,
        edit = null,
        reactions = TimelineReactionSummaryFfi(byEmoji = emptyList(), userReactions = emptyList()),
        deleted = deleted,
        deletionSource = DeletionSourceFfi.UNKNOWN,
        deletedByMessageIdHex = null,
        invalidationStatus = null,
        sourceEpoch = null,
        retentionSeconds = retentionSeconds,
        retentionExpiresAt = retentionExpiresAt,
        sticker = null,
        importedFrom = null,
        recipientConfirmed = false,
        historyImportProvenance = null,
    )

    private companion object {
        val GROUP_ID = "aa".repeat(32)
        val ALICE = "11".repeat(32)
        val BOB = "22".repeat(32)
        val SELF = "99".repeat(32)
    }
}
