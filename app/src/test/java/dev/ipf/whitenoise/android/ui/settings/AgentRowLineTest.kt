package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.state.AgentDirectoryEntry
import dev.ipf.whitenoise.android.state.AgentSummary
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.text.Bidi

/** The line below an agent's name, which joins the number of chats and what the user may do there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class AgentRowLineTest {
    @get:Rule val composeRule = createComposeRule()

    /** Text without a translation keeps its words together in a row that runs from right to left. */
    @Test
    fun bothPartsStayWholeFromRightToLeft() {
        val line = line(LayoutDirection.Rtl)
        assertEquals("You can message it · 3 chats", line.asSeen(Bidi.DIRECTION_RIGHT_TO_LEFT))
    }

    /** From left to right the line is plain text. */
    @Test
    fun theLineIsPlainFromLeftToRight() = assertEquals("3 chats · You can message it", line(LayoutDirection.Ltr))

    /** With large text each part has its own line, so a break never puts the count between the words of the other. */
    @Test
    fun largeTextGivesEachPartItsOwnLine() {
        val lines = line(LayoutDirection.Rtl, fontScale = 2f).split("\n")
        assertEquals(
            listOf("3 chats", "You can message it"),
            lines.map { it.asSeen(Bidi.DIRECTION_RIGHT_TO_LEFT) },
        )
    }

    /** The text of the row's second line in [direction]. */
    private fun line(
        direction: LayoutDirection,
        fontScale: Float = 1f,
    ): String {
        val chats = List(3) { ChatListItem(UiOtherFixtures.groupRecord("$it", "nostr"), null, null, 2, null) }
        composeRule.setUiOtherContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides direction,
                LocalDensity provides Density(density = 1f, fontScale = fontScale),
            ) {
                AgentListRow(
                    agent = AgentDirectoryEntry("ab".repeat(32), mine = false, chats = chats),
                    title = "Claude",
                    summary = AgentSummary.CanAsk,
                    index = 0,
                    count = 1,
                    pictureUrl = null,
                    onClick = {},
                )
            }
        }
        val node = composeRule.onNode(hasText("3 chats", substring = true), useUnmergedTree = true)
        val text: List<AnnotatedString> = node.fetchSemanticsNode().config[SemanticsProperties.Text]
        return text.single().text
    }

    /** These characters from left to right as the screen shows them, without the invisible marks. */
    private fun String.asSeen(base: Int): String {
        val bidi = Bidi(this, base)
        val levels = ByteArray(length) { bidi.getLevelAt(it).toByte() }
        val characters: Array<Any> = toList().toTypedArray()
        Bidi.reorderVisually(levels, 0, characters, 0, length)
        return characters.joinToString("").filterNot { Character.getType(it) == Character.FORMAT.toInt() }
    }
}
