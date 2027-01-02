package dev.ipf.whitenoise.android.state

/**
 * Source scanner backing [MarmotTransferDispatcherIsolationCoverageTest].
 *
 * Scans `marmotIo` and `marmotIoIfAvailable` blocks and helpers delegating to either IO entry point,
 * catches both unqualified and qualified/safe-chained transfer calls, and verifies the branch direction of
 * conditional transfer dispatchers.
 */
internal object MarmotTransferIsolationScanner {
    /** Transfer, Blossom, pack, and catch-up FFI methods that must never execute on `marmotIo`. */
    val FORBIDDEN_ON_MARMOT_IO =
        listOf(
            "uploadComposerMediaFilesWithToken",
            "uploadComposerDraftFiles",
            "uploadOwnedDraftCopyFiles",
            "uploadComposerMediaWithToken",
            "uploadMediaWithClientToken",
            "uploadMediaFilesWithClientToken",
            "uploadMessageDraftAttachments",
            "uploadMediaFiles",
            "uploadMedia",
            "uploadEmojiArtwork",
            "downloadMedia",
            "downloadGroupBlossomImage",
            "uploadProfileImage",
            "uploadPreparedGroupImage",
            "updateGroupImage",
            "catchUpAccounts",
            "catchUpAccountsWithId",
            "catchUpGroup",
            "fetchStickerAsset",
            "syncStickerPacks",
            "fetchStickerPack",
            "installStickerPack",
            "uninstallStickerPack",
            "fetchEmojiSetCover",
            "fetchEmojiSetAsset",
            "installEmojiSet",
            "syncEmojiSets",
            "userEmojiList",
            "fetchEmojiSet",
            "pauseMaintenance",
            "resumeMaintenance",
        )

    /** Returns every forbidden transfer call found inside direct `marmotIo` blocks or `marmotIo`-wrapping helpers. */
    fun findForbiddenCalls(
        fileName: String,
        source: String,
    ): List<String> {
        val dispatchNames = setOf("marmotIo", "marmotIoIfAvailable") + findMarmotIoWrapperNames(source)
        return dispatchNames.flatMap { dispatchName ->
            extractCallBlocks(source, dispatchName).flatMap { (line, body) ->
                val cleaned = stripCommentsAndStrings(body)
                FORBIDDEN_ON_MARMOT_IO
                    .filter { method -> hasCallOutsideTransferBlocks(cleaned, method) }
                    .map { method -> "$fileName:$line calls $method inside $dispatchName" }
            }
        }
    }

    /** Verifies `commitGroupImageBytes` routes non-null drafts to `marmotTransfer` and null clears to `marmotIo`. */
    fun hasValidGroupImageBranchDirection(source: String): Boolean {
        val cleaned = stripCommentsAndStrings(source)
        val branch =
            Regex(
                """if\s*\(\s*draft\s*!=\s*null\s*\)\s*\{\s*\{\s*appState\.marmotTransfer\([^)]*\)\s*\}\s*\}\s*""" +
                    """else\s*\{\s*\{\s*appState\.marmotIo\([^)]*\)\s*\}\s*\}""",
            )
        val callBranch =
            Regex(
                """if\s*\(\s*draft\s*!=\s*null\s*\)\s*\{\s*updateGroupImage\([^)]*\)\s*\}\s*""" +
                    """else\s*\{\s*clearGroupImage\([^)]*\)\s*\}""",
            )
        return branch.containsMatchIn(cleaned) && callBranch.containsMatchIn(cleaned)
    }

    /** Finds local or private helper functions in [source] whose expression body delegates directly to `marmotIo`. */
    private fun findMarmotIoWrapperNames(source: String): Set<String> {
        val headerPattern = Regex("""(?m)\bfun\s+(?:<[^>]+>\s+)?(\w+)\s*\(""")
        val bodyPrefixPattern = Regex("""^(?:\s*:\s*[^={]+)?\s*=\s*(?:\w+\.)?marmotIo(?:IfAvailable)?\b""")
        val excluded = setOf("marmotIo", "marmotIoIfAvailable", "marmotTransfer", "dispatchMarmot")
        return headerPattern
            .findAll(source)
            .mapNotNull { match ->
                val name = match.groupValues[1]
                val closeParen =
                    if (name in excluded) null else findBalancedCloseIndex(source, match.range.last + 1, '(', ')')
                val tail = closeParen?.let { source.substring((it + 1).coerceAtMost(source.length)) }
                if (tail != null && bodyPrefixPattern.containsMatchIn(tail)) name else null
            }.toSet()
    }

    /** Finds the matching [closeChar] for an already-opened [openChar] at [startIndex], using O(1) stack space. */
    private fun findBalancedCloseIndex(
        source: String,
        startIndex: Int,
        openChar: Char,
        closeChar: Char,
    ): Int? {
        var depth = 1
        var index = startIndex
        while (index < source.length && depth > 0) {
            val next = skipCommentOrString(source, index)
            if (next != null) {
                index = next
            } else {
                when (source[index]) {
                    openChar -> depth++
                    closeChar -> depth--
                }
                index++
            }
        }
        return if (depth == 0) index - 1 else null
    }

    /** True when [cleanedBody] calls [method] (unqualified or qualified) outside nested `marmotTransfer` blocks. */
    private fun hasCallOutsideTransferBlocks(
        cleanedBody: String,
        method: String,
    ): Boolean {
        val withoutTransfers = removeCallBlocks(cleanedBody, "marmotTransfer")
        val callPattern = Regex("""(?:^|[^\w])(?:[\w?]+\.)*${Regex.escape(method)}\s*\(""")
        return callPattern.containsMatchIn(withoutTransfers)
    }

    /** Match both trailing lambdas and inline arguments, including a trace label or a named block. */
    private fun dispatchLambda(name: String): Regex {
        val trailing = """\([^)]*\)"""
        val inlineArgument = """\((?:[^(){}]*,)?\s*(?:\w+\s*=)?"""
        return Regex("""\b${Regex.escape(name)}(?:\s*(?:$trailing|$inlineArgument))?\s*\{""")
    }

    /** Skip nested transfer lambdas using the same call shapes that the IO scanner recognizes. */
    private fun removeCallBlocks(
        source: String,
        dispatchName: String,
    ): String {
        val pattern = dispatchLambda(dispatchName)
        val out = StringBuilder(source.length)
        var cursor = 0
        for (match in pattern.findAll(source)) {
            if (match.range.first < cursor) continue
            out.append(source, cursor, match.range.first)
            val bodyEnd = findBlockCloseIndex(source, match.range.last + 1)
            cursor = (bodyEnd + 1).coerceAtMost(source.length)
        }
        out.append(source, cursor, source.length)
        return out.toString()
    }

    /** Extracts `(lineNumber, blockBody)` for each [dispatchName] lambda. */
    private fun extractCallBlocks(
        source: String,
        dispatchName: String,
    ): List<Pair<Int, String>> {
        val pattern = dispatchLambda(dispatchName)
        return pattern
            .findAll(source)
            .map { match ->
                val line = source.substring(0, match.range.first).count { it == '\n' } + 1
                val bodyStart = match.range.last + 1
                val bodyEnd = findBlockCloseIndex(source, bodyStart)
                line to source.substring(bodyStart, bodyEnd)
            }.toList()
    }

    /** Finds the closing brace matching the opening brace before [startIndex], skipping comments and strings. */
    private fun findBlockCloseIndex(
        source: String,
        startIndex: Int,
    ): Int {
        var depth = 1
        var index = startIndex
        while (index < source.length && depth > 0) {
            val next = skipCommentOrString(source, index)
            if (next != null) {
                index = next
            } else {
                when (source[index]) {
                    '{' -> depth++
                    '}' -> depth--
                }
                index++
            }
        }
        return (index - 1).coerceAtLeast(startIndex)
    }

    /** Replaces line/block comments and string literals with spaces so structural regexes ignore non-code text. */
    private fun stripCommentsAndStrings(source: String): String {
        val out = StringBuilder(source.length)
        var index = 0
        while (index < source.length) {
            val next = skipCommentOrString(source, index)
            if (next != null) {
                out.append(' ')
                index = next
            } else {
                out.append(source[index])
                index++
            }
        }
        return out.toString()
    }

    /** Advances past a line comment, block comment, or string literal starting at [index], or returns null. */
    private fun skipCommentOrString(
        source: String,
        index: Int,
    ): Int? =
        when {
            source.startsWith("//", index) -> source.indexOf('\n', index).let { if (it < 0) source.length else it + 1 }
            source.startsWith("/*", index) ->
                source.indexOf("*/", index + 2).let { if (it < 0) source.length else it + 2 }
            source[index] == '"' -> skipDoubleQuotedString(source, index + 1)
            else -> null
        }

    /** Scans to the index immediately past the closing quote of a double-quoted string literal. */
    private fun skipDoubleQuotedString(
        source: String,
        start: Int,
    ): Int {
        var index = start
        while (index < source.length && source[index] != '"') {
            if (source[index] == '\\') index++
            index++
        }
        return (index + 1).coerceAtMost(source.length)
    }
}
