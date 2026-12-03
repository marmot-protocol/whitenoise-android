package dev.ipf.whitenoise.android.diagnostics

import dev.ipf.whitenoise.android.kotlinBlockFrom

/** Every `Log.v/d/i/w/e/wtf(` call opening in Kotlin source; group 1 is the level. */
internal val ANDROID_LOG_CALL = Regex("""\bLog\.(v|d|i|w|e|wtf)\s*\(""")

// \x22 is a double quote; it keeps these patterns readable inside raw strings.
private const val STRING_PATTERN = """\x22{3}[\s\S]*?\x22{3}|\x22(?:\\.|[^\x22\\\n])*\x22"""
private val STRING_LITERAL = Regex(STRING_PATTERN)
private val CODE_TOKEN = Regex("""$STRING_PATTERN|'(?:\\.|[^'\\\n])+'|//[^\n]*|/\*""")
private val IF_OPENING = Regex("""\bif\s*\(""")
private val ELSE_KEYWORD = Regex("""\belse\b""")
private val CATCH_NAME = Regex("""\bcatch\s*\(\s*(\w+)\s*:""")
private val FAILURE_LAMBDA_NAME = Regex("""\bonFailure\s*\{\s*(\w+)\s*->""")
private val THROWABLE_TYPED_NAME = Regex("""\b(\w+)\s*:\s*(?:\w+\.)*(?:Throwable|\w*Exception|\w*Error)\b""")
private val EXCEPTION_OR_NULL_NAME = Regex("""\b(?:val|var)\s+(\w+)\s*=[^\n]*\.exceptionOrNull\(\)""")
private val NAMED_ARGUMENT = Regex("""^(\w+)\s*=(?!=)\s*""")
private val STACK_TRACE_TEXT = Regex("""\b(?:stackTraceToString|getStackTraceString|printStackTrace)\b""")
private val ASSUME_NO_SIDE_EFFECTS = Regex("""-assumenosideeffects\b""")
private val SIDE_EFFECT_RULE = Regex("""-assumenosideeffects\b((?:(?!\s-[a-zA-Z])[^{])*)\{([^}]*)\}""")
private val CLASS_PATTERN = Regex("""\b(?:class|interface|enum)\s+([^\s,]+(?:\s*,\s*[^\s,]+)*)""")
private val CLASS_PATTERN_PART = Regex("""\*\*|\*|\?|<\d+>|[^*?<]+|<""")
private val DONT_OPTIMIZE = Regex("""(?m)^\s*-dontoptimize\b""")
private const val ANDROID_LOG_CLASS = "android.util.Log"
private val EXTENDS_ANDROID_LOG = Regex("""\b(?:extends|implements)\s+android\.util\.Log\b""")

/** Replaces every `//` and nested `/* */` comment with spaces, keeping strings, offsets and line breaks. */
internal fun String.maskComments(): String {
    val masked = StringBuilder(this)
    var from = 0
    while (from < length) {
        val token = CODE_TOKEN.find(this, from) ?: break
        val end = if (token.value == "/*") blockCommentEnd(token.range.first) else token.range.last + 1
        if (token.value.startsWith("/")) {
            for (index in token.range.first until end) if (masked[index] != '\n') masked.setCharAt(index, ' ')
        }
        from = end
    }
    return masked.toString()
}

private fun String.blockCommentEnd(start: Int): Int {
    var depth = 0
    var index = start
    do {
        when {
            startsWith("/*", index) -> depth += 1
            startsWith("*/", index) -> depth -= 1
        }
        index += if (startsWith("/*", index) || startsWith("*/", index)) 2 else 1
    } while (depth > 0 && index < length)
    return minOf(index, length)
}

/**
 * The source region an `if` at [ifIndex] guards: its `{ ... }` block, or its single statement, which ends at the
 * first top-level `;`, `else`, line break or enclosing closer. Returns the trimmed condition and the guarded range.
 * Expects comment-free source (see [maskComments]).
 */
internal fun String.guardedRegion(ifIndex: Int): Pair<String, IntRange> {
    val open = indexOf('(', ifIndex)
    val condition = kotlinBlockFrom(open, "if condition", '(', ')')
    var start = open + condition.length
    while (start < length && this[start].isWhitespace()) start += 1
    val end = if (getOrNull(start) == '{') start + kotlinBlockFrom(start, "if block").length else statementEnd(start)
    return condition.substring(1, condition.length - 1).trim() to (start until end)
}

private fun String.statementEnd(start: Int): Int {
    var index = start
    while (index < length && !endsStatementAt(index)) {
        index =
            when (this[index]) {
                '(' -> index + kotlinBlockFrom(index, "statement call", '(', ')').length
                '[' -> index + kotlinBlockFrom(index, "statement index", '[', ']').length
                '{' -> index + kotlinBlockFrom(index, "statement lambda").length
                '"' -> stringEnd(index)
                else -> index + 1
            }
    }
    return index
}

private fun String.stringEnd(start: Int): Int {
    val literal = STRING_LITERAL.matchAt(this, start) ?: return start + 1
    return literal.range.last + 1
}

private fun String.endsStatementAt(index: Int): Boolean {
    val char = this[index]
    return char in ";\n)]}" || ELSE_KEYWORD.matchesAt(this, index)
}

/** Whether the call starting at [callIndex] sits inside the region of an uncommented `if (condition)` as written. */
internal fun String.isGuardedBy(
    callIndex: Int,
    condition: String,
): Boolean {
    val code = maskComments()
    return IF_OPENING.findAll(code).any { opening ->
        opening.range.first < callIndex &&
            code.guardedRegion(opening.range.first).let { (guard, region) -> guard == condition && callIndex in region }
    }
}

/** Splits a balanced `(...)` argument list at top-level commas, ignoring string contents and nested delimiters. */
internal fun topLevelArguments(call: String): List<String> {
    val arguments = mutableListOf<String>()
    val current = StringBuilder()
    var depth = 0
    var inString = false
    var escaped = false
    for (char in call.substring(1, call.length - 1)) {
        when {
            escaped -> escaped = false
            inString && char == '\\' -> escaped = true
            char == '"' -> inString = !inString
            inString -> Unit
            char in "([{" -> depth += 1
            char in ")]}" -> depth -= 1
            char == ',' && depth == 0 -> {
                arguments += current.toString()
                current.clear()
                continue
            }
        }
        current.append(char)
    }
    arguments += current.toString()
    return arguments.map(String::trim).filter(String::isNotEmpty)
}

/**
 * Uncommented Log calls outside a `BuildConfig.DEBUG` guard that hand Logcat a Throwable: as a trailing, named `tr` or
 * non-string second argument, interpolated or concatenated, or through its message, cause or stack trace. Throwables
 * are caught exceptions, `onFailure` values, `exceptionOrNull()` results and any parameter or value typed `Throwable`,
 * `*Exception` or `*Error`. Only the class name is allowed.
 */
internal fun throwableLogLeaks(source: String): List<String> {
    val code = source.maskComments()
    val names =
        listOf(CATCH_NAME, FAILURE_LAMBDA_NAME, THROWABLE_TYPED_NAME, EXCEPTION_OR_NULL_NAME)
            .flatMap { pattern -> pattern.findAll(code).map { it.groupValues[1] } }
            .toSet() + "it"
    return ANDROID_LOG_CALL
        .findAll(code)
        .filterNot { call -> code.isGuardedBy(call.range.first, "BuildConfig.DEBUG") }
        .map { call -> call.groupValues[1] to code.kotlinBlockFrom(call.range.last, "Log call", '(', ')') }
        .filter { (level, arguments) -> leaksThrowable(level, arguments, names) }
        .map { (level, arguments) -> "Log.$level$arguments" }
        .toList()
}

private fun leaksThrowable(
    level: String,
    call: String,
    names: Set<String>,
): Boolean {
    val arguments = topLevelArguments(call)
    val message = arguments.getOrNull(1)?.replace(NAMED_ARGUMENT, "")
    val nonStringWarning = level in setOf("w", "wtf") && arguments.size == 2 && message?.startsWith('"') != true
    return arguments.size > 2 ||
        nonStringWarning ||
        arguments.any { NAMED_ARGUMENT.find(it)?.groupValues?.get(1) == "tr" } ||
        STACK_TRACE_TEXT.containsMatchIn(call) ||
        names.any { name -> throwableReference(name).containsMatchIn(call) }
}

private fun throwableReference(name: String): Regex {
    val quoted = Regex.escape(name)
    return Regex(
        """\$$quoted\b|\$\{\s*$quoted\s*}|\+\s*$quoted\b(?!\s*(?:\?|!!)?\.)""" +
            """|\b$quoted\s*(?:\?|!!)?\.\s*(?:message|localizedMessage|cause|stackTrace|toString)\b""",
    )
}

/**
 * Members of every `-assumenosideeffects` rule whose class pattern could match `android.util.Log` (exact name or a
 * ProGuard wildcard such as `**`, `android.**` or `android.util.*`), or null when a rule has no member block this
 * parser can read. ProGuard comments are ignored.
 */
internal fun logStripMembers(rules: String): Set<String>? {
    val active = rules.uncommentedProguard()
    val parsed = SIDE_EFFECT_RULE.findAll(active).toList()
    if (parsed.size != ASSUME_NO_SIDE_EFFECTS.findAll(active).count()) return null
    return parsed
        .filter { rule -> rule.groupValues[1].mayMatchAndroidLog() }
        .flatMap { rule -> rule.groupValues[2].split(';') }
        .map { it.trim().replace(Regex("""\s+"""), " ") }
        .filter(String::isNotEmpty)
        .map { "$it;" }
        .toSet()
}

/** A rule header's class pattern matches `android.util.Log` or extends it, or cannot be read (assume it might). */
private fun String.mayMatchAndroidLog(): Boolean {
    val pattern = CLASS_PATTERN.find(this)?.groupValues?.get(1)
    val firstMatch =
        pattern?.split(',')?.map(String::trim)?.firstOrNull { entry ->
            entry.removePrefix("!").proguardClassRegex().matches(ANDROID_LOG_CLASS)
        }
    val included = firstMatch != null && !firstMatch.startsWith("!")
    return included || pattern == null || EXTENDS_ANDROID_LOG.containsMatchIn(this)
}

/** A bare `*` matches every class in ProGuard and R8, like `**`; elsewhere `*` stops at a package separator. */
private fun String.proguardClassRegex(): Regex {
    if (this == "*") return Regex(".*")
    return Regex(
        CLASS_PATTERN_PART.replace(this) { part ->
            when {
                part.value == "**" -> ".*"
                part.value == "*" -> "[^.]*"
                part.value == "?" -> "[^.]"
                part.value.matches(Regex("""<\d+>""")) -> ".*"
                else -> Regex.escape(part.value)
            }
        },
    )
}

/** Whether an active rule disables R8 optimization, which would stop `-assumenosideeffects` from removing calls. */
internal fun disablesOptimization(rules: String): Boolean = DONT_OPTIMIZE.containsMatchIn(rules.uncommentedProguard())

private fun String.uncommentedProguard(): String = lines().joinToString("\n") { it.substringBefore('#') }
