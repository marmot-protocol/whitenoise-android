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
        val labels = labelsCoveringEveryCountedUnit(ENGLISH.keys)

        assertEquals(ENGLISH.values.toList(), labels)
    }

    /** Every unit reads its Russian word, and months, years and weeks pick their one, few and many forms. */
    @Test
    @Config(qualifiers = "ru")
    fun russianLabelsUseEachUnitsOwnPluralForms() {
        val labels = labelsCoveringEveryCountedUnit(RUSSIAN.keys)

        assertEquals(RUSSIAN.values.toList(), labels)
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

    /** Labels for [seconds], after checking that together they reach every counted spec variant. */
    private fun labelsCoveringEveryCountedUnit(seconds: Collection<Long>): List<String> {
        assertEquals(countedUnits().toSet(), seconds.map { disappearingLabelSpec(it)::class.java.simpleName }.toSet())
        return labelsFor(*seconds.toLongArray())
    }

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

    private companion object {
        const val WEEK = 604_800L
        const val MONTH = 2_592_000L
        const val YEAR = 31_536_000L

        /** Retention seconds to their English label; hours, days and weeks of one are named presets. */
        val ENGLISH =
            linkedMapOf(
                1L to "1 second",
                2L to "2 seconds",
                60L to "1 minute",
                120L to "2 minutes",
                7_200L to "2 hours",
                172_800L to "2 days",
                2 * WEEK to "2 weeks",
                MONTH to "1 month",
                2 * MONTH to "2 months",
                YEAR to "1 year",
                2 * YEAR to "2 years",
            )

        /** Retention seconds to their Russian label, with the one, few and many forms where the unit has them. */
        val RUSSIAN =
            linkedMapOf(
                1L to "1 сек.",
                2L to "2 сек.",
                60L to "1 мин.",
                120L to "2 мин.",
                7_200L to "2 ч.",
                172_800L to "2 дн.",
                21 * WEEK to "21 неделя",
                22 * WEEK to "22 недели",
                25 * WEEK to "25 недель",
                MONTH to "1 месяц",
                2 * MONTH to "2 месяца",
                5 * MONTH to "5 месяцев",
                YEAR to "1 год",
                2 * YEAR to "2 года",
                5 * YEAR to "5 лет",
            )
    }
}
