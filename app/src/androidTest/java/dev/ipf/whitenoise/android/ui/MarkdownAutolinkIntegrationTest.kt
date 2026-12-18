package dev.ipf.whitenoise.android.ui

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.core.mayNameNostrEventCardReference
import dev.ipf.whitenoise.android.core.messageContainsOnlyNostrEventReferences
import dev.ipf.whitenoise.android.core.nostrEventReferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MarkdownAutolinkIntegrationTest {
    @Test
    fun actualParserKeepsHttpUrlsClickableFromMessageText() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MarmotAndroid.initialize(context)
        val root = File(context.cacheDir, "markdown-autolink-${UUID.randomUUID()}").apply { mkdirs() }
        val destinations =
            try {
                Marmot(root.absolutePath, emptyList(), marmotDeploymentWhiteNoise()).use { marmot ->
                    listOf(
                        "https://example.com/path?q=1#section",
                        "See http://example.com/a_(b)?q=two#three.",
                    ).flatMap { messageText ->
                        val document = marmot.parseMarkdown(messageText)
                        val optimistic = optimisticRecord(messageText, document)
                        val projected = TimelineProjector.toAppMessageRecord(projectedRecord(messageText, document))
                        listOf(optimistic, projected).map { record -> linkDestination(record) }
                    }
                }
            } finally {
                root.deleteRecursively()
            }

        assertEquals(
            listOf(
                "https://example.com/path?q=1#section",
                "https://example.com/path?q=1#section",
                "http://example.com/a_(b)?q=two#three",
                "http://example.com/a_(b)?q=two#three",
            ),
            destinations,
        )
    }

    /** Exercise the actual native verdict. A flavor alias accepted for intents may still be inert in messages. */
    @Test
    fun pinnedParserOwnsChatAliasNavigation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MarmotAndroid.initialize(context)
        val root = File(context.cacheDir, "markdown-alias-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            Marmot(root.absolutePath, emptyList(), marmotDeploymentWhiteNoise()).use { marmot ->
                listOf("marmot", "whitenoise", "whitenoise-staging").forEach { scheme ->
                    assertChatRoute(marmot, scheme, opens = true)
                }
                listOf("whitenoise-dev", "whitenoise-dev-other").forEach { scheme ->
                    assertChatRoute(marmot, scheme, opens = false)
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** A clickable chat must dispatch its canonical local action exactly once, never a browser URL. */
    private fun assertChatRoute(
        marmot: Marmot,
        scheme: String,
        opens: Boolean,
    ) {
        val source = "[Book club]($scheme://chat/00112233AABBCCDD)"
        val paragraph = marmot.parseMarkdown(source).blocks.single() as MarkdownBlockFfi.Paragraph
        val link = paragraph.inlines.single() as MarkdownInlineFfi.Link
        val actions = mutableListOf<LinkAnnotation>()
        val text =
            markdownInlinesToAnnotatedString(
                paragraph.inlines,
                SpanStyle(),
                SpanStyle(),
                linkListener = { actions += it },
            )
        val annotations = text.getLinkAnnotations(0, text.length)
        assertEquals("Book club", text.text)
        if (opens) {
            assertTrue(scheme, link.verdict is MarkdownLinkVerdictFfi.InApp)
            val tap = annotations.single().item as LinkAnnotation.Clickable
            checkNotNull(tap.linkInteractionListener).onClick(tap)
            val target = (actions.single() as LinkAnnotation.Clickable).tag
            assertEquals(APP_LINK_TAG_PREFIX + "marmot://chat/00112233aabbccdd", target)
        } else {
            assertEquals(scheme, MarkdownLinkVerdictFfi.Inert, link.verdict)
            assertTrue(scheme, annotations.isEmpty())
        }
    }

    @Test
    fun pinnedParserCollectsBarePublicEventReferencesLikeExplicitLinks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MarmotAndroid.initialize(context)
        val root = File(context.cacheDir, "markdown-bare-event-${UUID.randomUUID()}").apply { mkdirs() }
        val bareReferences =
            listOf(
                "note1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0s675dzg",
                "nevent1qqspzyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zygp03mhxue69uhhyetvv9ujuetcv" +
                    "9khqmr99au8s7rc0pu8s7rc0pu8s7rc0pu8s7rc0pu8s7rc0pu8s7rc0pu8s7rc0pu8s7rc0pu8s7rc0pu8s7rc0" +
                    "pu8s7rc0pu8s7rc0pu8s7rc0pu8s7rc0pu8s7rc0pu8s7rc0pu8s7rc0pu8s7rc0pu8s7rc0pu8s7rc0pu8s7rcx" +
                    "5kvyq",
                "naddr1qqr8qctjwdjhyq3q9g4z52329g4z52329g4z52329g4z52329g4z52329g4z52329g4qxpqqqpmej3zpr9" +
                    "z",
            )
        try {
            Marmot(root.absolutePath, emptyList(), marmotDeploymentWhiteNoise()).use { marmot ->
                for (bare in bareReferences) {
                    val forms = listOf(bare, "($bare).", "nostr:$bare", "https://njump.me/$bare")
                    assertTrue(forms.all(::mayNameNostrEventCardReference))
                    val occurrences = forms.map { nostrEventReferences(marmot.parseMarkdown(it)).single() }
                    assertEquals(1, occurrences.map { it.reference.stableId }.distinct().size)
                    assertEquals(bare, occurrences.first().authoredReference)
                    assertTrue(messageContainsOnlyNostrEventReferences(bare, occurrences.take(1)))
                }
                val note = bareReferences.first()
                val badChecksum = note.dropLast(1) + if (note.endsWith('q')) "p" else "q"
                for (literal in listOf("foot$note", "njump.me/$note", "`$note`", badChecksum)) {
                    assertTrue(nostrEventReferences(marmot.parseMarkdown(literal)).isEmpty())
                }
                val repeated = (bareReferences + note).joinToString(" ")
                assertEquals(3, nostrEventReferences(marmot.parseMarkdown(repeated)).size)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun linkDestination(record: AppMessageRecordFfi): String {
        val paragraph = record.contentTokens.blocks.single() as MarkdownBlockFfi.Paragraph
        return markdownLinkDestinations(
            markdownInlinesToAnnotatedString(
                inlines = paragraph.inlines,
                codeStyle = SpanStyle(),
                linkStyle = SpanStyle(),
            ),
        ).single()
    }

    /** Builds an optimistic sent record carrying the given text and markdown document. */
    private fun optimisticRecord(
        text: String,
        document: dev.ipf.marmotkit.MarkdownDocumentFfi,
    ) = AppMessageRecordFfi(
        messageIdHex = "temp",
        invalidated = false,
        direction = "sent",
        groupIdHex = "group",
        sender = "alice",
        plaintext = text,
        contentTokens = document,
        kind = 9uL,
        tags = emptyList(),
        sourceEpoch = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        recordedAt = 1uL,
        receivedAt = 1uL,
        sticker = null,
    )

    /** Builds the confirmed timeline projection of a sent message with the given text and markdown document. */
    private fun projectedRecord(
        text: String,
        document: dev.ipf.marmotkit.MarkdownDocumentFfi,
    ) = TimelineMessageRecordFfi(
        agentItem = null,
        agentItemFirstEventMissing = false,
        clientToken = null,
        messageIdHex = "confirmed",
        sourceMessageIdHex = "source",
        sourceEpoch = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        direction = "sent",
        groupIdHex = "group",
        sender = "alice",
        plaintext = text,
        contentTokens = document,
        kind = 9uL,
        tags = emptyList(),
        timelineAt = 1uL,
        receivedAt = 1uL,
        replyToMessageIdHex = null,
        replyPreview = null,
        mediaJson = null,
        media = emptyList(),
        thread = null,
        poll = null,
        groupSystem = null,
        hasReports = false,
        edit = null,
        reactions = TimelineReactionSummaryFfi(byEmoji = emptyList(), userReactions = emptyList()),
        deleted = false,
        deletionSource = DeletionSourceFfi.UNKNOWN,
        deletedByMessageIdHex = null,
        invalidationStatus = null,
        sticker = null,
        importedFrom = null,
        recipientConfirmed = false,
        historyImportProvenance = null,
    )
}
