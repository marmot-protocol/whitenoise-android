package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** A folder rule's summary is one localized format, so each language places its own NOT and colon. */
@RunWith(AndroidJUnit4::class)
class SmartFolderSummaryLocalizationTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** English keeps "NOT · " before the rule and a colon and space between its label and value. */
    @Test
    fun englishNegatedRuleReadsWithEnglishPunctuation() {
        assertEquals("NOT · Title contains: Garden", negatedTitleSummary())
    }

    /** Chinese writes its own negation and a full-width colon with no space, instead of the English ": ". */
    @Test
    @Config(qualifiers = "zh")
    fun chineseNegatedRuleUsesChinesePunctuation() {
        assertEquals("非 · 标题包含：Garden", negatedTitleSummary())
    }

    /** The summary of a negated "title contains Garden" rule. */
    private fun negatedTitleSummary(): String {
        var summary = ""
        val rule = SmartFolderFilter.Condition(FolderField.TITLE, values = setOf("Garden"), not = true)
        composeRule.setContent { summary = conditionSummary(rule, emptyList()) }
        composeRule.waitForIdle()
        return summary
    }
}
