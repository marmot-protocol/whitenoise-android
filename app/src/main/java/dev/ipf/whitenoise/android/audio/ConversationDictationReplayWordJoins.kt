package dev.ipf.whitenoise.android.audio

/** Counts adjacent words with matching joined spelling as one, even across a separate word correction. */
internal fun addsWordsAfterAWordJoinAndCorrection(
    opening: List<String>,
    replay: List<String>,
): Boolean {
    var firstIndex = 0
    var replayIndex = 0
    while (firstIndex < opening.size && replayIndex < replay.size) {
        val first = opening[firstIndex++]
        val next = replay[replayIndex++]
        if (first == next) continue
        when {
            firstIndex < opening.size && matchesReplayJoin(first + opening[firstIndex], next) -> firstIndex += 1
            replayIndex < replay.size && matchesReplayJoin(next + replay[replayIndex], first) -> replayIndex += 1
        }
    }
    return firstIndex == opening.size && replayIndex < replay.size
}

/** A joined spelling can lose one doubled letter, as in "all right" and "alright". */
private fun matchesReplayJoin(
    joined: String,
    single: String,
): Boolean {
    if (joined == single) return true
    if (joined.length != single.length + 1) return false
    val extra = joined.commonPrefixWith(single).length
    return extra > 0 &&
        joined[extra].isLetter() &&
        joined[extra - 1] == joined[extra] &&
        joined.regionMatches(extra + 1, single, extra, single.length - extra)
}
