package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownCodeBlockKindFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.audio.tts.projectTtsSpeakableEntry
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.mentionDisplayNameFor
import dev.ipf.whitenoise.android.state.resolveNotificationPreviewText
import dev.ipf.whitenoise.android.state.stateBAccount
import dev.ipf.whitenoise.android.state.warmNostrEntityAccountIdsBlocking
import dev.ipf.whitenoise.android.ui.conversation.messages.focusedMessagePreviewText
import dev.ipf.whitenoise.android.ui.conversation.messages.messageDetailsContentText
import dev.ipf.whitenoise.android.ui.conversation.replies.replyFallbackPreviewAnnotatedText
import dev.ipf.whitenoise.android.ui.conversation.replies.replyFallbackPreviewText
import dev.ipf.whitenoise.android.ui.group.MEMBER_HEX
import dev.ipf.whitenoise.android.ui.group.MEMBER_NPROFILE
import dev.ipf.whitenoise.android.ui.group.MEMBER_NPUB
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Profile labels agree across projections without acquiring semantic mention or notification authority. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProfileReferencePresentationCoverageTest {
    private val codeStyle = SpanStyle(fontFamily = FontFamily.Monospace)

    /** Both native profile node kinds retain the same name, style and canonical tap destination. */
    @Test fun equivalentParsedProfilesShareTheirLabelWithoutRosterAuthority() {
        for (inline in profiles()) {
            val entity = entity(inline)
            val rendered =
                markdownInlinesToAnnotatedString(
                    inlines = listOf(inline),
                    codeStyle = codeStyle,
                    linkStyle = SpanStyle(),
                    mentionDisplayName = { "Alice" },
                )
            assertEquals("@Alice", rendered.text)
            assertEquals(
                TextDirection.Content,
                rendered
                    .paragraphStyles
                    .single()
                    .item
                    .textDirection,
            )
            val preview =
                markdownDocumentToPreviewAnnotatedString(document(inline), codeStyle, mentionDisplayName = { "Alice" })
            assertEquals(
                TextDirection.Content,
                preview
                    .paragraphStyles
                    .single()
                    .item
                    .textDirection,
            )
            assertEquals(
                FontWeight.Bold,
                rendered
                    .spanStyles
                    .single()
                    .item
                    .fontWeight,
            )
            assertEquals(
                NOSTR_PROFILE_LINK_TAG_PREFIX + entity.bech32,
                (rendered.getLinkAnnotations(0, rendered.length).single().item as LinkAnnotation.Clickable).tag,
            )
            assertEquals("@Alice", markdownDocumentToPreviewText(document(inline), mentionDisplayName = { "Alice" }))
            assertEquals("@Alice.", markdownDocumentToSpeakableText(document(inline), mentionDisplayName = { "Alice" }))
        }
    }

    /** Focused excerpts apply direction once across their authored separators and remain inert. */
    @Test fun focusedProfilePreviewHasOneDirectionRangeForTheCompleteExcerpt() {
        val first = document(profiles().last())
        val second = document(MarkdownInlineFfi.Text("second"))
        for (blocks in listOf(first.blocks, first.blocks + second.blocks)) {
            val preview = focusedMessagePreviewText("", first.copy(blocks = blocks), mentionDisplayName = { "Alice" })
            val direction = preview.paragraphStyles.single()
            assertEquals(TextDirection.Content, direction.item.textDirection)
            assertEquals(0, direction.start)
            assertEquals(preview.length, direction.end)
            assertEquals(if (blocks.size == 1) "@Alice" else "@Alice\n\nsecond", preview.text)
            assertTrue(preview.getLinkAnnotations(0, preview.length).isEmpty())
        }
    }

    /** A missing name remains a bounded clickable identity and can resolve without changing its target. */
    @Test fun unresolvedUriAndMentionKeepTheSameSafeFallback() {
        for (inline in profiles()) {
            val entity = entity(inline)
            val display =
                markdownNostrEntityDisplay(entity, inline is MarkdownInlineFfi.NostrMention, { null })
            assertEquals("@" + shortenedBech32(entity.bech32), display.visibleText)
            assertTrue(display.opensProfile)
            assertEquals(display.visibleText, markdownDocumentToPreviewText(document(inline)))
            assertEquals("@Alice", markdownNostrEntityDisplay(entity, false, { "Alice" }).visibleText)
        }
    }

    /** UTF-16 highlight coordinates still address the visible URI label beside supplementary characters. */
    @Test fun profileUriSpeechSpansMatchVisibleTextWithoutDirectionCharacters() {
        val uri = profiles().last()
        val parsed = document(MarkdownInlineFfi.Text("😀 "), uri, MarkdownInlineFfi.Text("!"))
        val projection = markdownDocumentToSpeakableProjection(parsed, mentionDisplayName = { "Alice" })
        val rendered =
            markdownInlinesToAnnotatedString(
                inlines = (parsed.blocks.single() as MarkdownBlockFfi.Paragraph).inlines,
                codeStyle = codeStyle,
                linkStyle = SpanStyle(),
                mentionDisplayName = { "Alice" },
            )
        assertEquals("😀 @Alice!", rendered.text)
        val span = projection.spans.single { it.leafId == "b0/n1" }
        assertEquals(SpeakableTextProjectionSpan(3, 9, "b0/n1", 0, 6), span)
        assertEquals("@Alice", projection.text.substring(span.spokenStart, span.spokenEnd))
        val link = rendered.getLinkAnnotations(0, rendered.length).single()
        assertEquals("@Alice", rendered.text.substring(link.start + span.visibleStart, link.start + span.visibleEnd))
        assertEquals(span.visibleEnd, link.end - link.start)
    }

    /** Display hydration accepts profile URIs without broadening the existing self-mention collector. */
    @Test fun profileHydrationAndSelfMentionDetectionStayDistinct() {
        val uri = MarkdownInlineFfi.NostrUri(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPROFILE, MEMBER_NPROFILE))
        assertEquals(setOf(MEMBER_NPROFILE), markdownDocumentProfileReferenceBech32s(document(uri)))
        assertEquals(emptySet<String>(), markdownDocumentMentionBech32s(document(uri)))
        assertFalse(documentMentionsAccount(document(uri), MEMBER_HEX) { MEMBER_HEX })
        val mention = MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, MEMBER_NPUB))
        assertTrue(documentMentionsAccount(document(mention), MEMBER_HEX) { MEMBER_HEX })
    }

    /** Duplicate profile references resolve once per parsed representation in a notification projection. */
    @Test fun notificationPreviewHydratesUrisAndMentionsBeforeFlattening() {
        runTest {
            val references = profiles()
            val parsed = document(*(references + references).toTypedArray())
            val calls = mutableListOf<String>()
            val preview =
                resolveNotificationPreviewText(
                    raw = "authored identity text",
                    parseMarkdown = { parsed },
                    mentionDisplayName = {
                        calls += it
                        "Alice"
                    },
                )
            assertEquals(listOf(MEMBER_NPUB, MEMBER_NPROFILE), calls)
            assertEquals("@Alice".repeat(8), preview)
        }
    }

    /** Code, hashes, secrets and non-profile Nostr entities remain literal or inert and never hydrate. */
    @Test fun nonProfileAndLiteralInputsDoNotAcquireProfileIdentity() {
        val note = MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NOTE, "note1" + "q".repeat(58))
        val parsed =
            MarkdownDocumentFfi(
                blocks =
                    listOf(
                        MarkdownBlockFfi.Paragraph(
                            listOf(
                                MarkdownInlineFfi.Text("nsec1invalid " + "ab".repeat(32)),
                                MarkdownInlineFfi.Code(MEMBER_NPUB),
                                MarkdownInlineFfi.NostrUri(note),
                            ),
                        ),
                        MarkdownBlockFfi.CodeBlock(MarkdownCodeBlockKindFfi.FENCED, "", MEMBER_NPROFILE),
                    ),
                truncated = false,
                blankLinesBefore = byteArrayOf(),
            )
        assertEquals(emptySet<String>(), markdownDocumentProfileReferenceBech32s(parsed))
        assertEquals(null, markdownNostrEntityDisplay(note, false, { error("Event is not a profile") }).name)
        assertFalse(markdownNostrEntityDisplay(note, false, null).opensProfile)
    }

    /** Presentation collection obeys the same sibling/depth budgets as the visible Markdown projection. */
    @Test fun collectionIsBoundedForPeerControlledTrees() {
        val uri = profiles().last()
        val broad = List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { MarkdownInlineFfi.Text("") } + uri
        assertEquals(emptySet<String>(), markdownInlineProfileReferenceBech32s(broad))
        var deep: MarkdownInlineFfi = uri
        repeat(1000) { deep = MarkdownInlineFfi.Emph(listOf(deep)) }
        assertEquals(emptySet<String>(), markdownInlineProfileReferenceBech32s(listOf(deep)))
        assertEquals(setOf(MEMBER_NPROFILE), markdownInlineProfileReferenceBech32s(listOf(uri, uri)))
    }

    /** Typed disclosure previews hydrate profile labels while semantic mention collection is unchanged. */
    @Test fun disclosureProjectionIncludesItsProfileNames() {
        val uri = profiles().last()
        val parsed =
            MarkdownDocumentFfi(
                listOf(
                    MarkdownBlockFfi.Details(listOf(uri), false, listOf(document(uri).blocks.single()), byteArrayOf()),
                ),
                false,
                byteArrayOf(),
            )
        assertEquals(setOf(MEMBER_NPROFILE), markdownDocumentProfileReferenceBech32s(parsed))
        assertEquals(emptySet<String>(), markdownDocumentMentionBech32s(parsed))
        assertEquals("@Alice @Alice", markdownDocumentToPreviewText(parsed, mentionDisplayName = { "Alice" }))
    }

    /** Message Details shares bubble profile labels while keeping code and non-profile URIs literal. */
    @Test fun messageDetailsContentCardResolvesProfileReferencesAndPreservesCode() {
        val unknownNpub = "npub1" + "z".repeat(58)
        val note = MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NOTE, "note1" + "q".repeat(58))
        val parsed =
            MarkdownDocumentFfi(
                blocks =
                    listOf(
                        MarkdownBlockFfi.Paragraph(
                            listOf(
                                MarkdownInlineFfi.Text("Hi "),
                                MarkdownInlineFfi.NostrMention(
                                    MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, MEMBER_NPUB),
                                ),
                                MarkdownInlineFfi.Text(", "),
                                MarkdownInlineFfi.NostrUri(
                                    MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPROFILE, MEMBER_NPROFILE),
                                ),
                                MarkdownInlineFfi.Text(", "),
                                MarkdownInlineFfi.NostrUri(
                                    MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, unknownNpub),
                                ),
                                MarkdownInlineFfi.Text(" code "),
                                MarkdownInlineFfi.Code(MEMBER_NPUB),
                                MarkdownInlineFfi.Text(" ref "),
                                MarkdownInlineFfi.NostrUri(note),
                            ),
                        ),
                        MarkdownBlockFfi.CodeBlock(MarkdownCodeBlockKindFfi.FENCED, "", MEMBER_NPROFILE),
                    ),
                truncated = false,
                blankLinesBefore = byteArrayOf(),
            )
        val rendered =
            messageDetailsContentText(
                detailsRecord(plaintext = "raw @$MEMBER_NPUB", tokens = parsed),
                "Poll",
                ::detailsMentionName,
            )
        val expectedParagraph =
            "Hi @Alice, @🦫, @${shortenedBech32(unknownNpub)} code $MEMBER_NPUB ref ${shortenedBech32(note.bech32)}"
        assertEquals("$expectedParagraph\n\n$MEMBER_NPROFILE", rendered.text)
        assertTrue(rendered.getLinkAnnotations(0, rendered.length).isEmpty())
        assertEquals(
            TextDirection.Content,
            rendered
                .paragraphStyles
                .single()
                .item
                .textDirection,
        )
        val codeBlockStart = rendered.text.indexOf("\n\n") + 2
        assertTrue(
            rendered.spanStyles.any {
                it.start == codeBlockStart && it.end == rendered.length && it.item.fontFamily == FontFamily.Monospace
            },
        )
    }

    /** Message Details keeps polls, truncated plaintext, and long multi-block bodies intact. */
    @Test fun messageDetailsPreservesPollsTruncatedPlaintextAndLongMultilineBodies() {
        val parsed =
            document(
                MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, MEMBER_NPUB)),
            )
        val poll =
            messageDetailsContentText(
                record = detailsRecord(plaintext = "raw", tokens = parsed, kind = 1068uL),
                pollPreviewText = "Poll",
                mentionDisplayName = { error("Poll preview must not resolve mentions") },
            )
        assertEquals("Poll", poll.text)

        val truncated =
            messageDetailsContentText(
                record = detailsRecord(plaintext = "Full message body", tokens = parsed.copy(truncated = true)),
                pollPreviewText = "Poll",
                mentionDisplayName = ::detailsMentionName,
            )
        assertEquals("Full message body", truncated.text)

        val longChunk = "x".repeat(20_000)
        val longDocument =
            MarkdownDocumentFfi(
                blocks =
                    listOf(
                        MarkdownBlockFfi.Paragraph(
                            listOf(
                                MarkdownInlineFfi.Text("Line one"),
                                MarkdownInlineFfi.SoftBreak,
                                MarkdownInlineFfi.Text("Line two "),
                                MarkdownInlineFfi.NostrMention(
                                    MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, MEMBER_NPUB),
                                ),
                            ),
                        ),
                        MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(longChunk))),
                        MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("$longChunk-TAIL"))),
                    ),
                truncated = false,
                blankLinesBefore = byteArrayOf(),
            )
        val longRendered = messageDetailsContentText(detailsRecord("raw", longDocument), "Poll", ::detailsMentionName)
        assertTrue(longRendered.text.startsWith("Line one\nLine two @Alice\n\n"))
        assertTrue(longRendered.text.endsWith("-TAIL"))
    }

    /** Message Details falls back to full plaintext when sibling caps would elide content or project blank. */
    @Test fun messageDetailsPreservesTailPastSiblingCapsAndThematicBreakOnlyMessages() {
        val manyParagraphs =
            MarkdownDocumentFfi(
                blocks = (1..300).map { MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("Paragraph $it"))) },
                truncated = false,
                blankLinesBefore = byteArrayOf(),
            )
        val manyParagraphsPlaintext = (1..300).joinToString("\n\n") { "Paragraph $it" }
        val renderedParagraphs =
            messageDetailsContentText(
                record = detailsRecord(plaintext = manyParagraphsPlaintext, tokens = manyParagraphs),
                pollPreviewText = "Poll",
                mentionDisplayName = ::detailsMentionName,
            )
        assertTrue(renderedParagraphs.text.endsWith("Paragraph 300"))

        val manyLinesInlines =
            buildList {
                for (line in 1..300) {
                    if (line > 1) add(MarkdownInlineFfi.SoftBreak)
                    add(MarkdownInlineFfi.Text("Line $line"))
                }
            }
        val manyLinesDoc =
            MarkdownDocumentFfi(
                blocks = listOf(MarkdownBlockFfi.Paragraph(manyLinesInlines)),
                truncated = false,
                blankLinesBefore = byteArrayOf(),
            )
        val manyLinesPlaintext = (1..300).joinToString("\n") { "Line $it" }
        val renderedLines =
            messageDetailsContentText(
                record = detailsRecord(plaintext = manyLinesPlaintext, tokens = manyLinesDoc),
                pollPreviewText = "Poll",
                mentionDisplayName = ::detailsMentionName,
            )
        assertTrue(renderedLines.text.endsWith("Line 300"))

        val thematicOnly =
            MarkdownDocumentFfi(
                blocks = listOf(MarkdownBlockFfi.ThematicBreak),
                truncated = false,
                blankLinesBefore = byteArrayOf(),
            )
        val renderedThematic =
            messageDetailsContentText(
                record = detailsRecord(plaintext = "---", tokens = thematicOnly),
                pollPreviewText = "Poll",
                mentionDisplayName = ::detailsMentionName,
            )
        assertEquals("---", renderedThematic.text)
    }

    /** Every production MessageDetailsScreen host wires live mention display names. */
    @Test fun productionMessageDetailsHostsPassMentionDisplayName() {
        val conversationPath = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScreen.kt"
        val conversationOverlays = appModuleSource(conversationPath).functionBody("conversationOverlays")
        assertTrue(
            "ConversationScreen must pass mentionDisplayName to MessageDetailsScreen",
            conversationOverlays.contains("MessageDetailsScreen(") &&
                conversationOverlays.contains("mentionDisplayName = appState::mentionDisplayName"),
        )
        val overlaysPath = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageBubbleOverlays.kt"
        val bubbleInfoHost = appModuleSource(overlaysPath).functionBody("MessageBubbleInfoHost")
        assertTrue(
            "MessageBubbleOverlays must pass mentionDisplayName to MessageDetailsScreen",
            bubbleInfoHost.contains("MessageDetailsScreen(") &&
                bubbleInfoHost.contains("mentionDisplayName = appState::mentionDisplayName"),
        )
    }

    /** Shortcode mention names use identity-scoped inline IDs across bubbles, previews, details, and replies. */
    @Test fun shortcodeMentionsUseIdentityInlineIdsAcrossBubblesPreviewsDetailsAndReplies() {
        val doc =
            document(
                MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, MEMBER_NPUB)),
                MarkdownInlineFfi.Text(" "),
                MarkdownInlineFfi.NostrUri(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPROFILE, MEMBER_NPROFILE)),
                MarkdownInlineFfi.Text(" :remote:"),
            )
        val lookup: (String) -> String? = {
            when (it) {
                MEMBER_NPUB -> ":marmot:"
                MEMBER_NPROFILE -> ":remote:"
                else -> null
            }
        }
        val expectedIds = listOf(identityEmojiInlineId(":marmot:"), identityEmojiInlineId(":remote:"), ":remote:")

        val paragraphInlines = (doc.blocks.single() as MarkdownBlockFfi.Paragraph).inlines
        val bubble =
            markdownInlinesToAnnotatedString(paragraphInlines, codeStyle, SpanStyle(), mentionDisplayName = lookup)
        assertEquals(expectedIds, inlineIds(bubble))
        assertEquals(
            listOf(NOSTR_PROFILE_LINK_TAG_PREFIX + MEMBER_NPUB, NOSTR_PROFILE_LINK_TAG_PREFIX + MEMBER_NPROFILE),
            bubble.getLinkAnnotations(0, bubble.length).map { (it.item as LinkAnnotation.Clickable).tag },
        )

        val preview = markdownDocumentToPreviewAnnotatedString(doc, codeStyle, mentionDisplayName = lookup)
        assertEquals(expectedIds, inlineIds(preview))

        val focused = focusedMessagePreviewText("", doc, mentionDisplayName = lookup)
        assertEquals(expectedIds, inlineIds(focused))

        val details = messageDetailsContentText(detailsRecord("raw", doc), "Poll", lookup)
        assertEquals(expectedIds, inlineIds(details))

        val reply = replyFallbackPreviewAnnotatedText("@$MEMBER_NPUB nostr:$MEMBER_NPROFILE :remote:", null, lookup)
        assertEquals(expectedIds, inlineIds(reply))

        val mediaReply = replyFallbackPreviewAnnotatedText("raw", ":remote:.png", lookup)
        assertTrue(inlineIds(mediaReply).isEmpty())
        assertTrue(mediaReply.hasStringAnnotations(EmojiShortcodes.LITERAL_TAG, 0, mediaReply.length))

        val clipped = bubble.clipPreviewDroppingSplitInlineContent(5)
        assertTrue(inlineIds(clipped).isEmpty())

        val relayHintBody = "hi @$MEMBER_NPUB?relay=wss://relay.example, and nostr:$MEMBER_NPROFILE!"
        assertEquals(
            replyFallbackPreviewText(relayHintBody, lookup),
            replyFallbackPreviewAnnotatedText(relayHintBody, null, lookup).text,
        )
    }

    private fun inlineIds(text: androidx.compose.ui.text.AnnotatedString): List<String> =
        text.getStringAnnotations(EmojiShortcodes.inlineContentTag, 0, text.length).map { it.item }

    private fun detailsMentionName(bech32: String): String? =
        when (bech32) {
            MEMBER_NPUB -> "Alice"
            MEMBER_NPROFILE -> "🦫"
            else -> null
        }

    private fun detailsRecord(
        plaintext: String,
        tokens: MarkdownDocumentFfi,
        kind: ULong = 9uL,
    ) = AppMessageRecordFfi(
        invalidated = false,
        messageIdHex = "aa".repeat(32),
        direction = "received",
        groupIdHex = "bb".repeat(32),
        sender = "cc".repeat(32),
        plaintext = plaintext,
        contentTokens = tokens,
        kind = kind,
        tags = emptyList(),
        sourceEpoch = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        recordedAt = 1_800_000_000uL,
        receivedAt = 1_800_000_000uL,
        sticker = null,
    )

    /** Uses the existing published MDK identity vectors; AST construction is not native parsing evidence. */
    private fun profiles(): List<MarkdownInlineFfi> =
        listOf(
            MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, MEMBER_NPUB),
            MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPROFILE, MEMBER_NPROFILE),
        ).flatMap { listOf(MarkdownInlineFfi.NostrMention(it), MarkdownInlineFfi.NostrUri(it)) }

    /** Returns the canonical entity carried by a typed profile fixture. */
    private fun entity(inline: MarkdownInlineFfi): MarkdownNostrEntityFfi =
        when (inline) {
            is MarkdownInlineFfi.NostrMention -> inline.entity
            is MarkdownInlineFfi.NostrUri -> inline.entity
            else -> error("Expected native profile node")
        }

    /** Real resolver aligns bubble, chat-row preview, canonical tap target, and active read-aloud speech snapshot. */
    @Test fun privateNicknameMentionMatchesAcrossBubblePreviewAndReadAloudSnapshot() =
        runTest {
            val appState = realMentionAppState("primary", "secondary")
            appState.warmNostrEntityAccountIdsBlocking(listOf(MEMBER_NPUB, MEMBER_NPROFILE))
            try {
                for (inline in profiles()) {
                    val entity = entity(inline)
                    val doc = document(inline, MarkdownInlineFfi.Text(" check this"))
                    val inlines = (doc.blocks.single() as MarkdownBlockFfi.Paragraph).inlines
                    val fallback = "@" + shortenedBech32(entity.bech32) + " check this"
                    assertEquals(fallback, renderBubble(inlines, appState::mentionDisplayName).text)
                    assertEquals(fallback, renderPreview(doc, appState, "primary"))

                    appState.setContactNickname(MEMBER_HEX, "Build agent")
                    val bubble = renderBubble(inlines, appState::mentionDisplayName)
                    assertEquals("@Build agent check this", bubble.text)
                    assertEquals("@Build agent check this", renderPreview(doc, appState, "primary"))
                    assertEquals(fallback, renderPreview(doc, appState, "secondary"))
                    assertEquals(
                        NOSTR_PROFILE_LINK_TAG_PREFIX + entity.bech32,
                        (bubble.getLinkAnnotations(0, bubble.length).single().item as LinkAnnotation.Clickable).tag,
                    )

                    val entry =
                        checkNotNull(
                            projectTtsSpeakableEntry(
                                message = detailsRecord("@${entity.bech32} check this", doc),
                                editedText = null,
                                senderDisplayName = "Me",
                                parseMarkdown = { doc },
                                mentionDisplayName = appState::mentionSpeechName,
                            ),
                        )
                    assertEquals("@Build agent check this.", entry.text)
                    appState.setContactNickname(MEMBER_HEX, "Renamed bot")
                    assertEquals(
                        "@Build agent check this",
                        renderBubble(inlines, checkNotNull(entry.mentionPresentation)::displayName).text,
                    )
                    appState.setContactNickname(MEMBER_HEX, "")
                }
            } finally {
                appState.setContactNickname(MEMBER_HEX, "")
            }
        }

    private fun realMentionAppState(
        primaryRef: String,
        otherRef: String,
    ): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { bech32 ->
                MEMBER_HEX.takeIf { bech32 == MEMBER_NPUB || bech32 == MEMBER_NPROFILE }
            },
            accounts = listOf(stateBAccount(primaryRef, "11".repeat(32)), stateBAccount(otherRef, "44".repeat(32))),
            activeAccountRef = primaryRef,
            profileReader = { null },
            profileDisplayNameReader = { null },
        )
    }

    private fun renderBubble(
        inlines: List<MarkdownInlineFfi>,
        lookup: (String) -> String?,
    ) = markdownInlinesToAnnotatedString(inlines, codeStyle, SpanStyle(), mentionDisplayName = lookup)

    private fun renderPreview(
        doc: MarkdownDocumentFfi,
        appState: WhiteNoiseAppState,
        accountRef: String,
    ): String =
        markdownDocumentToPreviewAnnotatedString(
            doc,
            codeStyle,
            mentionDisplayName = { appState.mentionDisplayNameFor(accountRef, it) },
        ).text

    /** Wraps fixture inlines without rewriting or parsing their authored identities. */
    private fun document(vararg inlines: MarkdownInlineFfi): MarkdownDocumentFfi =
        MarkdownDocumentFfi(listOf(MarkdownBlockFfi.Paragraph(inlines.toList())), false, byteArrayOf())
}
