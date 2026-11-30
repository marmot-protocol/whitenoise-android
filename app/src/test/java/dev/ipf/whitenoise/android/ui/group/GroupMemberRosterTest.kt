package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.ui.settings.LocalSettingsCardMorph
import dev.ipf.whitenoise.android.ui.settings.SettingsCardMorph
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class GroupMemberRosterTest {
    @get:Rule
    val rule = createComposeRule()

    /** Folding each key once keeps the order the per-comparison fold produced, in any device locale. */
    @Test
    fun displayOrderMatchesThePerComparisonFoldUnderATurkishLocale() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        try {
            val random = Random(612)
            val members =
                (1..200).map { n ->
                    val hex = "%064x".format(n)
                    AppGroupMemberRecordFfi(if (n % 3 == 0) hex.uppercase(Locale.ROOT) else hex, null, false)
                } + AppGroupMemberRecordFfi("%064x".format(5), null, false)
            val shuffled = members.shuffled(random)
            val names = listOf("Ivy", "ivy", "IRIS", "ıris", "İlker", "ilker", "Zoe", "adam", "Adam", "")
            val titles = members.associate { it.memberIdHex to names.getOrNull(random.nextInt(names.size + 2)) }
            val self = shuffled[17]
            val admins = shuffled.filterIndexed { index, _ -> index % 23 == 0 }.toSet()
            val legacy =
                shuffled.sortedWith(
                    compareBy(
                        { it != self },
                        { it !in admins },
                        { titles[it.memberIdHex]?.lowercase(Locale.ROOT).orEmpty() },
                        { it.memberIdHex.lowercase(Locale.ROOT) },
                    ),
                )

            val ordered = groupMembersInDisplayOrder(shuffled, titles, { it == self }, { it in admins })

            assertEquals(legacy, ordered)
            assertEquals(self, ordered.first())
        } finally {
            Locale.setDefault(previous)
        }
    }

    /** A repeated member record gets a numbered lazy key, so the list never sees duplicate keys. */
    @Test
    fun repeatedMembersGetDistinctLazyKeysAndTheFirstKeepsItsId() {
        val a = AppGroupMemberRecordFfi("aa", null, false)
        val b = AppGroupMemberRecordFfi("bb", null, false)

        val keys = groupMemberRowKeys(listOf(a, b, a, a))

        assertEquals(listOf("aa", "bb", "aa#2", "aa#3"), keys)
    }

    /**
     * Off-screen rows are not composed, so the route morph's roster outline is extended from the placed cards. It
     * keeps the full roster's height, so its rounded ends never land inside the viewport mid-list.
     */
    @Test
    fun lazyRosterOutlineKeepsTheWholeRosterSpanWhileScrolling() {
        val morph = SettingsCardMorph(fullScreen = true)
        val page = checkNotNull(morph.page)
        var memberCount by mutableIntStateOf(MEMBERS)
        lateinit var state: LazyListState
        rule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                CompositionLocalProvider(LocalSettingsCardMorph provides morph) {
                    state = rememberLazyListState()
                    val roster = rememberMembersPageRoster(Unit, membersExpanded = true, state, memberCount)
                    // A feedback banner above the list moves the list's viewport below the page's.
                    val banner = @Composable { Box(Modifier.fillMaxWidth().height(BANNER.dp)) }
                    GroupMembersScreen(onBack = {}, listState = state, roster = roster, feedback = banner) {
                        item(key = "header") { Box(Modifier.fillMaxWidth().height(HEADER.dp)) }
                        items(memberCount, key = { it }, contentType = { GROUP_MEMBER_ROW_CONTENT_TYPE }) {
                            Box(Modifier.fillMaxWidth().height(ROW.dp))
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        val list = listBounds()

        assertContourViewport(page, list)
        val opened = roster(page)
        assertEquals("the roster starts under the header", list.top + HEADER, opened.top, 1f)
        assertEquals("the outline spans every card", MEMBERS * ROW.toFloat(), opened.height, 1f)

        rule.onNodeWithTag(LIST).performScrollToIndex(MEMBERS / 2)
        rule.waitForIdle()
        val middle = roster(page)
        assertEquals("cards above the viewport extend the top", list.top - (MEMBERS / 2 - 1) * ROW, middle.top, 1f)
        assertEquals(MEMBERS * ROW.toFloat(), middle.height, 1f)

        // A sub-row drag moves the placed cards without remeasuring the list; the outline must still follow.
        rule.runOnIdle { state.dispatchRawDelta(NUDGE) }
        rule.waitForIdle()
        assertEquals("the outline follows a sub-row scroll", middle.top - NUDGE, roster(page).top, 1f)

        rule.onNodeWithTag(LIST).performScrollToIndex(MEMBERS)
        rule.waitForIdle()
        val end = roster(page)
        assertContourViewport(page, list)
        assertEquals("the roster ends above the list's bottom padding", list.bottom - BOTTOM_PADDING, end.bottom, 1f)
        assertEquals(MEMBERS * ROW.toFloat(), end.height, 1f)

        memberCount = 0
        rule.waitForIdle()
        assertFalse(
            "no placed card means no roster outline",
            page.destinations.values.any { it.destination == "members" },
        )
    }

    /** The roster contour is clipped to the Members list, not to the page around the feedback banner. */
    private fun assertContourViewport(
        page: dev.ipf.whitenoise.android.ui.settings.SettingsPageMorph,
        list: Rect,
    ) {
        val token =
            page.destinations.values
                .single { it.destination == "members" }
                .viewportToken
        val viewport = checkNotNull(page.viewports[token]) { "the roster has no list viewport" }
        assertEquals(list.top, viewport.top, 1f)
        assertEquals(list.bottom, viewport.bottom, 1f)
    }

    /** Window bounds of the Members list. */
    private fun listBounds(): Rect =
        rule
            .onNodeWithTag(LIST)
            .fetchSemanticsNode()
            .boundsInWindow

    /** Bounds of the roster outline registered on [page]. */
    private fun roster(page: dev.ipf.whitenoise.android.ui.settings.SettingsPageMorph): Rect =
        page.destinations.values
            .single { it.destination == "members" }
            .bounds

    private companion object {
        const val LIST = "chat_info.members_list"
        const val MEMBERS = 100
        const val HEADER = 120
        const val ROW = 72
        const val BOTTOM_PADDING = 24
        const val BANNER = 48
        const val NUDGE = 10f
    }
}
