package dev.ipf.whitenoise.android.diagnostics

import dev.ipf.whitenoise.android.kotlinBlockFrom

/** Every `Log.v/d/i/w/e/wtf(` call opening in Kotlin source. */
internal val ANDROID_LOG_CALL = Regex("""\bLog\.(?:v|d|i|w|e|wtf)\s*\(""")

private val IF_OPENING = Regex("""\bif\s*\(""")
private val CATCH_NAME = Regex("""\bcatch\s*\(\s*(\w+)\s*:""")
private val FAILURE_LAMBDA_NAME = Regex("""\bonFailure\s*\{\s*(\w+)\s*->""")
private val THROWABLE_LAMBDA_NAME = Regex("""\{\s*(\w+)\s*:\s*Throwable\s*->""")
private val STACK_TRACE_TEXT = Regex("""\b(?:stackTraceToString|getStackTraceString|printStackTrace)\b""")
private val ASSUME_NO_SIDE_EFFECTS = Regex("""-assumenosideeffects\b[^{]*""")
private val DONT_OPTIMIZE = Regex("""(?m)^\s*-dontoptimize\b""")
private val LOG_STRIP_BLOCK = Regex("""-assumenosideeffects\s+class\s+android\.util\.Log\s*\{([^}]*)\}""")

/**
 * The source region an `if` at [ifIndex] guards: its `{ ... }` block, or its single statement (a balanced call that
 * starts on the condition's line, or the rest of that line). Returns the trimmed condition and the guarded range.
 */
internal fun String.guardedRegion(ifIndex: Int): Pair<String, IntRange> {
    val open = indexOf('(', ifIndex)
    val condition = kotlinBlockFrom(open, "if condition", '(', ')')
    var start = open + condition.length
    while (start < length && this[start].isWhitespace()) start += 1
    val lineEnd = indexOf('\n', start).takeIf { it >= 0 } ?: length
    val firstParen = indexOf('(', start)
    val region =
        when {
            getOrNull(start) == '{' -> start until start + kotlinBlockFrom(start, "if block").length
            firstParen in start until lineEnd ->
                start until firstParen + kotlinBlockFrom(firstParen, "guarded call", '(', ')').length
            else -> start until lineEnd
        }
    return condition.substring(1, condition.length - 1).trim() to region
}

/** Whether the call starting at [callIndex] sits inside the region of an `if (condition)` exactly as written. */
internal fun String.isGuardedBy(
    callIndex: Int,
    condition: String,
): Boolean =
    IF_OPENING.findAll(this).any { opening ->
        opening.range.first < callIndex &&
            guardedRegion(opening.range.first).let { (guard, region) -> guard == condition && callIndex in region }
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
 * Log calls outside a `BuildConfig.DEBUG` guard that hand Logcat a caught Throwable: as a trailing or second argument,
 * interpolated or concatenated, or through its message, cause or stack trace. Only its class name is allowed.
 */
internal fun throwableLogLeaks(source: String): List<String> {
    val names =
        listOf(CATCH_NAME, FAILURE_LAMBDA_NAME, THROWABLE_LAMBDA_NAME)
            .flatMap { pattern -> pattern.findAll(source).map { it.groupValues[1] } }
            .toSet() + "it"
    return ANDROID_LOG_CALL
        .findAll(source)
        .filterNot { call -> source.isGuardedBy(call.range.first, "BuildConfig.DEBUG") }
        .map { call -> source.kotlinBlockFrom(call.range.last, "Log call", '(', ')') }
        .filter { arguments -> leaksThrowable(arguments, names) }
        .toList()
}

private fun leaksThrowable(
    call: String,
    names: Set<String>,
): Boolean {
    val arguments = topLevelArguments(call)
    if (arguments.size > 2 || arguments.getOrNull(1) in names || STACK_TRACE_TEXT.containsMatchIn(call)) return true
    return names.any { name ->
        val quoted = Regex.escape(name)
        Regex(
            """\$$quoted\b|\$\{\s*$quoted\s*}|\+\s*$quoted\b(?!\s*\.)""" +
                """|\b$quoted\s*\.\s*(?:message|localizedMessage|cause|stackTrace|toString)\b""",
        ).containsMatchIn(call)
    }
}

/**
 * Members of every `-assumenosideeffects` rule naming `android.util.Log`, or null when such a rule has no member
 * block this parser can read. ProGuard comments are ignored.
 */
internal fun logStripMembers(rules: String): Set<String>? {
    val active = rules.uncommentedProguard()
    val logRules = ASSUME_NO_SIDE_EFFECTS.findAll(active).count { "android.util" in it.value }
    val blocks = LOG_STRIP_BLOCK.findAll(active).toList()
    if (blocks.size != logRules) return null
    return blocks
        .flatMap { block -> block.groupValues[1].split(';') }
        .map { it.trim().replace(Regex("""\s+"""), " ") }
        .filter(String::isNotEmpty)
        .map { "$it;" }
        .toSet()
}

/** Whether an active rule disables R8 optimization, which would stop `-assumenosideeffects` from removing calls. */
internal fun disablesOptimization(rules: String): Boolean = DONT_OPTIMIZE.containsMatchIn(rules.uncommentedProguard())

private fun String.uncommentedProguard(): String = lines().joinToString("\n") { it.substringBefore('#') }
