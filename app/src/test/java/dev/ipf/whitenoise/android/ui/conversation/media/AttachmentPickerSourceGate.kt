package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.propertyInitializerCall
import dev.ipf.whitenoise.android.ui.common.blankCommentsAndStrings
import dev.ipf.whitenoise.android.ui.common.topLevelNamedArguments

private val GUARDED_LAUNCHER_TOKEN = Regex("""(?<!@)rememberOriginGuardedResultLauncher""")
private val RAW_LAUNCHER_TOKEN = Regex("""\bOriginGuardedResultLauncher\b""")
private val ALIASED_LAUNCHER_IMPORT =
    Regex("""\b(?:OriginGuardedResultLauncher|rememberOriginGuardedResultLauncher)\s+as\b""")
private val COMPOSER_ROUTES_CALL = Regex("""\bConversationComposerRoutes\s*\(""")
private val LAUNCHER_PROPERTY_DECL_LINE =
    Regex("""^\s*val\s+[A-Za-z_]\w*\s*:\s*OriginGuardedResultLauncher<[^={}]*>,?\s*$""")
private val VAL_OR_VAR_TOKEN = Regex("""\b(?:val|var)\b""")
private val CHAIN_AFTER_LAUNCHER = Regex("""^(?:\.|\?\.|\?:|!!|\bas\b)""")

private val DIRECT_ROUTES_INIT = Regex("""\bval\s+routes\s*=\s*ConversationComposerRoutes\s*\(""")
private val BOTTOM_BAR_SLOT_CALL = Regex("""\bConversationBottomBarSlot\s*\(""")
private val BOTTOM_BAR_SLOT_DECL = Regex("""\bfun\s+ConversationBottomBarSlot\s*\(""")
private val BOTTOM_BAR_SLOT_REF = Regex("""(?:::|\.)\s*ConversationBottomBarSlot\b""")
private val ROUTES_EXTENSION_FUN = Regex("""\bfun\s+ConversationComposerRoutes\s*\.""")
private val NAMED_DIRECT_ROUTES_ARG = Regex("""^routes\s*=\s*routes$""")
private val BARE_ROUTES_TOKEN = Regex("""\broutes\b(?!\s*[.:])""")
private val TYPED_ROUTES_PARAM = Regex("""\broutes\s*:""")
private val ROUTES_CHAIN =
    Regex("""\broutes\s*(?:\.\s*(?:copy|let|run|also|apply|takeIf|takeUnless)\b|\?\.|\?:|!!|\bas\b)""")

private val DIRECT_PRESENT_LAMBDA =
    Regex("""^\{\s*appState\s*\.\s*present\s*\(\s*R\s*\.\s*string\s*\.\s*[A-Za-z_]\w*\s*\)\s*\}$""")

/**
 * Verifies the single `val routes = ConversationComposerRoutes(...)` declaration wires [expectedBindings]
 * directly and hands bare `routes` to the single [ConversationBottomBarSlot] call with no override,
 * alias, or lambda/function parameter shadowing.
 */
internal fun composerRoutesWireLaunchersDirectly(
    source: String,
    expectedBindings: Map<String, String>,
): Boolean {
    val blanked = blankCommentsAndStrings(source)
    val calls =
        COMPOSER_ROUTES_CALL
            .findAll(blanked)
            .filterNot { match -> blanked.substring(0, match.range.first).trimEnd().endsWith("class") }
            .toList()
    val directMatch = if (calls.size == 1) DIRECT_ROUTES_INIT.find(blanked) else null
    if (directMatch == null || directMatch.range.last != calls.single().range.last) return false
    val openParen = directMatch.range.last
    val closeParen = skipBalancedParens(blanked, openParen)
    val innerArgs = blanked.substring(openParen + 1, (closeParen - 1).coerceAtLeast(openParen + 1))
    val parsedArgs = topLevelNamedArguments(innerArgs)
    val nextTokenIndex = skipWhitespace(blanked, closeParen)
    val trailing = if (nextTokenIndex < blanked.length) blanked.substring(nextTokenIndex) else ""
    val handoff = bottomBarRoutesHandoff(blanked)
    val routesUsedDirectly =
        handoff != null &&
            countPropertyBindings(blanked, "routes") == 1 &&
            !ROUTES_CHAIN.containsMatchIn(blanked) &&
            BARE_ROUTES_TOKEN.findAll(blanked).count() == handoff.expectedBareCount &&
            typedRoutesParamsOnlyOnBottomBarSlot(blanked)
    return routesUsedDirectly &&
        !CHAIN_AFTER_LAUNCHER.containsMatchIn(trailing) &&
        expectedBindings.all { (field, launcherName) -> parsedArgs[field]?.trim() == launcherName }
}

/** Verifies every expected launcher is bound once via [rememberOriginGuardedResultLauncher] with recovery. */
internal fun allGuardedLaunchersHaveRecovery(
    source: String,
    expectedProperties: List<String>,
): Boolean {
    val blanked = blankCommentsAndStrings(source)
    val hasBacktick = '`' in blanked
    val bodyWithoutImports = blanked.lines().filterNot { it.trimStart().startsWith("import ") }.joinToString("\n")
    val totalTokens = GUARDED_LAUNCHER_TOKEN.findAll(bodyWithoutImports).count()
    return !hasBacktick &&
        !ALIASED_LAUNCHER_IMPORT.containsMatchIn(blanked) &&
        allRawLauncherReferencesAreTypeAnnotations(bodyWithoutImports) &&
        totalTokens == expectedProperties.size &&
        expectedProperties.all { property -> hasUniqueGuardedLauncherWithRecovery(bodyWithoutImports, property) }
}

/** Allowed bare `routes` token count for positional (`2`) or named `routes = routes` (`3`) handoff. */
private enum class RoutesHandoffKind(
    val expectedBareCount: Int,
) {
    POSITIONAL(2),
    NAMED(3),
}

/** Verifies the single [ConversationBottomBarSlot] invocation receives bare `routes` directly. */
private fun bottomBarRoutesHandoff(blanked: String): RoutesHandoffKind? {
    val slotCalls =
        BOTTOM_BAR_SLOT_CALL
            .findAll(blanked)
            .filterNot { match -> blanked.substring(0, match.range.first).trimEnd().endsWith("fun") }
            .toList()
    if (slotCalls.size != 1) return null
    val openParen = slotCalls.single().range.last
    val closeParen = skipBalancedParens(blanked, openParen)
    val innerArgs = blanked.substring(openParen + 1, (closeParen - 1).coerceAtLeast(openParen + 1))
    val args = splitTopLevelArguments(innerArgs)
    val namedRoutesArg = args.firstOrNull { it.startsWith("routes") && '=' in it }
    return when {
        namedRoutesArg != null -> RoutesHandoffKind.NAMED.takeIf { NAMED_DIRECT_ROUTES_ARG.matches(namedRoutesArg) }
        args.any { it == "routes" } -> RoutesHandoffKind.POSITIONAL
        else -> null
    }
}

/** Ensures `routes: ...` parameter declarations appear only on the single `fun ConversationBottomBarSlot(...)`. */
private fun typedRoutesParamsOnlyOnBottomBarSlot(blanked: String): Boolean {
    val decls = BOTTOM_BAR_SLOT_DECL.findAll(blanked).toList()
    val allowedRanges =
        decls.map { match -> match.range.last until skipBalancedParens(blanked, match.range.last) }
    val hasForbiddenAlias =
        BOTTOM_BAR_SLOT_REF.containsMatchIn(blanked) ||
            ROUTES_EXTENSION_FUN.containsMatchIn(blanked) ||
            decls.size > 1
    return !hasForbiddenAlias &&
        TYPED_ROUTES_PARAM.findAll(blanked).all { param ->
            allowedRanges.any { range -> param.range.first in range }
        }
}

/** Splits [arguments] on top-level commas while respecting nested parentheses, braces, and brackets. */
private fun splitTopLevelArguments(arguments: String): List<String> {
    val parts = mutableListOf<String>()
    var start = 0
    var parens = 0
    var braces = 0
    var brackets = 0
    for (index in arguments.indices) {
        when (arguments[index]) {
            '(' -> parens += 1
            ')' -> parens -= 1
            '{' -> braces += 1
            '}' -> braces -= 1
            '[' -> brackets += 1
            ']' -> brackets -= 1
            ',' ->
                if (parens == 0 && braces == 0 && brackets == 0) {
                    parts += arguments.substring(start, index).trim()
                    start = index + 1
                }
        }
    }
    if (start < arguments.length) {
        val tail = arguments.substring(start).trim()
        if (tail.isNotEmpty()) parts += tail
    }
    return parts
}

/** Ensures [OriginGuardedResultLauncher] only appears on plain `val name: OriginGuardedResultLauncher<...>` lines. */
private fun allRawLauncherReferencesAreTypeAnnotations(body: String): Boolean =
    body.lines().all { line ->
        !RAW_LAUNCHER_TOKEN.containsMatchIn(line) || LAUNCHER_PROPERTY_DECL_LINE.matches(line)
    }

/** Counts `val`/`var` declarations binding [propertyName], including balanced destructuring lists. */
private fun countPropertyBindings(
    body: String,
    propertyName: String,
): Int {
    val nameInList = Regex("""\b$propertyName\b""")
    val directName = Regex("""^$propertyName\b""")
    return VAL_OR_VAR_TOKEN.findAll(body).count { match ->
        val afterKeyword = skipWhitespace(body, match.range.last + 1)
        when {
            afterKeyword >= body.length -> false
            body[afterKeyword] == '(' -> {
                val close = skipBalancedParens(body, afterKeyword)
                nameInList.containsMatchIn(body.substring(afterKeyword + 1, close.coerceAtMost(body.length)))
            }
            else -> directName.containsMatchIn(body.substring(afterKeyword))
        }
    }
}

/** Advances past a balanced `(...)` group starting at [openParenIndex]. */
private fun skipBalancedParens(
    body: String,
    openParenIndex: Int,
): Int {
    var cursor = openParenIndex + 1
    var depth = 1
    while (cursor < body.length && depth > 0) {
        when (body[cursor]) {
            '(' -> depth += 1
            ')' -> depth -= 1
        }
        cursor += 1
    }
    return cursor
}

/** Skips whitespace starting at [startIndex]. */
private fun skipWhitespace(
    body: String,
    startIndex: Int,
): Int {
    var cursor = startIndex
    while (cursor < body.length && body[cursor].isWhitespace()) cursor += 1
    return cursor
}

/** Verifies [propertyName] is bound once with a direct `onLaunchUnavailable` recovery notice. */
private fun hasUniqueGuardedLauncherWithRecovery(
    body: String,
    propertyName: String,
): Boolean {
    val declarationPattern = Regex("""\bval\s+$propertyName\s*=\s*rememberOriginGuardedResultLauncher\s*\(""")
    val match =
        if (countPropertyBindings(body, propertyName) == 1) {
            declarationPattern.find(body)
        } else {
            null
        }
    val callArgs =
        match?.let {
            runCatching { body.substring(it.range.first).propertyInitializerCall(propertyName) }.getOrNull()
        }
    val innerArgs = callArgs?.takeIf { it.startsWith("(") && it.endsWith(")") }?.drop(1)?.dropLast(1)
    val handler = innerArgs?.let(::topLevelNamedArguments)?.get("onLaunchUnavailable")?.trim()
    val afterCallOffset =
        if (match != null && callArgs != null) {
            match.range.first + body.substring(match.range.first).indexOf(callArgs) + callArgs.length
        } else {
            -1
        }
    val cleanEnding = afterCallOffset >= 0 && hasPlainTrailingLambdaEnding(body, afterCallOffset)
    return cleanEnding && handler != null && presentsRecoveryNotice(handler)
}

/**
 * Requires the launcher call to end with a plain, unlabeled, unannotated `{ ... }` trailing lambda
 * (or end of statement) with no chained replacement (`.`, `?.`, `?:`, `!!`, `as`, or same-line infix).
 */
private fun hasPlainTrailingLambdaEnding(
    body: String,
    afterParensIndex: Int,
): Boolean {
    var cursor = skipWhitespace(body, afterParensIndex)
    if (cursor < body.length && body[cursor] == '{') {
        var depth = 1
        cursor += 1
        while (cursor < body.length && depth > 0) {
            when (body[cursor]) {
                '{' -> depth += 1
                '}' -> depth -= 1
            }
            cursor += 1
        }
    }
    var sameLine = cursor
    while (sameLine < body.length && (body[sameLine] == ' ' || body[sameLine] == '\t')) sameLine += 1
    val endsLineCleanly = sameLine >= body.length || body[sameLine] in "\n\r;}"
    val nextNonWhitespace = skipWhitespace(body, cursor)
    val remainder = if (nextNonWhitespace < body.length) body.substring(nextNonWhitespace) else ""
    return endsLineCleanly && !CHAIN_AFTER_LAUNCHER.containsMatchIn(remainder)
}

/** Returns true when [expression] is a direct `{ appState.present(R.string.<id>) }` lambda. */
private fun presentsRecoveryNotice(expression: String): Boolean = DIRECT_PRESENT_LAMBDA.matches(expression.trim())

internal val ROUTE_BYPASS_FIXTURES =
    listOf(
        "val routes = ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher\n" +
            "        .let { locationPermissionLauncher },\n" +
            ")\nConversationBottomBarSlot(routes)",
        "val routes = ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ").copy(documentPicker = locationPermissionLauncher)\nConversationBottomBarSlot(routes)",
        "val routes = (ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ")).copy(documentPicker = locationPermissionLauncher)\nConversationBottomBarSlot(routes)",
        "val routes = run { ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ") }.copy(documentPicker = locationPermissionLauncher)\nConversationBottomBarSlot(routes)",
        "val routes = ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ")\nConversationBottomBarSlot(routes.copy(documentPicker = locationPermissionLauncher))",
        "val routes = ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ")\nConversationBottomBarSlot((routes).copy(documentPicker = locationPermissionLauncher))",
        "val routes = ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ")\nConversationBottomBarSlot(run { routes }.copy(documentPicker = locationPermissionLauncher))",
        "val routes = ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ")\nConversationBottomBarSlot(with(routes) { copy(documentPicker = locationPermissionLauncher) })",
        "val routes = ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ")\nval forwarded = routes\n" +
            "ConversationBottomBarSlot(forwarded.copy(documentPicker = locationPermissionLauncher))",
        "val routes = ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ")\nval forwarded = routes\n" +
            "forwarded.copy(documentPicker = locationPermissionLauncher).let { routes ->\n" +
            "    ConversationBottomBarSlot(routes)\n" +
            "}",
        "val routes = ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ")\nval forwarded = routes\n" +
            "forwarded.copy(documentPicker = locationPermissionLauncher).let { routes ->\n" +
            "    ConversationBottomBarSlot(routes = routes)\n" +
            "}",
        "val routes = ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ")\nfun shadow(routes: ConversationComposerRoutes) { ConversationBottomBarSlot(routes) }\n" +
            "shadow(routes.copy(documentPicker = locationPermissionLauncher))",
        "internal fun ConversationBottomBarSlot(routes: ConversationComposerRoutes) {}\n" +
            "val routes = ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ")\nfun ConversationComposerRoutes.swapped() = copy(documentPicker = locationPermission)\n" +
            "fun ConversationBottomBarSlot(routes: ConversationComposerRoutes) = " +
            "{ ConversationBottomBarSlot(routes) }\n" +
            "val bar = routes.swapped().let(::ConversationBottomBarSlot)",
    )

internal val DIRECT_ROUTE_POSITIVE_FIXTURES =
    listOf(
        "val routes = ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ")\nConversationBottomBarSlot(routes)",
        "val routes = ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ")\nConversationBottomBarSlot(routes = routes)",
    )

internal val SILENT_HANDLER_FIXTURES =
    listOf(
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { }) {}",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { -> }) {}",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { /* outer /* inner */ */ }) {}",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = ({ })) {}",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = ({ -> })) {}",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = ({ /* outer /* inner */ */ })) {}",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = silent@{ }) {}",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { Unit }) {}",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = ({ Unit }).also { " +
            "appState.present(R.string.contact_picker_unavailable) }) {}",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { if (false) " +
            "appState.present(R.string.contact_picker_unavailable) }) {}",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { lazy { " +
            "appState.present(R.string.contact_picker_unavailable) } }) {}",
        "// val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {}\n" +
            "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = {}) {}",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { /* ( */ }) {}\n" +
            "val locationPermissionLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { /* ) */ " +
            "appState.present(R.string.location_permission_denied) }) {}",
        "if (false) { val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {} }\n" +
            "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { Unit }) {}",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {}" +
            ".takeIf { true } ?: rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { Unit }) {}",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {}" +
            ".takeIf { false } ?: rememberOriginGuardedResultLauncher<Unit, Uri?>(" +
            "a, b, c, onLaunchUnavailable = { Unit }) {}",
        "if (false) { val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {} }\n" +
            "val `contactPickerLauncher` = OriginGuardedResultLauncher<Unit> { }",
        "if (false) { val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {} }\n" +
            "val (contactPickerLauncher) = listOf(Unit)",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {}\n" +
            "val bypass = OriginGuardedResultLauncher<Array<String>> { }",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {}\n" +
            "val bypass = OriginGuardedResultLauncher<Array<String>>({ })",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {}\n" +
            "val bypass = `OriginGuardedResultLauncher`<Array<String>> { }",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {}\n" +
            "val(contactPickerLauncher) = listOf(otherLauncher)",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {}\n" +
            "val (cb: () -> Unit, contactPickerLauncher) = callback to otherLauncher",
        "if (false) { val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {} }\n" +
            "val (`step 1)`, contactPickerLauncher) = 1 to otherLauncher",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) " +
            "picked@{ }.takeIf { false } ?: otherLauncher",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) " +
            "résultat@{ }.takeIf { false } ?: otherLauncher",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) " +
            "@Suppress(\"DEPRECATION\") picked@{ }.takeIf { false } ?: otherLauncher",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {}\n" +
            "val routed = contactPickerLauncher.takeIf { false } ?: OriginGuardedResultLauncher<Unit> { }",
        "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {}\n" +
            "val routed = object : OriginGuardedResultLauncher<Unit> { override fun launch(input: Unit) = Unit }",
        "import dev.ipf.whitenoise.android.ui.conversation.media.`OriginGuardedResultLauncher` as Raw\n" +
            "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {}\n" +
            "val routed = Raw<Unit> { }",
        "import dev.ipf.whitenoise.android.ui.conversation.media./*picker*/OriginGuardedResultLauncher as Raw\n" +
            "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {}\n" +
            "val routed = Raw<Unit> { }",
        "import dev.ipf.whitenoise.android.ui.conversation.media.OriginGuardedResultLauncher /* picker\n" +
            "*/ as Raw\n" +
            "val contactPickerLauncher = rememberOriginGuardedResultLauncher(" +
            "a, b, c, onLaunchUnavailable = { appState.present(R.string.contact_picker_unavailable) }) {}\n" +
            "val routed = Raw<Unit> { }",
    )
