package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ConversationMessageReferencesFfi
import dev.ipf.marmotkit.ConversationReactionFfi
import dev.ipf.marmotkit.ConversationReactionsFfi
import dev.ipf.whitenoise.android.core.ReactionTally
import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationWindowReactionsTest {
    private val reactions =
        ConversationReactionsFfi(
            5uL,
            2uL,
            listOf(
                ConversationReactionFfi("👍", 3uL, listOf("a", "b"), false, null),
                ConversationReactionFfi("❤️", 2uL, listOf("me", "c"), true, null),
            ),
            0uL,
        )

    @Test
    fun missingKindNeedsACompleteSummary() {
        val empty = ConversationReactionsFfi(0uL, 0uL, emptyList(), 0uL)
        assertEquals(false, empty.viewerReactedTo("👍"))
        assertEquals(null, empty.copy(omittedKinds = 1uL).viewerReactedTo("👍"))
    }

    @Test
    fun talliesUseCompleteCountsAndViewerFlag() =
        assertEquals(
            listOf(ReactionTally("👍", 3, mine = false), ReactionTally("❤️", 2, mine = true)),
            windowReactionTallies(reactions, emptyList()),
        )

    @Test
    fun optimisticChangesAdjustTallies() {
        val changed =
            windowReactionTallies(
                reactions,
                listOf(
                    OptimisticReactionChange("m", "👍", add = true),
                    OptimisticReactionChange("m", "❤️", add = false),
                ),
            )
        assertEquals(listOf(ReactionTally("👍", 4, mine = true), ReactionTally("❤️", 1, mine = false)), changed)
    }

    @Test
    fun optimisticEdgeCases() {
        val fire = ConversationReactionFfi("🔥", 1uL, listOf("me"), true, null)
        val single = ConversationReactionsFfi(1uL, 1uL, listOf(fire), 0uL)
        val removed = windowReactionTallies(single, listOf(OptimisticReactionChange("m", "🔥", add = false)))
        val added = windowReactionTallies(single, listOf(OptimisticReactionChange("m", "🔥", add = true)))
        assertEquals(emptyList<ReactionTally>(), removed)
        assertEquals(listOf(ReactionTally("🔥", 1, mine = true)), added)
    }

    @Test
    fun participantsFollowPreviewAndOptimisticChanges() {
        val changes = listOf(OptimisticReactionChange("m", "❤️", add = false))
        val participants = windowReactionParticipants(reactions, "me", changes)
        assertEquals(listOf("a" to "👍", "b" to "👍", "c" to "❤️"), participants.map { it.sender to it.emoji })
    }

    @Test
    fun windowTalliesMergeWithSenderTallies() {
        val references = mapOf("m" to referencesFor(reactions))
        val senders = mapOf("optimistic" to mapOf("👍" to setOf("me")), "m" to mapOf("👍" to setOf("ignored")))
        val merged = reactionTalliesForWindow(senders, references, emptyList(), "me")
        assertEquals(3, merged.getValue("m").first { it.emoji == "👍" }.count)
        assertEquals(listOf(ReactionTally("👍", 1, mine = true)), merged.getValue("optimistic"))
    }

    @Test
    fun changesStayWithTheirTarget() {
        val references = mapOf("first" to referencesFor(reactions), "second" to referencesFor(reactions))
        val merged =
            reactionTalliesForWindow(
                emptyMap(),
                references,
                listOf(
                    OptimisticReactionChange("first", "👍", add = true),
                    OptimisticReactionChange("second", "❤️", add = false),
                    OptimisticReactionChange("outside", "🔥", add = true),
                ),
                "me",
            )
        assertEquals(4, merged.getValue("first").first { it.emoji == "👍" }.count)
        assertEquals(2, merged.getValue("first").first { it.emoji == "❤️" }.count)
        assertEquals(3, merged.getValue("second").first { it.emoji == "👍" }.count)
        assertEquals(1, merged.getValue("second").first { it.emoji == "❤️" }.count)
        assertEquals(setOf("first", "second"), merged.keys)
    }

    private fun party(
        reactionMessageIdHex: String?,
        count: ULong = 1uL,
        viewerReacted: Boolean = false,
    ) = ConversationReactionsFfi(
        count,
        1uL,
        listOf(ConversationReactionFfi(":party:", count, listOf("a"), viewerReacted, reactionMessageIdHex)),
        0uL,
    )

    @Test
    fun talliesCarryTheReactionEventThatDefinesArtwork() =
        assertEquals(
            listOf(ReactionTally(":party:", 1, mine = false, reactionMessageIdHex = "r1")),
            windowReactionTallies(party("r1"), emptyList()),
        )

    @Test
    fun reactionUpdateMovesTheArtworkEventAndRemovalDropsTheChip() {
        assertEquals("r1", windowReactionTallies(party("r1", count = 2uL), emptyList()).single().reactionMessageIdHex)
        assertEquals("r2", windowReactionTallies(party("r2"), emptyList()).single().reactionMessageIdHex)
        val empty = ConversationReactionsFfi(0uL, 0uL, emptyList(), 0uL)
        assertEquals(emptyList<ReactionTally>(), windowReactionTallies(empty, emptyList()))
    }

    @Test
    fun optimisticChangesKeepTheArtworkEvent() {
        val added = windowReactionTallies(party("r1"), listOf(OptimisticReactionChange("m", ":party:", add = true)))
        assertEquals(ReactionTally(":party:", 2, mine = true, reactionMessageIdHex = "r1"), added.single())
        val removeChange = listOf(OptimisticReactionChange("m", ":party:", add = false))
        val removed = windowReactionTallies(party("r1", 2uL, true), removeChange)
        assertEquals("r1", removed.single().reactionMessageIdHex)
    }

    private fun referencesFor(reactions: ConversationReactionsFfi) =
        dev.ipf.marmotkit.ConversationMessageReferencesFfi(
            messageIdHex = "m",
            sender = null,
            replyAuthor = null,
            mentions = emptyList(),
            mentionsTruncated = false,
            mentionsViewer = false,
            replyMentions = emptyList(),
            replyMentionsTruncated = false,
            system = null,
            reactions = reactions,
        )
}
