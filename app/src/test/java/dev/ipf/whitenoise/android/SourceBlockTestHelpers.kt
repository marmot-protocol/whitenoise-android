package dev.ipf.whitenoise.android

import java.io.File

private const val MAIN_KOTLIN_ROOT = "src/main/java/dev/ipf/whitenoise/android"

/** Resolves a repository-relative path from either the module or repository working directory. */
internal fun repositoryFile(path: String): File =
    File(invariantGateRepositoryRoot(), path).takeIf(File::exists)
        ?: error("Missing repository file: $path")

/** Reads a repository-relative text file through [repositoryFile]. */
internal fun repositorySource(path: String): String = repositoryFile(path).readText()

/**
 * Resolves an app-module path such as `src/main/...` from either the module or the repository
 * test working directory, failing when it is missing so a source gate never reads nothing.
 */
internal fun appModuleFile(path: String): File =
    File(invariantGateRepositoryRoot(), "app/$path").takeIf(File::exists)
        ?: error("Missing app module file: $path")

/** Reads an app-module text file through [appModuleFile]. */
internal fun appModuleSource(path: String): String = appModuleFile(path).readText()

/** Resolves a file or directory under `app/src/main/java/dev/ipf/whitenoise/android`. */
internal fun mainSourceFile(relativePath: String = ""): File =
    appModuleFile(if (relativePath.isEmpty()) MAIN_KOTLIN_ROOT else "$MAIN_KOTLIN_ROOT/$relativePath")

/** Reads a Kotlin source file under `app/src/main/java/dev/ipf/whitenoise/android`. */
internal fun mainSource(relativePath: String): String = mainSourceFile(relativePath).readText()

/** Reads a main Kotlin owner file and its split motion-owner parts together. */
internal fun mainMotionSource(relativePath: String): String = mainSourceFile(relativePath).motionOwnerSource()

/** Lists every Kotlin file under `app/src/main/java` in deterministic path order. */
internal fun appMainKotlinFiles(): List<File> =
    appModuleFile("src/main/java")
        .walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .sortedBy { it.invariantSeparatorsPath }
        .toList()

/** Lists Kotlin files under [relativeDir] (relative to the main package root) in deterministic path order. */
internal fun mainKotlinFiles(relativeDir: String = ""): List<File> =
    mainSourceFile(relativeDir)
        .walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .sortedBy { it.invariantSeparatorsPath }
        .toList()

/** The body of the first function named [functionName], including generic ones such as `fun <T : Any> name(`. */
internal fun String.functionBody(functionName: String): String {
    val start =
        Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:\w+\.)*${Regex.escape(functionName)}\s*\(""")
            .find(this)
            ?.range
            ?.first
            ?: error("Missing function $functionName")
    val parametersStart = indexOf('(', start)
    require(parametersStart >= 0) { "Missing parameters for $functionName" }
    val parameters =
        kotlinBlockFrom(
            openDelimiter = parametersStart,
            description = "parameters for $functionName",
            opening = '(',
            closing = ')',
        )
    val parametersEnd = parametersStart + parameters.length
    return kotlinBlockFrom(
        openDelimiter = parametersEnd,
        description = "function $functionName",
        searchForOpening = true,
    )
}

/** Returns the balanced argument list of a named Kotlin property's initializer call. */
internal fun String.propertyInitializerCall(propertyName: String): String {
    val declaration =
        Regex("""\bval\s+${Regex.escape(propertyName)}\b""")
            .find(this)
            ?.range
            ?: error("Missing property $propertyName")
    val assignment = indexOf('=', declaration.last + 1)
    require(assignment >= 0) { "Missing initializer for property $propertyName" }
    val callStart = indexOf('(', assignment + 1)
    require(callStart >= 0) { "Missing initializer call for property $propertyName" }
    return kotlinBlockFrom(
        openDelimiter = callStart,
        description = "initializer call for property $propertyName",
        opening = '(',
        closing = ')',
    )
}

internal fun String.kotlinBlockFrom(
    openDelimiter: Int,
    description: String,
    opening: Char = '{',
    closing: Char = '}',
    searchForOpening: Boolean = false,
): String =
    substring(
        kotlinBlockRangeFrom(
            openDelimiter = openDelimiter,
            description = description,
            opening = opening,
            closing = closing,
            searchForOpening = searchForOpening,
        ),
    )

/**
 * Scans Kotlin source from [startIndex] for one balanced [opening]/[closing] block, ignoring delimiters inside line
 * and nested block comments, strings, raw strings and char literals. Each `advance*` step consumes characters for the
 * state the scanner is in; [scan] drives them until a block closes or the source ends.
 */
private class KotlinDelimiterScanner(
    private val source: String,
    private val opening: Char,
    private val closing: Char,
    startIndex: Int,
    searchForOpening: Boolean,
) {
    var index: Int = startIndex
    var depth: Int = 0
    var blockStart: Int = if (searchForOpening) -1 else startIndex
    private var inLineComment: Boolean = false
    private var blockCommentDepth: Int = 0
    private var inString: Boolean = false
    private var inTripleString: Boolean = false
    private var inChar: Boolean = false

    /** Returns the range of the first balanced block, or null when the source ends before it closes. */
    fun scan(): IntRange? {
        while (index < source.length) {
            when {
                inLineComment -> advanceLineComment()
                blockCommentDepth > 0 -> advanceBlockComment()
                inTripleString -> advanceTripleString()
                inString -> advanceQuoted('"') { inString = false }
                inChar -> advanceQuoted('\'') { inChar = false }
                else -> advanceCode()?.let { return it }
            }
        }
        return null
    }

    /** Consumes one character of a line comment; a line break ends the comment. */
    private fun advanceLineComment() {
        val current = source[index]
        if (current == '\n' || current == '\r') inLineComment = false
        index += 1
    }

    /** Consumes a block-comment character or marker, tracking nested openers and closers. */
    private fun advanceBlockComment() {
        val current = source[index]
        val next = source.getOrNull(index + 1)
        when {
            current == '/' && next == '*' -> {
                blockCommentDepth += 1
                index += 2
            }
            current == '*' && next == '/' -> {
                blockCommentDepth -= 1
                index += 2
            }
            else -> index += 1
        }
    }

    /** Consumes one raw-string character, or the closing triple quote that ends the string. */
    private fun advanceTripleString() {
        if (source.startsWith("\"\"\"", index)) {
            inTripleString = false
            index += 3
        } else {
            index += 1
        }
    }

    /** Consumes one quoted-literal character, skipping an escaped character and calling [onClose] at [quote]. */
    private fun advanceQuoted(
        quote: Char,
        onClose: () -> Unit,
    ) {
        when (source[index]) {
            '\\' -> index += 2
            quote -> {
                onClose()
                index += 1
            }
            else -> index += 1
        }
    }

    /**
     * Consumes one code token: enters comments and literals, counts delimiters; returns the range when depth
     * returns to 0.
     */
    private fun advanceCode(): IntRange? {
        val current = source[index]
        val next = source.getOrNull(index + 1)
        when {
            current == '/' && next == '/' -> {
                inLineComment = true
                index += 2
            }
            current == '/' && next == '*' -> {
                blockCommentDepth = 1
                index += 2
            }
            source.startsWith("\"\"\"", index) -> {
                inTripleString = true
                index += 3
            }
            current == '"' -> {
                inString = true
                index += 1
            }
            current == '\'' -> {
                inChar = true
                index += 1
            }
            current == opening -> {
                if (depth == 0) blockStart = index
                depth += 1
                index += 1
            }
            current == closing && depth > 0 -> {
                depth -= 1
                index += 1
                if (depth == 0) return blockStart until index
            }
            else -> index += 1
        }
        return null
    }
}

/**
 * Returns the range of the balanced block at [openDelimiter], or the first one after it when [searchForOpening].
 * Fails closed: throws if the opening delimiter is missing or the block never terminates.
 */
private fun String.kotlinBlockRangeFrom(
    openDelimiter: Int,
    description: String,
    opening: Char = '{',
    closing: Char = '}',
    searchForOpening: Boolean = false,
): IntRange {
    require(searchForOpening || getOrNull(openDelimiter) == opening) {
        "Missing opening delimiter for $description"
    }
    val scanner = KotlinDelimiterScanner(this, opening, closing, openDelimiter, searchForOpening)
    scanner.scan()?.let { return it }
    require(scanner.blockStart >= 0) { "Missing opening delimiter for $description" }
    error("Unterminated delimiters for $description")
}

/**
 * Returns the slice from the [occurrence]-th [start] marker (0-based) up to the next [end] marker,
 * failing closed if either marker is empty, out of range, or absent.
 */
internal fun String.requiredSection(
    start: String,
    end: String,
    occurrence: Int = 0,
): String {
    require(start.isNotEmpty()) { "Section start marker must not be empty" }
    require(end.isNotEmpty()) { "Section end marker must not be empty" }
    require(occurrence >= 0) { "Section occurrence must be non-negative: $occurrence" }
    var searchFrom = 0
    repeat(occurrence + 1) { index ->
        val startIndex = indexOf(start, searchFrom)
        require(startIndex >= 0) { "Missing section start: $start" }
        if (index == occurrence) {
            val endIndex = indexOf(end, startIndex + start.length)
            require(endIndex >= 0) { "Missing section end: $end" }
            return substring(startIndex, endIndex)
        }
        searchFrom = startIndex + start.length
    }
    error("Missing section start: $start")
}

/**
 * Returns the balanced `{ ... }` block starting at the opening brace of [marker] (or the first
 * opening brace after [marker] when [marker] does not end with `{`), skipping Kotlin strings,
 * character literals, and comments. When [includeMarker] is true, the prefix from [marker] through
 * the closing brace is returned.
 */
internal fun String.bracedBlockAfter(
    marker: String,
    includeMarker: Boolean = false,
): String {
    require(marker.isNotEmpty()) { "Block marker must not be empty" }
    val start = indexOf(marker)
    require(start >= 0) { "Missing block marker: $marker" }
    val endsWithBrace = marker.endsWith('{')
    val searchFrom = if (endsWithBrace) start + marker.length - 1 else start + marker.length
    val range =
        kotlinBlockRangeFrom(
            openDelimiter = searchFrom,
            description = marker,
            searchForOpening = !endsWithBrace,
        )
    return if (includeMarker) substring(start, range.last + 1) else substring(range)
}

/**
 * Lists `ConversationController.kt` followed by its `ConversationController<Topic>.kt` extension files,
 * so source gates keep seeing the whole controller after implementation clusters moved out.
 */
internal fun conversationControllerFiles(): List<File> {
    val state = mainSourceFile("state")
    val topics =
        state
            .listFiles { file -> file.name.matches(Regex("""ConversationController\w+\.kt""")) }
            .orEmpty()
            .sortedBy(File::getName)
    return listOf(File(state, "ConversationController.kt")) + topics
}

/** Reads the whole conversation controller: the class file and its topic extension files. */
internal fun conversationControllerSource(): String = conversationControllerFiles().joinToString("\n") { it.readText() }
