package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.OnboardingRelayCapabilityFfi
import dev.ipf.marmotkit.OnboardingRelayRemovalReasonFfi
import dev.ipf.marmotkit.OnboardingRelayTagChangeFfi
import dev.ipf.marmotkit.OnboardingRelayTagDispositionFfi
import dev.ipf.marmotkit.OnboardingRelayTagRoleFfi
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies exact native declaration text stays readable without losing opaque tag fields. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class AccountSetupRelayRepairContentTest {
    @get:Rule val composeRule = createComposeRule()

    /** URL slashes stay literal while quotes, control characters and backslashes still round-trip. */
    @Test fun readableTagJsonPreservesEveryField() {
        val fields = listOf("r", "wss://relay.example/path/", "read", "quote\"\nslash\\/\t雪")
        val text = relayTagJson(fields)
        assertFalse(text.contains("wss:\\/\\/"))
        assertEquals(fields, JSONArray(text).let { json -> (0 until json.length()).map(json::getString) })
    }

    /** The proposed summary omits raw native event data until Details is opened. */
    @Test fun repairSummaryDoesNotRepeatRawNativeData() {
        composeRule.setContent { WhiteNoiseTheme { Column { SetupRelayRepairContent(relayRepairFixture()) } } }
        composeRule.onAllNodesWithText("[\"r\",\"wss://Custom.example/path/\"]").assertCountEquals(0)
        composeRule.onAllNodesWithText("preserved content").assertCountEquals(0)
        composeRule.onNodeWithTag("setup.repair.technical").assertDoesNotExist()
    }

    /** Opaque non-relay entries show a plain-English label instead of raw JSON arrays on the primary summary. */
    @Test fun opaqueEntryShowsPlainEnglishLabelOnPrimarySummary() {
        val opaque =
            OnboardingRelayTagChangeFfi(
                OnboardingRelayTagDispositionFfi.REMOVED,
                0uL,
                null,
                listOf("x", "opaque-value"),
                null,
                OnboardingRelayTagRoleFfi.OTHER,
                OnboardingRelayCapabilityFfi.NONE,
                OnboardingRelayRemovalReasonFfi.NONE,
            )
        composeRule.setUiOtherContent {
            Column { SetupRelayRepairContent(relayRepairFixture().copy(changes = listOf(opaque))) }
        }
        composeRule.onNodeWithText("Additional list metadata").assertExists()
        composeRule.onNodeWithText("[\"x\",\"opaque-value\"]").assertDoesNotExist()
    }

    /** Shared Details keeps raw tags collapsed behind Technical details until explicitly opened. */
    @Test fun repairDetailsDisplaysReadableTagsAndPlainContent() {
        composeRule.setContent { WhiteNoiseTheme { Column { SetupRelayRepairDetails(relayRepairFixture()) } } }
        composeRule.onAllNodesWithText("[\"r\",\"wss://Custom.example/path/\"]").assertCountEquals(0)
        composeRule.onNodeWithTag("setup.repair.technical").performClick()
        composeRule.onAllNodesWithText("[\"r\",\"wss://Custom.example/path/\"]").assertCountEquals(2)
        composeRule.onAllNodesWithText("preserved content").assertCountEquals(2)
        composeRule.onNodeWithText("[\"preserved content\"]").assertDoesNotExist()
    }

    /** Empty native content is labelled without inventing an empty JSON array. */
    @Test fun emptyContentUsesEmptyValueLabel() {
        composeRule.setUiOtherContent {
            Column { SetupRelayRepairDetails(relayRepairFixture().copy(originalContent = "", proposedContent = "")) }
        }
        composeRule.onNodeWithTag("setup.repair.technical").performClick()
        composeRule.onAllNodesWithText("None").assertCountEquals(2)
        composeRule.onNodeWithText("[\"\"]").assertDoesNotExist()
    }

    /** Separate READ and WRITE entries for the same disposition and endpoint collapse into one Read & write row. */
    @Test fun duplicateReadAndWriteEntriesCollapseIntoSingleReadAndWriteRow() {
        val relay = "wss://dual.example"
        val readChange =
            OnboardingRelayTagChangeFfi(
                OnboardingRelayTagDispositionFfi.REMOVED,
                0uL,
                null,
                listOf("r", relay, "read"),
                relay,
                OnboardingRelayTagRoleFfi.READ,
                OnboardingRelayCapabilityFfi.READ_AND_WRITE,
                OnboardingRelayRemovalReasonFfi.RETIRED,
            )
        val writeChange =
            OnboardingRelayTagChangeFfi(
                OnboardingRelayTagDispositionFfi.REMOVED,
                1uL,
                null,
                listOf("r", relay, "write"),
                relay,
                OnboardingRelayTagRoleFfi.WRITE,
                OnboardingRelayCapabilityFfi.READ_AND_WRITE,
                OnboardingRelayRemovalReasonFfi.RETIRED,
            )
        composeRule.setUiOtherContent {
            Column { SetupRelayRepairContent(relayRepairFixture().copy(changes = listOf(readChange, writeChange))) }
        }
        composeRule.onAllNodesWithText("Relay to remove").assertCountEquals(1)
        composeRule.onAllNodesWithText("dual.example").assertCountEquals(1)
        composeRule.onNodeWithText("Read & write").assertExists()
    }
}
