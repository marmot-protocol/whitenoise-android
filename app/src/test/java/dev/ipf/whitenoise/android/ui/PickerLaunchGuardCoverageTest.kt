package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.ui.conversation.PeerKeyCoverageSourceScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #6392: a launcher bound to a picker or activity contract must never crash the screen when the device has no app
 * that can answer it. The scan checks direct calls on the name the launcher was registered to, which is how every
 * production screen launches one. Every such `launch(` sits inside `runCatching`, a `try` that catches
 * `ActivityNotFoundException` or a supertype, or a call to a [DELEGATED_GUARDS] wrapper that does, with no lambda in
 * between that could run after the guard returns. Permission requests are out of scope, because they never look for
 * a picker app. Sites that use `launchOrElse` or a helper built on it call no raw `launch(` on the launcher, and
 * `ActivityResultLaunchTest` proves that helper's guard.
 */
class PickerLaunchGuardCoverageTest {
    /** Every production picker or activity-contract launch handles a missing activity instead of crashing. */
    @Test
    fun everyPickerAndActivityContractLaunchHandlesAMissingActivity() {
        val root = appModuleFile("src")
        val violations =
            PeerKeyCoverageSourceScanner.appProductionKotlinFiles().flatMap { file ->
                val path = file.relativeTo(root).invariantSeparatorsPath
                LaunchGuardScanner.unguardedLaunches(file.readText(), DELEGATED_GUARDS.keys).map { "$path: $it" }
            }
        assertTrue("Unguarded picker or activity launches:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    /** Each wrapper that a launch may delegate its guard to really runs its launch lambda inside a guard. */
    @Test
    fun delegatedGuardWrappersRunTheirLaunchInsideAGuard() {
        val sources = PeerKeyCoverageSourceScanner.appProductionKotlinFiles().map { it.readText() }
        DELEGATED_GUARDS.forEach { (wrapper, guard) ->
            val wrapperBody = sources.single { "fun $wrapper(" in it }.functionBody(wrapper)
            assertTrue("$wrapper must hand its launch to $guard", wrapper == guard || "$guard(" in wrapperBody)
            val guardSource = sources.single { "fun $guard(" in it }.functionBody(guard)
            val guardBody = PeerKeyCoverageSourceScanner.stripCommentsAndStrings(guardSource)
            val launches = BARE_LAUNCH.findAll(guardBody).toList()
            assertTrue("$guard must call its launch lambda", launches.isNotEmpty())
            launches.forEach { call ->
                assertTrue("$guard must guard its launch", LaunchGuardScanner.isGuarded(guardBody, call.range.first))
            }
        }
    }

    /** The scanner rejects unguarded and permission-mislabelled sites and accepts every guarded form. */
    @Test
    fun scannerFlagsUnguardedLaunchesAndAcceptsGuardedOnes() {
        val unguarded =
            listOf(
                "$PICKER fun f() { photos.launch(request) }",
                "$PICKER fun f() { photos\n    .launch(request) }",
                "$DOCUMENTS fun f() { files.launch(arrayOf(\"image/*\")) }",
                "$KEYED_PICKER fun f() { photos.launch(request) }",
                "$PICKER fun f() { try { photos.launch(request) } catch (_: SecurityException) { } }",
                "$PICKER fun f() { scope.launch { photos.launch(request) } }",
                "$PICKER fun f() { wrapper(launch = { photos.launch(request) }) }",
                "$PICKER fun f() { runCatching { Button(onClick = { photos.launch(request) }) } }",
                "$PICKER fun f() { try { item.also { photos.launch(request) } } catch (_: Exception) { } }",
            )
        unguarded.forEach { sample ->
            assertEquals("Expected one violation for: $sample", 1, LaunchGuardScanner.unguardedLaunches(sample).size)
        }
        val guarded =
            listOf(
                "$PICKER fun f() { runCatching { photos.launch(request) } }",
                "$PICKER fun f() { try { photos.launch(request) } catch (_: ActivityNotFoundException) { } }",
                "$PICKER fun f() { try { photos.launch(r) } catch (_: IOException) { } catch (_: Exception) { } }",
                "$PICKER fun f() { try { if (a) { photos.launch(r) } else { } } catch (_: RuntimeException) { } }",
                "$PICKER fun f() { try { when (a) { 1 -> { photos.launch(r) } } } catch (_: Throwable) { } }",
                "$PICKER fun f() { Button(onClick = { runCatching { photos.launch(request) } }) }",
                "$PICKER fun f() { photos.launchOrElse(request) { notify() } }",
                "$PICKER fun f() { /* photos.launch(request) /* nested */ */\n val s = \"photos.launch(request)\" }",
                "$PERMISSION fun f() { permission.launch(Manifest.permission.CAMERA) }",
                "$PICKER fun f() { scope.launch { work() } }",
            )
        guarded.forEach { sample ->
            assertTrue("Expected no violation for: $sample", LaunchGuardScanner.unguardedLaunches(sample).isEmpty())
        }
        val delegated = "$PICKER fun f() { wrapper(launch = { photos.launch(request) }) }"
        assertTrue(LaunchGuardScanner.unguardedLaunches(delegated, setOf("wrapper")).isEmpty())
        val trailing = "$PICKER fun f() { wrapper(state) { photos.launch(it) } }"
        assertTrue(LaunchGuardScanner.unguardedLaunches(trailing, setOf("wrapper")).isEmpty())
    }

    private companion object {
        /**
         * Wrappers that receive a launch lambda, mapped to the function that runs it inside a guard: the
         * folder picker, the save-as document picker and the dictation provider's activity.
         */
        val DELEGATED_GUARDS =
            mapOf(
                "launchDocumentTreePicker" to "launchDocumentTreePicker",
                "requestDocumentDestination" to "launchDocumentDestination",
                "dictationProviderActivityLaunchEffect" to "dictationProviderActivityLaunchEffect",
            )
        val BARE_LAUNCH = Regex("""(?<![\w.])launch\s*\(""")
        const val PICKER =
            "val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { }\n"
        const val KEYED_PICKER =
            "val photos =\n key(owner) {\n rememberLauncherForActivityResult(PickVisualMedia()) { }\n }\n"
        const val DOCUMENTS = "val files = registerForActivityResult(ActivityResultContracts.OpenDocument()) { }\n"
        const val PERMISSION =
            "val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }\n"
    }
}

/** Finds `launch(` calls on picker or activity-contract launchers that nothing guards against a missing activity. */
internal object LaunchGuardScanner {
    private val LAUNCHER =
        Regex(
            """\b(\w+)\s*=\s*(?:key\([^)]*\)\s*\{\s*)?""" +
                """(?:rememberLauncherForActivityResult|registerForActivityResult)\s*\(\s*([\w.]+)""",
        )
    private val PERMISSION_CONTRACT = Regex("""\bRequest(?:Multiple)?Permissions?$""")
    private val CATCH = Regex("""catch\s*\(\s*\w+\s*:\s*([\w.]+)\s*\)\s*\{""")
    private val GUARDING_CATCHES = setOf("ActivityNotFoundException", "RuntimeException", "Exception", "Throwable")

    /** Blocks that run in place, unlike a lambda, so a guard outside them still covers a launch inside. */
    private val IN_PLACE_BLOCKS = setOf("if", "else", "when", "for", "while", "do", "try", "catch", "finally")

    /** Each unguarded `launch(` on a picker or activity-contract launcher in [source], named by its launcher. */
    fun unguardedLaunches(
        source: String,
        delegatingWrappers: Set<String> = emptySet(),
    ): List<String> {
        val code = PeerKeyCoverageSourceScanner.stripCommentsAndStrings(source)
        val launchers =
            LAUNCHER
                .findAll(code)
                .filterNot { PERMISSION_CONTRACT.containsMatchIn(it.groupValues[2]) }
                .map { it.groupValues[1] }
                .toSet()
        return launchers.flatMap { name ->
            Regex("""\b${Regex.escape(name)}\s*\.\s*launch\s*\(""")
                .findAll(code)
                .filterNot { isGuarded(code, it.range.first, delegatingWrappers) }
                .map { "$name.launch( after \"${codeBefore(code, it.range.first)}\"" }
                .toList()
        }
    }

    /**
     * Whether the call at [index] sits in `runCatching`, a guarding `try` or a call to one of [wrappers]. The walk
     * goes outward and stops at the first lambda that is not a wrapper's argument, since that lambda may run after
     * any guard around it has returned.
     */
    fun isGuarded(
        code: String,
        index: Int,
        wrappers: Set<String> = emptySet(),
    ): Boolean {
        val openers = enclosingOpeners(code, index).asReversed()
        return openers.withIndex().firstNotNullOfOrNull { (depth, opener) ->
            guardVerdict(code, opener, openers.getOrNull(depth + 1), wrappers)
        } ?: false
    }

    /**
     * What the opener at [opener] means for a launch inside it: `true` when it guards the launch, `false` when it is
     * a lambda that may run after any guard further out has returned (unless [outer] passes it to a wrapper), and
     * `null` when it runs in place and the walk continues outward.
     */
    private fun guardVerdict(
        code: String,
        opener: Int,
        outer: Int?,
        wrappers: Set<String>,
    ): Boolean? {
        val owner = ownerOf(code, opener)
        val block = code[opener] == '{'
        return when {
            block && owner == "runCatching" -> true
            block && owner == "try" && catchesMissingActivity(code, matchingClose(code, opener)) -> true
            owner in wrappers -> true
            block && owner !in IN_PLACE_BLOCKS && !isWhenBranch(code, opener) ->
                outer != null && code[outer] == '(' && ownerOf(code, outer) in wrappers
            else -> null
        }
    }

    /** Offsets of the unclosed `{` and `(` that enclose [index], outermost first. */
    private fun enclosingOpeners(
        code: String,
        index: Int,
    ): List<Int> {
        val stack = ArrayDeque<Int>()
        for (at in 0 until index) {
            when (code[at]) {
                '{', '(' -> stack.addLast(at)
                '}', ')' -> stack.removeLastOrNull()
            }
        }
        return stack.toList()
    }

    /** Up to [CONTEXT] characters of [code] before [index] on one line, to locate a reported call. */
    private fun codeBefore(
        code: String,
        index: Int,
    ): String = code.substring(maxOf(0, index - CONTEXT), index).replace(WHITESPACE, " ").trim()

    /** Whether the block opened at [opener] is a `when` branch body, `-> {`, which runs in place. */
    private fun isWhenBranch(
        code: String,
        opener: Int,
    ): Boolean = code.substring(0, opener).trimEnd().endsWith("->")

    /** The keyword or function name that owns the block or argument list opened at [opener]. */
    private fun ownerOf(
        code: String,
        opener: Int,
    ): String {
        var at = lastNonBlankBefore(code, opener)
        if (at >= 0 && code[at] == ')' && code[opener] == '{') {
            // A trailing lambda or a control block belongs to the name before the parentheses just ahead of it.
            at = lastNonBlankBefore(code, openingParenOf(code, at))
        }
        val end = at + 1
        while (at >= 0 && (code[at].isLetterOrDigit() || code[at] == '_')) at--
        return code.substring(at + 1, end)
    }

    /** The offset of the last non-whitespace character of [code] before [index], or -1 when there is none. */
    private fun lastNonBlankBefore(
        code: String,
        index: Int,
    ): Int {
        var at = index - 1
        while (at >= 0 && code[at].isWhitespace()) at--
        return at
    }

    /** The offset of the `(` that opens the argument list closed by the `)` at [close]. */
    private fun openingParenOf(
        code: String,
        close: Int,
    ): Int {
        var depth = 0
        for (at in close downTo 0) {
            if (code[at] == ')') depth++
            if (code[at] == '(' && --depth == 0) return at
        }
        return 0
    }

    /** Whether the catch clauses after the `try` block that closes at [tryClose] handle a missing activity. */
    private fun catchesMissingActivity(
        code: String,
        tryClose: Int,
    ): Boolean {
        var at = tryClose + 1
        while (true) {
            while (at < code.length && code[at].isWhitespace()) at++
            val clause = CATCH.matchAt(code, at) ?: return false
            if (clause.groupValues[1].substringAfterLast('.') in GUARDING_CATCHES) return true
            at = matchingClose(code, clause.range.last) + 1
        }
    }

    /** The offset of the `}` that closes the `{` at [open]. */
    private fun matchingClose(
        code: String,
        open: Int,
    ): Int {
        var depth = 0
        for (at in open until code.length) {
            if (code[at] == '{') depth++
            if (code[at] == '}' && --depth == 0) return at
        }
        return code.length - 1
    }

    private const val CONTEXT = 60
    private val WHITESPACE = Regex("""\s+""")
}
