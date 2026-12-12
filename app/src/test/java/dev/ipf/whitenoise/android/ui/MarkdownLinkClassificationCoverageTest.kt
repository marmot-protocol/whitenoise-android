package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MDK's `LinkDestinationKind` is context only: it blocks nothing, so the app enforces it. Every production file that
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

    @Test fun theRendererGatesEveryTapTargetOnTheClassification() {
        val renderer = appModuleSource("$MAIN/$RENDERER")
        listOf(
            "classifiedOpenableMarkdownLink(normalizedDest, classification)",
            "classifiedInAppMarkdownLink(normalizedDest, classification)",
            "appendMarkdownLink(inline.dest, inline.children, inline.classification,",
            "appendMarkdownLink(inline.dest, inline.alt, inline.classification,",
            "classifiedInAppMarkdownLink(destination, inline.classification)",
            "classifiedOpenableMarkdownLink(destination, inline.classification)",
        ).forEach { call -> assertTrue("$RENDERER must call $call", call in renderer) }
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
        val root = appModuleFile(MAIN)
        return root
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.relativeTo(root).invariantSeparatorsPath to it.readText() }
            .toList()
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
                "media/MediaInventory.kt",
            )

        val NOT_ACTIONABLE =
            mapOf(
                "ui/MarkdownMentions.kt" to "collects references from link labels",
                "ui/MarkdownTimestamps.kt" to "collects timestamps from link labels",
                "ui/MarkdownPreviewInlines.kt" to "plain-text chat-list and reply previews",
                "ui/MarkdownSpeakableText.kt" to "text-to-speech wording",
                "ui/conversation/messages/MessageDetailsContentText.kt" to
                    "checks sibling-window elision on child labels",
                "ui/conversation/nostr/NostrEventReaderBlocks.kt" to "splits inlines for layout, keeping each label",
                "core/NostrEventReferenceRepeats.kt" to "hides prose a card already represents",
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
