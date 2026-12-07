package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GroupEditScreenTitleTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** The editor frame shows the dedicated title and never the bare generic "Edit". */
    @Test
    fun groupEditFrameShowsTheDedicatedTitle() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.setContent { WhiteNoiseTheme { GroupEditScaffold(onBack = {}) } }

        composeRule.onNodeWithText(context.getString(R.string.edit_group_info_title)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.edit)).assertDoesNotExist()
    }
}
