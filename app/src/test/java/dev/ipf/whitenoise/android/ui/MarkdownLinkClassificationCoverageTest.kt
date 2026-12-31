package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.mainKotlinFiles
import dev.ipf.whitenoise.android.mainSourceFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Android allowlist and the MDK verdict must agree on the destination of every tap. Every production file that
 * reads an MDK link, image or autolink has a recorded decision. A file that turns the destination into a tap or a
 * fetch reads it only through the classification-aware helpers in `MarkdownLinkPolicy.kt` and
 * `core/MarkdownWebDestination.kt`. A file that only reads labels or shows text never reaches an opener or a fetch.
 */
class MarkdownLinkClassificationCoverageTest {
    @Test fun everyReaderOfAnMdkLinkHasARecordedDecision() {
        val readers =
            mainSources()
                .filter { (_, text) -> LINK_INLINE_BRANCH.containsMatchIn(text) }
                .map { (path, _) -> path }
                .toSortedSet()
        assertEquals(
            "Record whether each new reader of an MDK link destination is gated or never actionable",
            (GATED + NOT_ACTIONABLE.keys + HELPER).toSortedSet(),
            readers,
        )
    }

    @Test fun gatedReadersOnlyReachDestinationsThroughTheClassifiedHelpers() {
        (GATED - RENDERER).forEach { path ->
            val text = appModuleSource("$MAIN/$path")
            assertTrue("$path must read destinations through webDestinationOrNull", "webDestinationOrNull()" in text)
            assertFalse("$path must not read an MDK destination directly", RAW_DESTINATION.containsMatchIn(text))
        }
    }

    /** Only an image can fall back to its source. All other tap targets use the MDK verdict URL. */
    @Test fun theRendererGatesEveryTapTargetOnTheClassification() {
        val renderer = appModuleSource("$MAIN/$RENDERER").replace(Regex("""\s+"""), "")
        val policy = appModuleSource("$MAIN/ui/MarkdownLinkVerdict.kt")
        listOf(
            "appendMarkdownLink(inline.dest,inline.children,inline.classification,ctx,depth+1,inline.verdict,",
            "appendMarkdownLink(inline.dest,inline.alt,inline.classification,",
            "verdict.inAppTarget(inline.classification)",
            "verdict.externalTarget(inline.classification)",
        ).forEach { call -> assertTrue("$RENDERER must call $call", call in renderer) }
        listOf(
            "classifiedOpenableMarkdownLink(it.url, classification)",
            "classifiedInAppMarkdownLink(it.url, classification)",
            "classifiedOpenableMarkdownLink(source, classification)",
            "classifiedInAppMarkdownLink(source, classification)",
        ).forEach { call -> assertTrue("Verdict handling must call $call", call in policy) }
    }

    @Test fun noProductionFileBypassesTheClassificationWithTheRawAllowlist() {
        mainSources()
            .filter { (path, _) -> path != POLICY }
            .forEach { (path, text) ->
                assertFalse("$path passes an MDK destination to the raw allowlist", RAW_ALLOWLIST.containsMatchIn(text))
            }
    }

    @Test fun notActionableReadersNeverReachAnOpenerOrAFetch() {
        NOT_ACTIONABLE.forEach { (path, reason) ->
            val text = appModuleSource("$MAIN/$path")
            assertFalse("$path ($reason) reaches an opener or fetch", ACTIONABLE.containsMatchIn(text))
        }
    }

    private fun mainSources(): List<Pair<String, String>> {
        val root = mainSourceFile()
        return mainKotlinFiles().map { it.relativeTo(root).invariantSeparatorsPath to it.readText() }
    }

    private companion object {
        const val MAIN = "src/main/java/dev/ipf/whitenoise/android"
        const val RENDERER = "ui/MarkdownRenderer.kt"
        const val POLICY = "ui/MarkdownLinkPolicy.kt"
        const val HELPER = "core/MarkdownWebDestination.kt"

        val GATED =
            setOf(
                RENDERER,
                "ui/conversation/messages/PublicJpegMessagePreviews.kt",
                "ui/conversation/nostr/NostrEventBodyImages.kt",
                "core/NostrEventReferenceOccurrence.kt",
                "core/DiscoverableWebLinks.kt",
            )

        val NOT_ACTIONABLE =
            mapOf(
                "ui/MarkdownMentions.kt" to "collects references from link labels",
                "ui/MarkdownChatLinkHelpers.kt" to "collects in-app chat-link group ids for display naming",
                "ui/MarkdownTimestamps.kt" to "collects timestamps from link labels",
                "ui/MarkdownPreviewInlines.kt" to "plain-text chat-list and reply previews",
                "ui/MarkdownInlineMedia.kt" to "lays out labels and preclassified image slots",
                "ui/MarkdownSpeakableText.kt" to "text-to-speech wording",
                "ui/conversation/messages/MessageDetailsContentText.kt" to
                    "checks sibling-window elision on child labels",
                "ui/conversation/nostr/NostrEventReaderBlocks.kt" to "splits inlines for layout, keeping each label",
                "ui/conversation/nostr/NostrReaderFormattingBounds.kt" to "checks inline label and child limits",
                "core/NostrEventReferenceRepeats.kt" to "hides prose a card already represents",
                "core/NostrEventReferenceTokens.kt" to "collects candidate event-reference tokens for off-main warming",
            )

        val LINK_INLINE_BRANCH = Regex("""\bis\s+MarkdownInlineFfi\.(?:Link|Image|Autolink)\b""")
        val RAW_DESTINATION = Regex("""\binline\.(?:dest|url)\b""")
        val RAW_ALLOWLIST =
            Regex("""\b(?:parsedOpenableMarkdownLink|inAppMarkdownLink|isOpenableMarkdownLink)\(\s*inline\.""")
        val ACTIONABLE =
            Regex(
                """\b(?:openMarkdownLink|parsedOpenableMarkdownLink|inAppMarkdownLink)\(""" +
                    """|\b(?:openUri|downloadProfileImage)\(|LinkAnnotation\.(?:Url|Clickable)\(|ACTION_VIEW""",
            )
    }
}
