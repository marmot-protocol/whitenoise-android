package dev.ipf.whitenoise.android.ui.group

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/** Every counted disappearing-timer unit renders through a plural resource, in the label and in every locale. */
@RunWith(AndroidJUnit4::class)
class DisappearingLabelPluralCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Each counted unit reads its own word, singular for a count of one wherever no named preset owns that value. */
    @Test
    fun everyCountedUnitRendersItsOwnSingularAndPluralLabel() {
        val labels =
            labelsFor(
                1L,
                2L,
                60L,
                120L,
                7_200L,
                172_800L,
                1_209_600L,
                2_592_000L,
                5_184_000L,
                31_536_000L,
                63_072_000L,
            )

        assertEquals(
            listOf(
                "1 second",
                "2 seconds",
                "1 minute",
                "2 minutes",
                "2 hours",
                "2 days",
                "2 weeks",
                "1 month",
                "2 months",
                "1 year",
                "2 years",
            ),
            labels,
        )
    }

    /** Weeks pick the Russian one, few and many forms, which a plain-number string cannot. */
    @Test
    @Config(qualifiers = "ru")
    fun russianWeeksPickTheirPluralForm() {
        val week = 604_800L

        assertEquals(listOf("21 неделя", "22 недели", "25 недель"), labelsFor(21 * week, 22 * week, 25 * week))
    }

    /** No locale ships a plain-number duration string, and every locale defines each unit as a plural. */
    @Test
    fun noPlainNumberDurationStringRemainsInAnyLocale() {
        val units = countedUnits().map { it.lowercase() }
        assertTrue("Expected counted units in DisappearingLabelSpec", units.size >= 7)
        val files = resFiles()
        assertTrue("Expected the default and localized strings files", files.size >= 2)

        files.forEach { file ->
            val text = file.readText()
            assertTrue(
                "${file.parentFile.name} must not define a disappearing_*_format string",
                !Regex("""name="disappearing_\w+_format"""").containsMatchIn(text),
            )
            val plainNumber = Regex("""<string name="(disappearing_\w+)"[^>]*>[^<]*%(?:\d\$)?d""")
            val plainNumbers = plainNumber.findAll(text).map { it.groupValues[1] }.toList()
            assertEquals("${file.parentFile.name} has plain-number duration strings", emptyList<String>(), plainNumbers)
            units.forEach { unit ->
                val block =
                    Regex("""<plurals name="disappearing_${unit}_count">(.*?)</plurals>""", RegexOption.DOT_MATCHES_ALL)
                        .find(text)
                assertTrue("${file.parentFile.name} must define disappearing_${unit}_count", block != null)
                val quantities =
                    Regex("""quantity="(\w+)"""").findAll(block!!.groupValues[1]).map { it.groupValues[1] }.toSet()
                assertEquals(
                    "${file.parentFile.name} disappearing_${unit}_count quantities",
                    requiredQuantities(file.parentFile.name),
                    quantities,
                )
            }
        }
    }

    /** CLDR categories each shipped locale needs so a count of one never falls back to the plural form. */
    private fun requiredQuantities(dir: String): Set<String> =
        when {
            dir.startsWith("values-ru") -> setOf("one", "few", "many", "other")
            dir.startsWith("values-zh") || dir.startsWith("values-b+zh") -> setOf("other")
            else -> setOf("one", "other")
        }

    /** The spec variants that carry a count, read from the compiled sealed class. */
    private fun countedUnits(): List<String> =
        DisappearingLabelSpec::class.java.declaredClasses
            .filter { spec -> runCatching { spec.getDeclaredConstructor(Long::class.javaPrimitiveType) }.isSuccess }
            .map { it.simpleName }

    /** Composes the label for each retention value and returns them in order. */
    private fun labelsFor(vararg seconds: Long): List<String> {
        val labels = MutableList(seconds.size) { "" }
        composeRule.setContent {
            seconds.forEachIndexed { index, secs -> labels[index] = disappearingMessagesLabel(secs) }
        }
        composeRule.waitForIdle()
        return labels
    }

    private fun resFiles(): List<File> {
        val res =
            sequenceOf(File("src/main/res"), File("app/src/main/res")).firstOrNull(File::isDirectory)
                ?: error("Missing res directory")
        return res
            .listFiles { f -> f.isDirectory && f.name.startsWith("values") }
            .orEmpty()
            .map { File(it, "strings.xml") }
            .filter(File::isFile)
    }
}
