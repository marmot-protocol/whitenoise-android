package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.appModuleFile
import java.io.File

/**
 * Source scanner helpers for [PeerKeyReadRecoveryCoverageTest].
 *
 * Strips comments and string literals while preserving executable Kotlin code inside `${...}` string-template
 * interpolations, and enumerates Kotlin sources across every non-test flavor source set under `app/src/`.
 */
internal object PeerKeyCoverageSourceScanner {
    private val PEER_PQ_KEY_ALERTS_PATTERN =
        Regex(
            """(?:(?:(?<![A-Za-z0-9_])peerPqKeyAlerts|`peerPqKeyAlerts`)\s*\(|""" +
                """::\s*(?:peerPqKeyAlerts\b|`peerPqKeyAlerts`))""",
        )

    /** Lists Kotlin files across all non-test `app/src/<variant>/java` directories in deterministic path order. */
    fun appProductionKotlinFiles(): List<File> =
        appModuleFile("src")
            .listFiles()
            .orEmpty()
            .filter { dir -> dir.isDirectory && !dir.name.startsWith("test") && dir.name != "androidTest" }
            .flatMap { variant ->
                File(variant, "java")
                    .takeIf(File::exists)
                    ?.walkTopDown()
                    ?.filter { it.isFile && it.extension == "kt" }
                    ?.toList()
                    .orEmpty()
            }.sortedBy { it.invariantSeparatorsPath }

    /** Counts direct calls, backtick-quoted calls, and callable references to `peerPqKeyAlerts` in [source]. */
    fun countPeerPqKeyAlertsReferences(source: String): Int {
        val code = stripCommentsAndStrings(source)
        return PEER_PQ_KEY_ALERTS_PATTERN.findAll(code).count()
    }

    /** Replaces comments, strings, and char literals with spaces while preserving `${...}` template expressions. */
    fun stripCommentsAndStrings(source: String): String {
        val out = StringBuilder(source.length)
        var index = 0
        while (index < source.length) {
            index = consumeToken(source, index, out)
        }
        return out.toString()
    }

    /** Consumes one Kotlin token at [index] into [out] and returns the next scan index. */
    private fun consumeToken(
        source: String,
        index: Int,
        out: StringBuilder,
    ): Int =
        when {
            source.startsWith("//", index) -> {
                out.append(' ')
                source.indexOf('\n', index).let { if (it < 0) source.length else it + 1 }
            }
            source.startsWith("/*", index) -> {
                out.append(' ')
                skipBlockComment(source, index + 2)
            }
            source.startsWith("\"\"\"", index) -> consumeString(source, index + 3, raw = true, out = out)
            source[index] == '"' -> consumeString(source, index + 1, raw = false, out = out)
            source[index] == '\'' -> {
                out.append(' ')
                skipCharLiteral(source, index + 1)
            }
            else -> {
                out.append(source[index])
                index + 1
            }
        }

    /** Consumes a regular or triple-quoted string, emitting only executable `${...}` interpolation code into [out]. */
    private fun consumeString(
        source: String,
        start: Int,
        raw: Boolean,
        out: StringBuilder,
    ): Int {
        out.append(' ')
        var index = start
        var endIndex: Int? = null
        while (endIndex == null && index < source.length) {
            when {
                raw && source.startsWith("\"\"\"", index) -> endIndex = index + 3
                !raw && source[index] == '"' -> endIndex = index + 1
                !raw && source[index] == '\\' -> index += 2
                source.startsWith("\${", index) -> index = consumeTemplateExpression(source, index + 2, out)
                else -> index++
            }
        }
        return endIndex ?: source.length
    }

    /** Emits code inside a balanced `${...}` string template interpolation into [out] and returns the next index. */
    private fun consumeTemplateExpression(
        source: String,
        start: Int,
        out: StringBuilder,
    ): Int {
        out.append(' ')
        var depth = 1
        var index = start
        while (index < source.length && depth > 0) {
            when (source[index]) {
                '{' -> {
                    depth++
                    out.append('{')
                    index++
                }
                '}' -> {
                    depth--
                    if (depth > 0) out.append('}')
                    index++
                }
                else -> index = consumeToken(source, index, out)
            }
        }
        out.append(' ')
        return index
    }

    /** Advances past a potentially nested Kotlin block comment starting after its opening delimiter. */
    private fun skipBlockComment(
        source: String,
        start: Int,
    ): Int {
        var depth = 1
        var index = start
        while (index < source.length && depth > 0) {
            when {
                source.startsWith("/*", index) -> {
                    depth++
                    index += 2
                }
                source.startsWith("*/", index) -> {
                    depth--
                    index += 2
                }
                else -> index++
            }
        }
        return index
    }

    /** Advances past a character literal starting after its opening single quote. */
    private fun skipCharLiteral(
        source: String,
        start: Int,
    ): Int {
        var index = start
        while (index < source.length && source[index] != '\'') {
            if (source[index] == '\\') index++
            index++
        }
        return (index + 1).coerceAtMost(source.length)
    }
}
