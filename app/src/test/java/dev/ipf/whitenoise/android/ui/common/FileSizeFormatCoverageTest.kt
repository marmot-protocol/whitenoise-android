package dev.ipf.whitenoise.android.ui.common

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * UI code never spells a file size's unit itself: a stored size goes through [formatFileSize], Android's own formatter
 * that Manage storage also uses, and transfer progress through ICU, so digits and units follow the UI locale.
 */
class FileSizeFormatCoverageTest {
    /** No UI source holds a string literal that writes a size unit such as "MB", "KB" or "$bytes B". */
    @Test
    fun noUiSourceHardCodesASizeUnit() {
        val sources = uiSources()
        assertTrue("Expected the UI sources, found ${sources.size}", sources.size > MIN_UI_SOURCES)

        val violations =
            sources.flatMap { (path, text) -> hardCodedSizeUnits(text).map { "$path: $it" } }

        assertEquals(emptyList<String>(), violations)
    }

    /** The scan catches each form the replaced formatters used, and ignores words that only contain the letters. */
    @Test
    fun scanCatchesEveryHandWrittenUnitForm() {
        val violating =
            listOf(
                """String.format(Locale.ROOT, "%.1f MB", size)""",
                """String.format(java.util.Locale.US, "%.1f %s", size, "KB")""",
                """if (bytes < 1024) "${'$'}bytes B" else label""",
                """val units = listOf("KB", "MB", "GB")""",
                """val label = "${'$'}{size} MiB"""",
                """val label = "12 B"""",
            )
        violating.forEach { snippet -> assertTrue(snippet, hardCodedSizeUnits(snippet).isNotEmpty()) }

        val clean =
            listOf(
                """"Bytes received"""",
                """"ABBA"""",
                """"(?:${'$'}PLAINTEXT_NPUB)"""",
                "// 1 MB of comment",
                "/** \"1.1 GB · 88 attachments\". */",
            )
        clean.forEach { snippet -> assertEquals(snippet, emptyList<String>(), hardCodedSizeUnits(snippet)) }
    }

    /**
     * Static sizes come from Android's own formatter, the one Manage storage uses, and transfer progress takes its unit
     * names from ICU: neither spells a unit itself.
     */
    @Test
    fun formattersTakeTheirUnitsFromThePlatform() {
        val static = appModuleSource("$UI_ROOT/common/FileSizeFormatting.kt")
        val progress = appModuleSource("$UI_ROOT/conversation/media/AttachmentProgressSize.kt")

        assertTrue(static.contains("Formatter.formatShortFileSize(context, "))
        assertTrue(progress.functionBody("formatAttachmentProgressSize").contains(".unit(ProgressSizeUnits[unit])"))
        assertEquals(emptyList<String>(), hardCodedSizeUnits(static) + hardCodedSizeUnits(progress))
    }

    /** Every Kotlin file under `ui/`, keyed by its path below it. */
    private fun uiSources(): Map<String, String> {
        val root = appModuleFile(UI_ROOT)
        return root
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .associate { it.relativeTo(root).path to it.readText() }
    }

    /** String literals in [source] that write a size unit, ignoring comment and KDoc lines. */
    private fun hardCodedSizeUnits(source: String): List<String> =
        source
            .lineSequence()
            .map(String::trimStart)
            .filterNot { it.startsWith("//") || it.startsWith("/*") || it.startsWith("*") }
            .flatMap { line -> STRING_LITERAL.findAll(line).map { it.value } }
            .filter { literal -> SIZE_UNIT.containsMatchIn(literal) }
            .toList()

    private companion object {
        const val UI_ROOT = "src/main/java/dev/ipf/whitenoise/android/ui"
        const val MIN_UI_SOURCES = 1_000

        /** A double-quoted literal on one line, escapes included. */
        val STRING_LITERAL = Regex(""""(?:[^"\\]|\\.)*"""")

        /** A decimal or binary unit abbreviation, or a bare B after a number, or a space after a template. */
        val SIZE_UNIT = Regex("""\b[KkMGTPE]i?B\b|(?:\d ?|} ?|\$\w+ )B\b""")
    }
}
