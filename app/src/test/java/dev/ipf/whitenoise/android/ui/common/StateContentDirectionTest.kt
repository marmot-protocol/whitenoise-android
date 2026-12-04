package dev.ipf.whitenoise.android.ui.common

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Checks the reading order of state messages inside an RTL layout. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class StateContentDirectionTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Wrapped English fallback keeps final punctuation in place and Arabic retains RTL paragraph direction. */
    @Test
    fun stateMessagesFollowTheirOwnParagraphDirection() {
        val fallback =
            ApplicationProvider.getApplicationContext<Context>().getString(R.string.chat_rows_no_archived_detail)
        val translation = "لا توجد محادثات."
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                WhiteNoiseTheme(fontScale = 2f) {
                    Column {
                        StateContent(message = fallback)
                        StateContent(message = translation)
                    }
                }
            }
        }

        val fallbackLayout = textLayout(fallback)
        val finalLetter = fallbackLayout.getBoundingBox(fallback.length - 2)
        val period = fallbackLayout.getBoundingBox(fallback.lastIndex)
        assertTrue("The English fallback must wrap at large text", fallbackLayout.lineCount > 1)
        assertTrue("The period follows the last English letter", period.center.x > finalLetter.center.x)
        assertEquals(ResolvedTextDirection.Rtl, textLayout(translation).getParagraphDirection(0))
    }

    /** Reads the measured text layout exposed by the rendered state message. */
    private fun textLayout(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithText(text).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }
}
