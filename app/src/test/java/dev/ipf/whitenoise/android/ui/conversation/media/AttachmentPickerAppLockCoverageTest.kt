package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import dev.ipf.whitenoise.android.mainMotionSource
import dev.ipf.whitenoise.android.propertyInitializerCall
import dev.ipf.whitenoise.android.ui.common.blankCommentsAndStrings
import dev.ipf.whitenoise.android.ui.common.topLevelNamedArguments
import dev.ipf.whitenoise.android.ui.conversation.share.PickContactPhoneRow
import dev.ipf.whitenoise.android.ui.navigation.rememberProtectedShellSavedState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Runs the conversation's photo, document and contact launchers through the protected shell's lock
 * disposal. An accepted selection reaches its original account/chat exactly once, never another one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentPickerAppLockCoverageTest {
    @get:Rule val composeRule = createComposeRule()

    /** Ensures every conversation picker uses [rememberOriginGuardedResultLauncher] with a live recovery handler. */
    @Test
    fun conversationPickersShareTheOriginGuardedLauncher() {
        val source = mainMotionSource("ui/conversation/ConversationScreen.kt")
        val launchers =
            listOf(
                "imagePickerLauncher",
                "cameraPermissionLauncher",
                "contactPickerLauncher",
                "locationPermissionLauncher",
                "documentPickerLauncher",
            )
        assertTrue(
            "ConversationScreen must bind exactly ${launchers.size} guarded launchers with direct recovery notices",
            allGuardedLaunchersHaveRecovery(source, launchers),
        )
        val expectedRouteBindings =
            mapOf(
                "imagePicker" to "imagePickerLauncher",
                "cameraPermission" to "cameraPermissionLauncher",
                "documentPicker" to "documentPickerLauncher",
                "contactPicker" to "contactPickerLauncher",
                "locationPermission" to "locationPermissionLauncher",
            )
        assertTrue(
            "ConversationComposerRoutes must wire every picker field directly with no copy/chain override",
            composerRoutesWireLaunchersDirectly(source, expectedRouteBindings),
        )
        ROUTE_BYPASS_FIXTURES.forEach { badRouteSource ->
            assertFalse(
                "negative route fixture must reject chained or copied route override: $badRouteSource",
                composerRoutesWireLaunchersDirectly(
                    badRouteSource,
                    mapOf("documentPicker" to "documentPickerLauncher"),
                ),
            )
        }
        SILENT_HANDLER_FIXTURES.forEach { badSource ->
            assertFalse(
                "negative fixture must reject silent, duplicate, or fallback handler: $badSource",
                allGuardedLaunchersHaveRecovery(badSource, listOf("contactPickerLauncher")),
            )
        }
        assertTrue("a full shelf must explain a refused capture", "onRejected =" in source)
    }

    /** Missing contact picker notifies recovery, clears the failed origin, and lets a later launch succeed. */
    @Test fun missingContactPickerRecoversAndAcceptsLaterLaunch() = contacts().exerciseMissingHandlerThenSuccess()

    /** Missing photo picker notifies recovery, clears the failed origin, and lets a later launch succeed. */
    @Test fun missingPhotoPickerRecoversAndAcceptsLaterLaunch() = photos().exerciseMissingHandlerThenSuccess()

    /** Missing document picker notifies recovery, clears the failed origin, and lets a later launch succeed. */
    @Test fun missingDocumentPickerRecoversAndAcceptsLaterLaunch() = documents().exerciseMissingHandlerThenSuccess()

    /** A photo selection accepted before lock disposal reaches its chat once after unlock. */
    @Test fun photoResultBeforeLockAttachesOnce() = photos().exercise(PickerOrdering.BeforeLock)

    /** A photo selection delivered while locked waits for unlock and attaches once. */
    @Test fun photoResultWhileLockedAttachesOnce() = photos().exercise(PickerOrdering.WhileLocked)

    /** A photo selection survives saved-state restoration while locked. */
    @Test fun photoResultAfterRestoreAttachesOnce() = photos().exercise(PickerOrdering.RestoredWhileLocked)

    /** A photo selection after a locked account change is not attached to the new account. */
    @Test fun photoResultAfterAccountChangeIsDropped() = photos().exercise(PickerOrdering.AccountChanged)

    /** A photo selection after the screen moved to another chat is not attached there. */
    @Test fun photoResultAfterChatChangeIsDropped() = photos().exercise(PickerOrdering.ChatChanged)

    /** A document selection delivered while locked waits for unlock and attaches once. */
    @Test fun documentResultWhileLockedAttachesOnce() = documents().exercise(PickerOrdering.WhileLocked)

    /** A document selection survives saved-state restoration while locked. */
    @Test fun documentResultAfterRestoreAttachesOnce() = documents().exercise(PickerOrdering.RestoredWhileLocked)

    /** A document selection after a locked account change is not attached to the new account. */
    @Test fun documentResultAfterAccountChangeIsDropped() = documents().exercise(PickerOrdering.AccountChanged)

    /** A contact selection accepted before lock disposal reaches its chat once after unlock. */
    @Test fun contactResultBeforeLockAttachesOnce() = contacts().exercise(PickerOrdering.BeforeLock)

    /** A contact selection delivered while locked waits for unlock and attaches once. */
    @Test fun contactResultWhileLockedAttachesOnce() = contacts().exercise(PickerOrdering.WhileLocked)

    /** A contact selection after the screen moved to another chat is not attached there. */
    @Test fun contactResultAfterChatChangeIsDropped() = contacts().exercise(PickerOrdering.ChatChanged)

    /** Fixture exercising the multi-photo picker contract. */
    private fun photos() =
        PickerFixture(
            composeRule,
            ActivityResultContracts.PickMultipleVisualMedia(maxItems = 10),
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
            listOf(Uri.parse("content://fixture/photo/1")),
            listOf(Uri.parse("content://fixture/photo/2")),
        )

    /** Fixture exercising the multi-document picker contract. */
    private fun documents() =
        PickerFixture(
            composeRule,
            ActivityResultContracts.OpenMultipleDocuments(),
            arrayOf("*/*"),
            listOf(Uri.parse("content://fixture/document/1")),
            listOf(Uri.parse("content://fixture/document/2")),
        )

    /** Fixture exercising the contact phone-row picker contract. */
    private fun contacts() =
        PickerFixture(
            composeRule,
            PickContactPhoneRow(),
            Unit,
            Uri.parse("content://fixture/contact/1"),
            Uri.parse("content://fixture/contact/2"),
        )
}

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
private val ROUTES_TOKEN = Regex("""\broutes\b""")
private val ROUTES_CHAIN =
    Regex("""\broutes\s*(?:\.\s*(?:copy|let|run|also|apply|takeIf|takeUnless)\b|\?\.|\?:|!!|\bas\b)""")

/**
 * Verifies the single `val routes = ConversationComposerRoutes(...)` declaration wires [expectedBindings]
 * directly without wrapping, chaining, or copying `routes` at declaration or bar handoff.
 */
private fun composerRoutesWireLaunchersDirectly(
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
    val routesUsedDirectly =
        ROUTES_TOKEN.findAll(blanked).count() >= 2 &&
            countPropertyBindings(blanked, "routes") == 1 &&
            !ROUTES_CHAIN.containsMatchIn(blanked)
    return routesUsedDirectly &&
        !CHAIN_AFTER_LAUNCHER.containsMatchIn(trailing) &&
        expectedBindings.all { (field, launcherName) -> parsedArgs[field]?.trim() == launcherName }
}

private val ROUTE_BYPASS_FIXTURES =
    listOf(
        "val routes = ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher\n" +
            "        .let { locationPermissionLauncher },\n" +
            ")\nval used = routes",
        "val routes = ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ").copy(documentPicker = locationPermissionLauncher)\nval used = routes",
        "val routes = (ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ")).copy(documentPicker = locationPermissionLauncher)\nval used = routes",
        "val routes = run { ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ") }.copy(documentPicker = locationPermissionLauncher)\nval used = routes",
        "val routes = ConversationComposerRoutes(\n" +
            "    documentPicker = documentPickerLauncher,\n" +
            ")\nbar(routes.copy(documentPicker = locationPermissionLauncher))",
    )

/** Verifies every expected launcher is bound once via [rememberOriginGuardedResultLauncher] with recovery. */
private fun allGuardedLaunchersHaveRecovery(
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

private val SILENT_HANDLER_FIXTURES =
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

private val DIRECT_PRESENT_LAMBDA =
    Regex("""^\{\s*appState\s*\.\s*present\s*\(\s*R\s*\.\s*string\s*\.\s*[A-Za-z_]\w*\s*\)\s*\}$""")

/** Returns true when [expression] is a direct `{ appState.present(R.string.<id>) }` lambda. */
private fun presentsRecoveryNotice(expression: String): Boolean = DIRECT_PRESENT_LAMBDA.matches(expression.trim())

/** One lock/result ordering for a guarded picker request. */
internal enum class PickerOrdering {
    BeforeLock,
    WhileLocked,
    RestoredWhileLocked,
    AccountChanged,
    ChatChanged,
}

/** Mounts one guarded launcher under the protected-shell saved-state provider and a recording registry. */
private class PickerFixture<I, O>(
    private val composeRule: androidx.compose.ui.test.junit4.ComposeContentTestRule,
    private val contract: ActivityResultContract<I, O>,
    private val input: I,
    private val selection: O,
    private val retrySelection: O,
) {
    private val registry = PickerRegistry()
    private val restoration = StateRestorationTester(composeRule)
    private val locked = mutableStateOf(false)
    private val account = mutableStateOf("picker-account")
    private val chat = mutableStateOf("picker-chat")
    private var launcher: OriginGuardedResultLauncher<I>? = null
    private var accepted = emptyList<String>()
    private var unavailableCount = 0
    private var onUnavailableProbe: (() -> Unit)? = null
    private var composed = false

    /**
     * Proves a failed launch clears its pending origin *before* [onLaunchUnavailable] runs (by forcing
     * a real ActivityResultRegistry callback delivery inside recovery and right afterward), keeps a
     * re-entrant/later launch in another chat isolated, and accepts a distinct retry selection once.
     */
    fun exerciseMissingHandlerThenSuccess() {
        mount()
        // Seed two unanswered launches so ActivityResultRegistry.launchedKeys retains two entries even
        // after the failing launch removes its own key, ensuring dispatchResult truly invokes onResult.
        composeRule.runOnIdle {
            checkNotNull(launcher).launch(input)
            checkNotNull(launcher).launch(input)
        }
        var dispatchedInsideUnavailable = false
        onUnavailableProbe = {
            dispatchedInsideUnavailable = registry.dispatchResult(registry.requestCode, selection)
        }
        registry.failNextLaunches = 1
        composeRule.runOnIdle { checkNotNull(launcher).launch(input) }
        composeRule.runOnIdle {
            assertEquals("missing picker must invoke recovery notice once", 1, unavailableCount)
            assertTrue("registry must actually invoke onResult inside recovery probe", dispatchedInsideUnavailable)
            assertEquals(
                "origin must clear before onLaunchUnavailable so stray results drop",
                emptyList<String>(),
                accepted,
            )
        }
        onUnavailableProbe = null
        // A second stray platform delivery right after recovery must also invoke onResult and be dropped.
        var dispatchedAfterRecovery = false
        composeRule.runOnIdle {
            dispatchedAfterRecovery = registry.dispatchResult(registry.requestCode, selection)
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertTrue("registry must actually invoke onResult after recovery", dispatchedAfterRecovery)
            assertEquals(emptyList<String>(), accepted)
        }
        // Switch chats, recompose, and verify a subsequent launch succeeds with a fresh origin and distinct pick.
        composeRule.runOnIdle { chat.value = "other-chat" }
        composeRule.waitForIdle()
        composeRule.runOnIdle { checkNotNull(launcher).launch(input) }
        deliver(retrySelection)
        composeRule.runOnIdle {
            assertEquals(1, unavailableCount)
            assertEquals(listOf(retrySelection.toString()), accepted)
        }
    }

    /** Launches, applies [ordering], unlocks and checks the selection landed only at its origin, once. */
    fun exercise(ordering: PickerOrdering) {
        mount()
        composeRule.runOnIdle { checkNotNull(launcher).launch(input) }
        if (ordering == PickerOrdering.BeforeLock) deliver()
        setLocked(true)
        composeRule.runOnIdle { assertFalse("protected content must be uncomposed", composed) }
        if (ordering == PickerOrdering.RestoredWhileLocked) restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle {
            if (ordering == PickerOrdering.AccountChanged) account.value = "other-account"
            if (ordering == PickerOrdering.ChatChanged) chat.value = "other-chat"
        }
        if (ordering != PickerOrdering.BeforeLock) deliver()
        setLocked(false)
        val dropped = ordering == PickerOrdering.AccountChanged || ordering == PickerOrdering.ChatChanged
        val expected = if (dropped) emptyList() else listOf(selection.toString())
        composeRule.runOnIdle {
            assertTrue(composed)
            assertEquals(expected, accepted)
        }
        // A duplicate platform delivery cannot attach the selection a second time.
        deliver()
        composeRule.runOnIdle { assertEquals(expected, accepted) }
    }

    /** Composes the guarded launcher and its saved selection list under the lock gate. */
    private fun mount() {
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                val state = rememberProtectedShellSavedState("picker-account", 4, suspended = locked.value)
                if (!locked.value) {
                    state.holder.SaveableStateProvider(state.key) {
                        androidx.compose.runtime.DisposableEffect(Unit) {
                            composed = true
                            onDispose { composed = false }
                        }
                        var selections by rememberSaveable { mutableStateOf(emptyList<String>()) }
                        launcher =
                            rememberOriginGuardedResultLauncher(
                                contract,
                                "4:${account.value}:${chat.value}",
                                isCurrent = { account.value == "picker-account" },
                                onLaunchUnavailable = {
                                    unavailableCount += 1
                                    onUnavailableProbe?.invoke()
                                },
                            ) { result -> selections = selections + result.toString() }
                        accepted = selections
                    }
                }
            }
        }
    }

    /** Toggles the lock gate and waits for the protected subtree to follow. */
    private fun setLocked(value: Boolean) {
        composeRule.runOnIdle { locked.value = value }
        composeRule.waitForIdle()
    }

    /** Dispatches [value] through the recording registry and waits for Compose idle. */
    private fun deliver(value: O = selection) {
        composeRule.runOnIdle { registry.dispatchResult(registry.requestCode, value) }
        composeRule.waitForIdle()
    }
}

/** Records the last launched request code so a test can answer it like the platform does. */
private class PickerRegistry :
    ActivityResultRegistry(),
    ActivityResultRegistryOwner {
    override val activityResultRegistry: ActivityResultRegistry get() = this
    var requestCode = 0
    var failNextLaunches = 0

    /** Records [requestCode] and optionally simulates a missing platform picker handler. */
    override fun <I, O> onLaunch(
        requestCode: Int,
        contract: ActivityResultContract<I, O>,
        input: I,
        options: ActivityOptionsCompat?,
    ) {
        this.requestCode = requestCode
        if (failNextLaunches > 0) {
            failNextLaunches -= 1
            throw ActivityNotFoundException("No Activity found to handle $contract")
        }
    }
}
