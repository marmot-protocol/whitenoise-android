package dev.ipf.whitenoise.android.ui.group

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatInfoRelayRecoveryWindowAndroidTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    /**
     * Checks the warning's accessibility semantics and target size, then verifies that Back dismisses the dialog
     * and confirming invokes the Relays callback once.
     */
    @Test fun warningIsAccessibleAndOnlyTheRelaysActionNavigates() {
        var relayOpens = 0
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                ChatEncryptionStatusSection(
                    status = ChatEncryptionStatus.UPGRADED_NOT_RECEIVED,
                    onOpenAccountRelays = { relayOpens++ },
                )
            }
        }

        val warning = composeRule.onNodeWithTag("chat_info.relay_recovery")
        val label = composeRule.activity.getString(R.string.chats_check_relays)
        val relays = composeRule.onNodeWithTag("confirmation.confirm")
        warning
            .assertIsDisplayed()
            .assertHasClickAction()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assertContentDescriptionEquals(label)
            .assertWidthIsEqualTo(48.dp)
            .assertHeightIsEqualTo(48.dp)
            .performClick()
        relays.assertIsDisplayed()
        Espresso.pressBack()
        relays.assertDoesNotExist()
        warning.assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(0, relayOpens) }

        warning.performClick()
        relays.assertIsDisplayed().performClick()
        relays.assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(1, relayOpens) }
    }
}
