package dev.ipf.whitenoise.android.audio

/** How much of a spoken reference survived dictation, independent of case and punctuation. */
internal data class DictationWordScore(
    val spoken: Int,
    val kept: Int,
    val longestLostRun: Int,
    val heard: Int,
    /** Longest run of consecutive words in the transcript that are not in the reference. */
    val longestAddedRun: Int,
    /** Longest run of [MIN_REPEAT_WORDS] or more words that directly follows itself, unlike in the reference. */
    val longestRepeat: Int,
) {
    val keptPercent: Int get() = if (spoken == 0) 100 else kept * 100 / spoken

    /** Words in the transcript that nobody said. */
    val addedPercent: Int get() = if (spoken == 0) 0 else (heard - kept) * 100 / spoken

    companion object {
        /** People do repeat a few words. */
        private const val MIN_REPEAT_WORDS = 4

        private val word = Regex("""[\p{L}\p{N}]+(?:'[\p{L}\p{N}]+)?""")

        /** Aligns both texts by their longest common word sequence. */
        fun of(
            reference: String,
            transcript: String,
        ): DictationWordScore {
            val spoken = words(reference)
            val heard = words(transcript)
            val common = Array(spoken.size + 1) { IntArray(heard.size + 1) }
            for (i in spoken.indices.reversed()) {
                for (j in heard.indices.reversed()) {
                    common[i][j] =
                        if (spoken[i] == heard[j]) {
                            common[i + 1][j + 1] + 1
                        } else {
                            maxOf(common[i + 1][j], common[i][j + 1])
                        }
                }
            }
            var i = 0
            var j = 0
            var lost = 0
            var longest = 0
            var added = 0
            var longestAdded = 0
            while (i < spoken.size || j < heard.size) {
                when {
                    i < spoken.size && j < heard.size && spoken[i] == heard[j] -> {
                        lost = 0
                        added = 0
                        i += 1
                        j += 1
                    }
                    i == spoken.size || (j < heard.size && common[i][j + 1] >= common[i + 1][j]) -> {
                        added += 1
                        longestAdded = maxOf(longestAdded, added)
                        j += 1
                    }
                    else -> {
                        lost += 1
                        longest = maxOf(longest, lost)
                        i += 1
                    }
                }
            }
            val repeat = longestNewRepeat(spoken, heard)
            return DictationWordScore(spoken.size, common[0][0], longest, heard.size, longestAdded, repeat)
        }

        /**
         * Longest 4+ word run repeated directly, not repeated in the reference. Misses shorter copies, words in
         * between or different spelling. Per-word reference comparison can match single words in a copy, hiding it
         * from the other values.
         */
        private fun longestNewRepeat(
            spoken: List<String>,
            heard: List<String>,
        ): Int {
            val said = repeats(spoken).toSet()
            return repeats(heard).filterNot { it in said }.maxOfOrNull { it.size } ?: 0
        }

        /** Every run of at least [MIN_REPEAT_WORDS] words that is followed by the same words. */
        private fun repeats(words: List<String>): List<List<String>> =
            (MIN_REPEAT_WORDS..words.size / 2).flatMap { size ->
                (0..words.size - 2 * size)
                    .filter { words.subList(it, it + size) == words.subList(it + size, it + 2 * size) }
                    .map { words.subList(it, it + size) }
            }

        /** Lowercase words without punctuation. */
        private fun words(text: String): List<String> = word.findAll(text.lowercase()).map { it.value }.toList()
    }
}
