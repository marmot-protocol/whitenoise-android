package dev.ipf.whitenoise.android.ui

import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureReview
import dev.ipf.whitenoise.android.ui.common.pluralQuantity
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.group.groupDetailsSubtitle
import dev.ipf.whitenoise.android.ui.group.requiredPluralQuantities
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/** Count-bearing labels render through plural resources, so every count reads its locale's grammatical form. */
@RunWith(AndroidJUnit4::class)
class CountLabelPluralCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** English reads a group of one member singular and a group of two plural. */
    @Test fun englishGroupSubtitleAgreesWithTheMemberCount() {
        assertEquals(ENGLISH_SUBTITLES, groupSubtitles(ENGLISH_SUBTITLES.keys))
    }

    /** Russian picks the one, few and many forms by the count's last digits, including the 11–14 exception. */
    @Test
    @Config(qualifiers = "ru")
    fun russianGroupSubtitleAgreesWithTheMemberCount() {
        val members = listOf("участник", "участника", "участников")
        val expected = RUSSIAN_FORMS.mapValues { (count, form) -> "Группа · $count ${members[form]}" }
        assertEquals(expected, groupSubtitles(RUSSIAN_FORMS.keys))
    }

    /** English asks to delete one chat in the singular and two chats in the plural. */
    @Test fun englishDepartureConfirmationAgreesWithTheChatCount() {
        val expected =
            mapOf(
                1 to "Delete 1 chat from this device. Groups are left first.",
                2 to "Delete 2 chats from this device. Groups are left first.",
            )
        assertEquals(expected, departureMessages(expected.keys))
    }

    /** Russian asks to delete each chat count with its one, few or many form. */
    @Test
    @Config(qualifiers = "ru")
    fun russianDepartureConfirmationAgreesWithTheChatCount() {
        val chats = listOf("чат", "чата", "чатов")
        val expected =
            RUSSIAN_FORMS.mapValues { (count, form) ->
                "Удалить $count ${chats[form]} с этого устройства. Сначала вы выйдете из групп."
            }
        assertEquals(expected, departureMessages(RUSSIAN_FORMS.keys))
    }

    /** Forgetting a direct chat adds its sentence through the locale's own join, so Chinese keeps no space. */
    @Test
    @Config(qualifiers = "zh")
    fun departureForgettingADirectChatJoinsItsSentenceTheLocalesWay() {
        val expected = mapOf(1 to "从此设备删除 1 个聊天。会先退出群组。私聊将不再发送到此处。私聊不会发送任何内容。")
        assertEquals(expected, departureMessages(expected.keys, forgetsDm = true))
    }

    /** English titles an unnamed group of one person in the singular and a group of three in the plural. */
    @Test fun englishUnnamedGroupTitleAgreesWithThePeopleCount() {
        val expected = mapOf(1 to "Group of 1 person", 3 to "Group of 3 people")
        assertEquals(expected, groupTitles(expected.keys))
    }

    /** Russian titles an unnamed group in the genitive its count takes, so 21 reads like 1 and 11 like 5. */
    @Test
    @Config(qualifiers = "ru")
    fun russianUnnamedGroupTitleAgreesWithThePeopleCount() {
        val people = listOf("участника", "участников", "участников")
        val expected = RUSSIAN_FORMS.mapValues { (count, form) -> "Группа из $count ${people[form]}" }
        assertEquals(expected, groupTitles(RUSSIAN_FORMS.keys))
    }

    /** A title copy rebuilt for a font change stays an equal remember key, and one rebuilt for a language does not. */
    @Test fun groupTitleCopyStaysAnEqualKeyUntilTheLanguageChanges() {
        val copies = mutableMapOf<String, GroupTitleCopy>()
        composeRule.setContent {
            val base = LocalConfiguration.current
            copies["base"] = rememberGroupTitleCopy()
            val larger = Configuration(base).apply { fontScale = base.fontScale * 2 }
            CompositionLocalProvider(LocalConfiguration provides larger) {
                copies["font"] = rememberGroupTitleCopy()
            }
            val russian = Configuration(base).apply { setLocales(LocaleList.forLanguageTags("ru")) }
            CompositionLocalProvider(LocalConfiguration provides russian) {
                copies["ru"] = rememberGroupTitleCopy()
            }
        }
        composeRule.waitForIdle()
        assertEquals(copies["base"], copies["font"])
        assertNotEquals(copies["base"], copies["ru"])
    }

    /** A count outside a plural resource's [Int] range takes the nearest valid quantity and never wraps around. */
    @Test fun pluralQuantityClampsInsteadOfWrapping() {
        assertEquals(0, pluralQuantity(-2_147_483_649L))
        assertEquals(0, pluralQuantity(-1L))
        assertEquals(1, pluralQuantity(1L))
        assertEquals(Int.MAX_VALUE, pluralQuantity(Long.MAX_VALUE))
    }

    /** Every locale defines each count label as a plural with its CLDR categories, never as a plain string. */
    @Test fun everyLocaleDefinesEachCountLabelAsAPlural() {
        val locales = localeResources()
        assertTrue("Expected the default and Russian resources", setOf("values", "values-ru").all(locales::containsKey))
        locales.forEach { (dir, text) ->
            COUNT_LABELS.forEach { key ->
                val plain = Regex("""<string name="$key"[\s>]""")
                assertFalse("$dir ships $key as a plain string", plain.containsMatchIn(text))
                val block = Regex("""<plurals name="$key">(.*?)</plurals>""", RegexOption.DOT_MATCHES_ALL).find(text)
                assertTrue("$dir must define $key as a plural", block != null)
                val items = Regex("""<item quantity="(\w+)">([^<]*)</item>""").findAll(block!!.groupValues[1]).toList()
                val quantities = items.map { it.groupValues[1] }.toSet()
                assertEquals("$dir $key quantities", requiredPluralQuantities(dir), quantities)
                items.forEach { item ->
                    assertTrue("$dir $key ${item.groupValues[1]} must show the count", "%" in item.groupValues[2])
                }
            }
        }
    }

    /** Composes the group subtitle for each member count. */
    private fun groupSubtitles(counts: Collection<Int>): Map<Int, String> {
        val labels = mutableMapOf<Int, String>()
        composeRule.setContent { counts.forEach { labels[it] = groupDetailsSubtitle(it) } }
        composeRule.waitForIdle()
        return labels
    }

    /** Titles an unnamed group of each headcount with the copy the chat list composes. */
    private fun groupTitles(counts: Collection<Int>): Map<Int, String> {
        lateinit var copy: GroupTitleCopy
        composeRule.setContent { copy = rememberGroupTitleCopy() }
        composeRule.waitForIdle()
        return counts.associateWith { copy.groupOfPeople(it) }
    }

    /** Shows the real departure confirmation for each count and returns the message it displays. */
    private fun departureMessages(
        counts: Collection<Int>,
        forgetsDm: Boolean = false,
    ): Map<Int, String> {
        var targetCount by mutableIntStateOf(counts.first())
        val appState = emptyAppState()
        composeRule.setUiOtherContent {
            ChatDepartureReview(null, targetCount, TITLE, {}, {}, appState, forgetsDm = forgetsDm)
        }
        return counts.associateWith { count ->
            targetCount = count
            composeRule.waitForIdle()
            val texts =
                composeRule
                    .onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .flatMap { node -> node.config[SemanticsProperties.Text].map { it.text } }
            texts.singleOrNull { it.contains(count.toString()) } ?: "no single message for $count among $texts"
        }
    }

    /** Every locale's resource text, keyed by its `values` directory, from all of its XML files. */
    private fun localeResources(): Map<String, String> {
        val res = appModuleFile("src/main/res")
        return res
            .listFiles { f -> f.isDirectory && f.name.startsWith("values") && File(f, "strings.xml").isFile }
            .orEmpty()
            .associate { dir ->
                val files = dir.listFiles { f -> f.extension == "xml" }.orEmpty()
                dir.name to files.joinToString("\n") { it.readText() }
            }
    }

    private companion object {
        const val TITLE = "Leave and delete"

        /** Keys whose text carries a count, each of which must choose its words by plural category. */
        val COUNT_LABELS =
            listOf(
                "group_details_subtitle",
                "members_count",
                "chat_departure_confirm",
                "wipe_outcome_groups_left",
                "wipe_outcome_key_packages_deleted",
                "toast_profile_published_detail",
                "toast_share_staged_other_chats",
                "share_preview_text_and_attachments",
                "dictation_finish_after_silence",
                "group_title_people_count",
                "bytes_count",
                "forward_partial_summary",
                "forward_failed_after_partial",
                "batch_delete_failure_progress",
                "setup_stage_completed",
                "agent_tool_output_cut",
            )

        val ENGLISH_SUBTITLES = mapOf(1 to "Group · 1 member", 2 to "Group · 2 members")

        /** Russian counts to their form (0 one, 1 few, 2 many): 11–14 take many although they end in 1–4. */
        val RUSSIAN_FORMS =
            linkedMapOf(
                1 to 0,
                2 to 1,
                5 to 2,
                11 to 2,
                12 to 2,
                13 to 2,
                14 to 2,
                21 to 0,
                22 to 1,
                23 to 1,
                24 to 1,
                25 to 2,
            )
    }
}
