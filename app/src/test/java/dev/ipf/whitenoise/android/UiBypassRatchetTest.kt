package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Stops new raw UI primitives from creeping back in next to the shared components and theme tokens.
 * For every Kotlin file under `ui/`, counts each pattern in [UiBypassRule] and compares it with the
 * checked-in `ui-bypass/baseline.txt` (one `path|rule=count,...` line per file, sorted, zero counts
 * omitted). A count may only go down; it is not forced down, so parallel changes do not conflict.
 * The shared wrapper and theme files that own a primitive are exempt for that rule.
 */
class UiBypassRatchetTest {
    @Test
    fun rawUiPrimitivesOnlyShrink() {
        val actual = currentCounts()
        proposedBaselineFile().apply { parentFile.mkdirs() }.writeText(render(actual))
        val baseline = readBaseline()
        val failures =
            actual.entries.sortedBy { it.key }.flatMap { (path, counts) ->
                counts.entries.sortedBy { it.key.name }.mapNotNull { (rule, have) ->
                    val limit = baseline[path]?.get(rule) ?: 0
                    if (have > limit) "$path: $have x ${rule.label} (baseline $limit). ${rule.useInstead}" else null
                }
            }
        assertTrue(report(failures), failures.isEmpty())
    }

    /** Raw corner dimensions count once per shape, including mixed token and literal arguments. */
    @Test
    fun roundedShapeFlagsRawNonUniformCorners() {
        val rule = UiBypassRule.ROUNDED_SHAPE
        assertEquals(1, rule.countIn("RoundedCornerShape(16.dp)"))
        assertEquals(1, rule.countIn("AbsoluteRoundedCornerShape(16.dp)"))
        assertEquals(1, rule.countIn("RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)"))
        assertEquals(1, rule.countIn("RoundedCornerShape(\ntopStart = Radii.lg,\nbottomEnd = 12.dp,\n)"))
        assertEquals(1, rule.countIn("RoundedCornerShape(topStart = 16f.dp, topEnd = (Radii.lg))"))
        assertEquals(1, rule.countIn("RoundedCornerShape(topStart = Radii.lg, bottomEnd = 1_6.dp)"))
        assertEquals(0, rule.countIn("RoundedCornerShape(topStart = Radii.lg, bottomEnd = Radii.md)"))
        assertEquals(0, rule.countIn("RoundedCornerShape(topStart = Radii.lg, // 16.dp\nbottomEnd = Radii.md)"))
        assertEquals(0, rule.countIn("RoundedCornerShape(percent = 50).let { 16.dp }"))
    }

    /** Keep the audited layouts on the 4 dp grid while allowing the small stroke and detail sizes. */
    @Test
    fun auditedSpacingHotspotsStayOnGrid() {
        val ui = appModuleFile("src/main/java/dev/ipf/whitenoise/android/ui")
        val failures =
            GRID_AUDITED_FILES.flatMap { path ->
                val code = stripComments(ui.resolve(path).readText())
                DP_LITERAL
                    .findAll(code)
                    .mapNotNull { match ->
                        val size = match.groupValues[1].toDouble()
                        if (size in SUB_GRID_SIZES || size % 4 == 0.0) null else "$path: ${match.value}"
                    }.toList()
            }
        assertTrue("Use shared spacing or size tokens:\n" + failures.joinToString("\n"), failures.isEmpty())
    }

    private fun report(failures: List<String>): String =
        failures.joinToString("\n", prefix = "$HEADER\n") { "- $it" } +
            "\nThe baseline (app/src/test/resources/ui-bypass/baseline.txt) may only shrink. Replace the " +
            "flagged code with the shared component or token above. Never raise a number or add a line. " +
            "When you remove bypasses, lower the numbers in the same change: the test writes the current " +
            "counts to app/build/ui-bypass/baseline.proposed.txt, copy that over the baseline once it is " +
            "no higher anywhere."

    private fun render(actual: Map<String, Map<UiBypassRule, Int>>): String =
        actual.toSortedMap().entries.joinToString("") { (path, counts) ->
            "$path|" + counts.entries.sortedBy { it.key.name }.joinToString(",") { "${it.key.name}=${it.value}" } + "\n"
        }

    private fun repoFile(path: String): File = File(invariantGateRepositoryRoot(), path)

    private fun proposedBaselineFile(): File = repoFile("app/build/ui-bypass/baseline.proposed.txt")

    private fun baselineFile(): File = repoFile("app/src/test/resources/ui-bypass/baseline.txt")

    private fun readBaseline(): Map<String, Map<UiBypassRule, Int>> =
        baselineFile()
            .readLines()
            .filter { it.isNotBlank() }
            .associate { line ->
                val (path, counts) = line.split('|', limit = 2)
                path to
                    counts.split(',').associate {
                        val (rule, n) = it.split('=')
                        UiBypassRule.valueOf(rule) to n.toInt()
                    }
            }

    private fun currentCounts(): Map<String, Map<UiBypassRule, Int>> {
        val root = appModuleFile("src/main/java")
        return root
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.relativeTo(root).invariantSeparatorsPath to it }
            .filter { (path, _) -> "/android/ui/" in path }
            .mapNotNull { (path, file) ->
                val source = file.readText()
                val code = stripComments(source)
                val counts =
                    UiBypassRule.entries
                        .filterNot { rule -> rule.isExempt(path) }
                        .associateWith { rule ->
                            val content = if (rule == UiBypassRule.ROUNDED_SHAPE) source else code
                            rule.countIn(content)
                        }.filterValues { it > 0 }
                if (counts.isEmpty()) null else path to counts
            }.toMap()
    }

    private fun stripComments(source: String): String =
        source.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("""(?m)^\s*//.*$"""), "")

    private companion object {
        val GRID_AUDITED_FILES =
            listOf(
                "MarkdownRenderer.kt",
                "conversation/composer/VoiceRecordingStrip.kt",
                "conversation/media/FileBubbleContent.kt",
                "group/DisappearingTimerSheet.kt",
            )
        val DP_LITERAL = Regex("""(?<![\w.])(\d+(?:\.\d+)?)\.dp\b""")
        val SUB_GRID_SIZES = setOf(0.0, 1.0, 2.0)

        const val HEADER = "UI bypass ratchet (docs/code-structure.md): raw primitives bypass shared components."
    }
}

private const val UI_THEME = "/android/ui/theme/"
private const val UI_COMMON = "/android/ui/common/"

/** A raw primitive, how to count it, which files own it, and what to use instead. */
internal enum class UiBypassRule(
    val label: String,
    regex: String,
    val useInstead: String,
    private val ownerFiles: Set<String> = emptySet(),
) {
    BOTTOM_SHEET(
        "ModalBottomSheet(",
        """\bModalBottomSheet\(""",
        "Use the shared sheet in ui/common/WhiteNoiseSheets.kt.",
        setOf("${UI_COMMON}WhiteNoiseSheets.kt"),
    ),
    ALERT_DIALOG(
        "AlertDialog(",
        """\bAlertDialog\s*\(""",
        "Use WhiteNoiseAlertDialog for the shared surface and AMOLED outline.",
        setOf("${UI_COMMON}AnimatedAlertDialog.kt"),
    ),
    FILTER_CHIP(
        "FilterChip(",
        """\bFilterChip\s*\(""",
        "Use WhiteNoiseFilterChip for the shared selection shape and contrast.",
        setOf("${UI_COMMON}WhiteNoiseFilterChip.kt"),
    ),
    DIALOG(
        "Dialog(",
        """(?<![A-Za-z])Dialog\(""",
        "Use WhiteNoiseAlertDialog or ConfirmDialog for an alert, or PlaybackDialog for a full-screen task " +
            "(docs/ui-patterns.md, other interaction types).",
        setOf("/android/ui/conversation/PlaybackDialog.kt"),
    ),
    TOP_BAR(
        "TopAppBar(",
        """\b(?:CenterAlignedTopAppBar|MediumTopAppBar|LargeTopAppBar|TopAppBar)\(""",
        "Use WhiteNoiseTopBar from ui/common/WhiteNoiseTopBar.kt.",
        setOf("${UI_COMMON}WhiteNoiseTopBar.kt"),
    ),
    SCAFFOLD(
        "Scaffold(",
        """\bScaffold\(""",
        "Use the screen scaffold in ui/common/WhiteNoiseScaffold.kt.",
        setOf("${UI_COMMON}WhiteNoiseScaffold.kt"),
    ),
    TOAST(
        "Toast.makeText",
        """\bToast\.makeText""",
        "Show feedback through the in-app snackbar or transient presenter, not a system Toast.",
    ),
    DIVIDER(
        "HorizontalDivider(",
        """\bHorizontalDivider\(""",
        "Use AppDivider from ui/common/AppDivider.kt.",
        setOf("${UI_COMMON}AppDivider.kt"),
    ),
    TEXT_FIELD(
        "TextField(",
        """(?<![A-Za-z])(?:Outlined)?TextField\(""",
        "Use WhiteNoiseTextField (ui/common/WhiteNoiseTextField.kt) or ProseTextField.",
        setOf("${UI_COMMON}WhiteNoiseTextField.kt", "${UI_COMMON}ProseTextField.kt"),
    ),
    ROUNDED_SHAPE(
        "RoundedCornerShape with raw dp",
        """\b(?:Absolute)?RoundedCornerShape\s*\(""",
        "Use a Radii token (RoundedCornerShape(Radii.md)) or a MaterialTheme.shapes role.",
    ),
    RAW_COLOR(
        "Color(0x",
        """\bColor\(0x""",
        "Use a MaterialTheme.colorScheme role or MaterialTheme.statusColors; new palette values go in ui/theme.",
    ),
    MENU(
        "AnimatedDropdownMenu( / DropdownMenu(",
        """\b(?:AnimatedDropdownMenu|DropdownMenu)\(""",
        "Use WhiteNoiseDropdownMenu for toolbar and row menus, or WhiteNoiseAnchoredMenu for a held row " +
            "(docs/ui-patterns.md, item menus and toolbar menus).",
        setOf(
            "${UI_COMMON}WhiteNoiseMenus.kt",
            "/android/ui/design/AnimatedDropdownMenu.kt",
        ),
    ),
    CHECKBOX(
        "Checkbox( / TriStateCheckbox(",
        """(?<![A-Za-z])(?:TriState)?Checkbox\(""",
        "Mark a selectable list row with WhiteNoiseSelectionCheckbox from ui/common/WhiteNoiseSelection.kt, at the " +
            "start of the row (PersonRow selectionIndicator, ChatPickerRow).",
        setOf("${UI_COMMON}WhiteNoiseSelection.kt"),
    ),
    FONT_SIZE(
        "fontSize =",
        """\bfontSize\s*=""",
        "Use a MaterialTheme.typography style; adjust it with copy() only when no style fits.",
    ),
    ;

    private val pattern = Regex(regex)

    /** Counts one bypass per call, examining a rounded shape's complete argument list. */
    fun countIn(source: String): Int {
        if (this != ROUNDED_SHAPE) return pattern.findAll(source).count()
        val code = KotlinTrivia.replace(source, " ")
        return pattern.findAll(code).count { call ->
            RawCornerDp.containsMatchIn(
                code.kotlinBlockFrom(call.range.last, "rounded shape arguments", opening = '(', closing = ')'),
            )
        }
    }

    fun isExempt(path: String): Boolean = UI_THEME in path || ownerFiles.any { path.endsWith(it) }
}

private val KotlinTrivia =
    Regex(
        "\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|" +
            """//[^\r\n]*|/\*[\s\S]*?\*/""",
    )

private val RawCornerDp =
    Regex(
        """(?<![\w.])(?:0[xX][0-9a-fA-F_]+|0[bB][01_]+|""" +
            """\d[\d_]*(?:\.\d[\d_]*)?(?:[eE][+-]?\d[\d_]*)?[fF]?)\s*\.\s*dp\b""",
    )
