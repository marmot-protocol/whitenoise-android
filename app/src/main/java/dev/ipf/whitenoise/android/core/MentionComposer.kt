package dev.ipf.whitenoise.android.core

import java.util.Locale

/**
 * Pure, JVM-testable logic for the group composer's `@`-mention picker
 * (issue #414). All Compose/Android wiring lives in the UI layer; everything
 * here operates on plain strings and selection offsets so it can be exercised
 * by unit tests without an emulator.
 *
 * Design contract:
 * - The composer's text state is plain text. A "chip" is just the literal
 *   `@npub1…` run the engine's markdown parser already recognizes as a
 *   `NostrMention`; there is no hidden span. The chip's *single-unit* feel
 *   (cursor can't land inside it, backspace deletes the whole token) is
 *   recreated here by reasoning about those literal runs.
 * - The picker is triggered by an `@` whose query extends to the caret. The
 *   query is the run of non-whitespace, non-`@` characters immediately after
 *   the most recent `@` that the caret sits within or just past.
 */
object MentionComposer {
    /**
     * A member the composer can mention. Built by the UI from the group's
     * member roster (`memberIdHex` → [npub] via the FFI, [displayName] via the
     * profile cache, [nip05] from published profile metadata, [avatarUrl] via
     * the profile cache). Kept free of any FFI/Compose type so the filter is
     * unit-testable.
     */
    data class Candidate(
        val accountIdHex: String,
        val npub: String,
        val displayName: String,
        val nip05: String? = null,
        val avatarUrl: String? = null,
        /** False for a generated display label; only authored names receive a name tier. */
        val displayNameIsRealName: Boolean = true,
    )

    /**
     * An in-progress `@`-mention query located in the composer text.
     *
     * [start] is the index of the `@` trigger; [query] is the text between the
     * `@` and the caret (may be empty right after typing `@`). Replacing
     * `text.substring(start, caret)` with the canonical `@npub1…` literal is
     * what [insertMention] does.
     */
    data class ActiveQuery(
        val start: Int,
        val query: String,
    )

    /**
     * The active `@`-query at [caret] in [text], or null when the caret is not
     * inside a fresh mention query.
     *
     * Rules:
     * - Scan left from the caret for the nearest `@`. If a whitespace is hit
     *   first, there's no open query.
     * - The `@` must be at the start of the text or preceded by whitespace, so
     *   an `@` inside `foo@bar` (e.g. an email) does not open the picker.
     * - The run between `@` and the caret must not already be a completed chip
     *   (`@npub1…`): once a chip is inserted, re-entering it must not reopen the
     *   picker.
     * - Only a collapsed caret (no selection) opens the picker.
     */
    fun activeMentionQuery(
        text: String,
        caret: Int,
    ): ActiveQuery? {
        if (caret < 0 || caret > text.length) return null
        // Without an `@` there is nothing to walk to, however long an unbroken draft is (#6461).
        if (text.lastIndexOf('@', caret - 1) < 0) return null
        // Walk left from the caret to find the trigger `@`.
        var i = caret - 1
        while (i >= 0) {
            val c = text[i]
            if (c == '@') break
            // A space or newline before we hit an `@` means no open query.
            if (c.isWhitespace()) return null
            i--
        }
        if (i < 0 || text[i] != '@') return null
        // The `@` must begin a word: start-of-text or preceded by whitespace.
        if (i > 0 && !text[i - 1].isWhitespace()) return null
        // Don't reopen the picker when the caret is inside or at the right edge
        // of an already-inserted `@npub1…` chip.
        val chipEnd = mentionChipEndAt(text, i)
        if (chipEnd > 0 && caret <= chipEnd) return null
        return ActiveQuery(start = i, query = text.substring(i + 1, caret))
    }

    /**
     * Filter [candidates] by [query] (the text typed after `@`, without the
     * `@`). Matches, ignoring case and, in names, accents:
     * - display name contains the query, OR
     * - the NIP-05 local part (before `@`) starts with the query, OR
     * - the npub starts with `npub1` + query (so typing the bech32 body filters).
     *
     * Matches are ranked by [PeoplePickerRanking]: exact name, then name or
     * username prefix, then name substring, then key-only rows (including a key
     * shown as the fallback label), so typing `n` cannot bury a name under every
     * `npub1…` row (#4480). An empty query returns all candidates (the picker
     * opens listing everyone the moment `@` is typed). The UI feeds candidates
     * most-recently-active first, and rows keep that order within a tier.
     */
    fun filter(
        query: String,
        candidates: List<Candidate>,
    ): List<Candidate> {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return candidates
        val nameNeedle = nameSearchNeedle(query).lowercase(Locale.ROOT)
        return PeoplePickerRanking.ranked(candidates) { matchTier(it, q, nameNeedle) }
    }

    /**
     * Authored names outrank generated labels; unmatched [candidate] rows return null. Names and usernames are compared
     * with [nameNeedle], both without accents, and keys with [loweredQuery].
     */
    private fun matchTier(
        candidate: Candidate,
        loweredQuery: String,
        nameNeedle: String,
    ): PeoplePickerRanking.Tier? {
        val name = candidate.displayName.lowercase(Locale.ROOT)
        val nameIsKey = PeoplePickerRanking.isKeyLabel(name, candidate.npub, candidate.accountIdHex)
        val plainName = withoutAccents(candidate.displayName).lowercase(Locale.ROOT)
        val nip05Local =
            candidate.nip05
                ?.substringBefore('@')
                ?.let(::withoutAccents)
                ?.lowercase(Locale.ROOT)
        val generatedMatch = !candidate.displayNameIsRealName && !nameIsKey && plainName.contains(nameNeedle)
        val npub = candidate.npub.lowercase(Locale.ROOT)
        val keyMatches =
            (nameIsKey && name.contains(loweredQuery)) ||
                npub.startsWith(loweredQuery) ||
                // Also allow matching the npub body (what the user types after `npub1`).
                (npub.startsWith("npub1") && npub.substring(5).startsWith(loweredQuery))
        return PeoplePickerRanking.nameTier(
            needle = nameNeedle,
            names = if (candidate.displayNameIsRealName && !nameIsKey) listOf(plainName) else emptyList(),
            usernames = listOfNotNull(nip05Local),
            matchUsernameSubstrings = false,
        ) ?: PeoplePickerRanking.Tier.OtherMatch.takeIf { generatedMatch }
            ?: PeoplePickerRanking.Tier.KeyOnly.takeIf { keyMatches }
    }

    /**
     * Result of inserting a mention chip: the rewritten [text] and the new
     * collapsed-caret [selection] offset (always just past the trailing space).
     */
    data class Insertion(
        val text: String,
        val selection: Int,
    )

    /**
     * Replace the active `@`-query at [active] with the canonical
     * `@<npub> ` literal and place the caret just past the appended space, so
     * the user can keep typing. A single trailing space separates the chip from
     * following text (and from a following chip), matching how every chat
     * composer behaves and giving the markdown parser a clean token boundary.
     *
     * If the character right after the query is already whitespace, no extra
     * space is added (avoid double spaces when mentioning mid-sentence).
     */
    fun insertMention(
        text: String,
        active: ActiveQuery,
        candidate: Candidate,
    ): Insertion {
        val start = text.codePointBoundaryAtOrAfter(active.start)
        val rawReplaceEnd =
            (active.start.toLong() + 1L + active.query.length)
                .coerceIn(start.toLong(), text.length.toLong())
                .toInt()
        val replaceEnd = text.codePointBoundaryAtOrAfter(rawReplaceEnd)
        val before = text.substring(0, start)
        val after = text.substring(replaceEnd)
        val needsSpace = after.firstOrNull()?.isWhitespace() != true
        val chip = "@${candidate.npub}"
        val inserted = chip + if (needsSpace) " " else ""
        val newText = before + inserted + after
        return Insertion(text = newText, selection = before.length + inserted.length)
    }

    /**
     * Whole-chip backspace.
     *
     * Compose reports the post-edit state; we compare the user's [oldText] /
     * [oldCaret] against the proposed [newText] / [newCaret]. When the edit is
     * exactly the single-character deletion the IME performs on Backspace AND
     * that deletion lands at a chip boundary, return the [Insertion] that
     * instead removes the whole chip in one keypress. Two boundary positions
     * count as "at the chip":
     *
     *  1. The caret is at the chip's right edge (`…@npub1…▮`) — the deleted
     *     char is the chip's last char. Widen the deletion to the whole chip.
     *  2. The caret is just past the single trailing space [insertMention]
     *     appends (`…@npub1… ▮`) — the deleted char is that space. This is the
     *     caret position immediately after inserting a chip, so the *first*
     *     Backspace must still feel atomic: remove the chip AND its trailing
     *     space together rather than leaving a bare `@npub1…` behind that would
     *     then need a second keypress.
     *
     * Returns null when the edit isn't one of those chip-boundary backspaces,
     * so the caller applies the IME edit verbatim.
     *
     * This makes the chip feel atomic on delete without storing a hidden span:
     * the literal `@npub1…` run is the chip, and we just widen the deletion to
     * cover all of it (plus the trailing space when that's what was hit).
     */
    fun wholeChipBackspace(
        oldText: String,
        oldCaret: Int,
        newText: String,
        newCaret: Int,
    ): Insertion? {
        // Only handle a collapsed-caret single-char deletion (classic Backspace):
        // exactly one character removed, caret moved back by one.
        if (newText.length != oldText.length - 1 || oldCaret != newCaret + 1) return null
        if (newCaret < 0 || newCaret > newText.length) return null
        // Check chip boundaries first in O(chip length) so plain-text backspaces skip full-string checks.
        val directChip = mentionChipEndingAt(oldText, oldCaret)
        val spaceChip =
            if (directChip == null && oldCaret >= 1 && oldText[oldCaret - 1] == ' ') {
                mentionChipEndingAt(oldText, oldCaret - 1)
            } else {
                null
            }
        val chip = directChip ?: spaceChip ?: return null
        if (!oldText.regionMatches(0, newText, 0, newCaret)) return null
        if (!oldText.regionMatches(oldCaret, newText, newCaret, oldText.length - oldCaret)) return null
        val removeEnd = if (directChip != null) chip.last + 1 else oldCaret
        val before = oldText.substring(0, chip.first)
        val after = oldText.substring(removeEnd)
        return Insertion(text = before + after, selection = before.length)
    }

    /**
     * Repair a deletion that would leave a mention chip in a partial state
     * (issue #607).
     *
     * [wholeChipBackspace] only intercepts the *single-char* backspace at a
     * chip's right edge. But IME swipe-to-delete (hold-backspace-and-swipe on
     * Gboard, SwiftKey, and others) fires per-character or multi-character
     * delete events that can land *inside* an `@npub1…` token, chopping it into
     * a truncated `@npub1abc…` run. A truncated run still matches the greedy
     * chip regex, so it keeps being treated as a chip — but at a different
     * length than the canonical token, which corrupts the underlying npub
     * reference and drives the composer's [VisualTransformation]/offset mapping
     * into an inconsistent state that crashes the field.
     *
     * This function makes that partial state impossible. Given the user's
     * [oldText] and the proposed post-edit [newText], when the edit is a
     * contiguous deletion whose removed range *partially* overlaps one or more
     * chips (intersects a chip's interior without removing the whole chip), it
     * widens the deletion to also remove every partially-hit chip in full,
     * returning the repaired [Insertion]. A chip that the edit already removes
     * entirely, or doesn't touch at all, is left as-is.
     *
     * Returns null when the edit is not a contiguous deletion, or when no chip
     * is partially deleted (the caller then applies the IME edit verbatim).
     * [includeAdjacentOwnedSeparator] additionally treats a delete beginning
     * at a chip's trailing separator as touching that chip. Callers must only
     * enable it for collapsed-caret IME edits: a ranged selection beginning at
     * the same separator is ordinary prose deletion and must preserve the chip.
     *
     * Unlike [wholeChipBackspace] this handles deletions of any length (and a
     * selected-text-replaced-by-delete), because swipe-delete is not a clean
     * one-char backspace. The deleted range is derived from the old/new text
     * diff rather than the IME-reported caret, which is transient and sometimes
     * inconsistent mid-swipe.
     */
    fun repairChipDeletion(
        oldText: String,
        newText: String,
        includeAdjacentOwnedSeparator: Boolean = false,
    ): Insertion? {
        if (newText.length >= oldText.length) return null
        val chips = mentionChipRanges(oldText)
        if (chips.isEmpty()) return null
        // Identify the contiguous deleted range in oldText by matching the
        // common prefix and suffix of old/new.
        var prefix = 0
        val maxPrefix = newText.length
        while (prefix < maxPrefix && oldText[prefix] == newText[prefix]) prefix++
        var suffix = 0
        val maxSuffix = newText.length - prefix
        while (suffix < maxSuffix &&
            oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]
        ) {
            suffix++
        }
        // Pure contiguous deletion: prefix + suffix accounts for every remaining char in newText.
        if (prefix + suffix != newText.length) return null
        val delStart = prefix
        val delEnd = oldText.length - suffix
        if (delStart >= delEnd) return null

        var widenedStart = delStart
        var widenedEnd = delEnd
        var touchedPartial = false
        for (chip in chips) {
            val chipStart = chip.first
            val chipEnd = chip.last + 1 // exclusive
            if (delEnd <= chipStart || delStart >= chipEnd) continue
            if (delStart <= chipStart && delEnd >= chipEnd) continue
            touchedPartial = true
            if (chipStart < widenedStart) widenedStart = chipStart
            if (chipEnd > widenedEnd) widenedEnd = chipEnd
        }
        if (includeAdjacentOwnedSeparator) {
            for (chip in chips) {
                val chipEnd = chip.last + 1
                val removesOwnedSeparatorAndText =
                    delStart == chipEnd &&
                        delEnd > delStart + 1 &&
                        oldText.getOrNull(delStart) == ' ' &&
                        hasNonWhitespaceInRange(oldText, delStart + 1, delEnd)
                if (removesOwnedSeparatorAndText) {
                    touchedPartial = true
                    if (chip.first < widenedStart) widenedStart = chip.first
                }
            }
        }
        if (!touchedPartial) return null

        val before = oldText.substring(0, widenedStart)
        val after = oldText.substring(widenedEnd)
        return Insertion(text = before + after, selection = before.length)
    }

    private fun hasNonWhitespaceInRange(
        text: String,
        start: Int,
        endExclusive: Int,
    ): Boolean {
        for (i in start until endExclusive) {
            if (!text[i].isWhitespace()) return true
        }
        return false
    }

    /**
     * Clamp a (possibly ranged) selection so neither endpoint rests *inside* a
     * mention chip. A chip is atomic: the caret may sit at its left or right
     * edge but never between its characters, and a selection edge inside a chip
     * snaps to the nearer chip edge. This is applied by the UI to every
     * post-edit selection so taps, long-presses, and arrow keys can't land the
     * caret in the middle of an `@npub1…` token (which would let normal edits
     * corrupt it or reopen the picker mid-token).
     *
     * Returns the clamped [start, end] pair (same order as given; a collapsed
     * caret stays collapsed). Endpoints already at an edge or in plain text are
     * returned unchanged.
     */
    data class Selection(
        val start: Int,
        val end: Int,
    )

    fun clampSelectionOutOfChips(
        text: String,
        start: Int,
        end: Int,
    ): Selection {
        val ranges = mentionChipRanges(text)
        if (ranges.isEmpty()) return Selection(start, end)
        return Selection(
            start = clampOffsetOutOfChips(start, ranges),
            end = clampOffsetOutOfChips(end, ranges),
        )
    }

    /**
     * Push a single caret [offset] out of any chip it lands strictly inside,
     * snapping to whichever chip edge is closer (ties go to the right edge so a
     * forward tap/drag settles past the chip). Offsets at an edge — `chip.first`
     * or `chip.last + 1` — are already valid and returned as-is.
     */
    private fun clampOffsetOutOfChips(
        offset: Int,
        ranges: List<IntRange>,
    ): Int {
        for (r in ranges) {
            val leftEdge = r.first
            val rightEdge = r.last + 1
            if (offset > leftEdge && offset < rightEdge) {
                val distToLeft = offset - leftEdge
                val distToRight = rightEdge - offset
                return if (distToLeft < distToRight) leftEdge else rightEdge
            }
        }
        return offset
    }

    /**
     * Ranges of every mention chip (`@npub1…` at a word boundary) in [text].
     * The UI uses this to paint the chip background tint in the composer so a
     * mention reads as a single styled token while editing.
     */
    fun chipRanges(text: String): List<IntRange> = mentionChipRanges(text)

    data class ChipVisualRange(
        val original: IntRange,
        val transformed: IntRange,
    )

    data class ChipVisualText(
        val text: String,
        val ranges: List<ChipVisualRange>,
        val originalLength: Int,
    ) {
        /** Map a cursor/selection offset in the stored `@npub…` text to the visible label text. */
        fun originalToTransformed(offset: Int): Int =
            mapOffset(
                offset,
                originalLength,
                text.length,
                ChipVisualRange::original,
                ChipVisualRange::transformed,
            )

        /** Map a cursor/selection offset in the visible label text back to the stored `@npub…` text. */
        fun transformedToOriginal(offset: Int): Int =
            mapOffset(
                offset,
                text.length,
                originalLength,
                ChipVisualRange::transformed,
                ChipVisualRange::original,
            )

        /** Maps [offset] across chip ranges, snapping an offset inside a chip to its nearer edge. */
        private inline fun mapOffset(
            offset: Int,
            sourceLength: Int,
            targetLength: Int,
            sourceRange: (ChipVisualRange) -> IntRange,
            targetRange: (ChipVisualRange) -> IntRange,
        ): Int {
            val normalized = offset.coerceIn(0, sourceLength)
            var delta = 0
            for (range in ranges) {
                val src = sourceRange(range)
                val dst = targetRange(range)
                val srcEnd = src.last + 1
                val dstEnd = dst.last + 1
                if (normalized <= src.first) break
                if (normalized < srcEnd) {
                    return if (normalized - src.first < srcEnd - normalized) dst.first else dstEnd
                }
                delta += (dstEnd - dst.first) - (srcEnd - src.first)
            }
            return (normalized + delta).coerceIn(0, targetLength)
        }
    }

    /**
     * Build the composer's visible text for mention chips without changing the
     * stored text. The backing string remains canonical `@npub…`; only the
     * visual layer swaps each chip for its resolved display label, or a short
     * `@npub…` fallback while profile data is still unresolved. The label may
     * be shorter or longer than the stored chip.
     */
    fun visualText(
        text: String,
        candidates: List<Candidate>,
    ): ChipVisualText = visualText(text, candidatesByNpub(candidates))

    /**
     * Build mention visuals for the editable composer.
     *
     * A length-changing [VisualTransformation] is unsafe when a chip reaches
     * the end of the backing text: the caret at the original end maps to the
     * transformed text length, and Compose can ask its paragraph for a
     * character box at that exclusive offset while drawing the cursor. Keep
     * terminal chips untransformed until another character (normally the
     * picker's trailing space) follows them. This also makes persisted drafts
     * containing a manually pasted terminal `@npub…` safe to restore.
     */
    fun editingVisualText(
        text: String,
        candidates: List<Candidate>,
    ): ChipVisualText = editingVisualText(text, candidatesByNpub(candidates))

    fun editingVisualText(
        text: String,
        candidatesByNpub: Map<String, Candidate>,
    ): ChipVisualText {
        val ranges = mentionChipRanges(text)
        if (ranges.isEmpty()) return ChipVisualText(text = text, ranges = emptyList(), originalLength = text.length)
        val transformRanges = if (ranges.last().last + 1 == text.length) ranges.dropLast(1) else ranges
        return buildMentionVisualText(text, transformRanges, candidatesByNpub)
    }

    fun candidatesByNpub(candidates: List<Candidate>): Map<String, Candidate> = candidates.associateBy { it.npub.lowercase(Locale.ROOT) }

    fun visualText(
        text: String,
        candidatesByNpub: Map<String, Candidate>,
    ): ChipVisualText = buildMentionVisualText(text, mentionChipRanges(text), candidatesByNpub)

    /** Presents a resolved name or a shortened public key with the mention prefix. */
    internal fun chipDisplayLabel(
        npub: String,
        displayName: String?,
    ): String = formatMentionChipDisplayLabel(npub, displayName)

    /** Checks the length and alphabet before a caller attempts to decode a full public key. */
    internal fun looksLikeFullNpub(value: String): Boolean = matchesFullNpubShape(value)
}
