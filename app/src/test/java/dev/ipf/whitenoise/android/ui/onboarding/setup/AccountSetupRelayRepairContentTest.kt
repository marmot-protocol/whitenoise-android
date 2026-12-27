package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.OnboardingIssueFfi
import dev.ipf.marmotkit.OnboardingRelayCapabilityFfi
import dev.ipf.marmotkit.OnboardingRelayRemovalReasonFfi
import dev.ipf.marmotkit.OnboardingRelayRepairFfi
import dev.ipf.marmotkit.OnboardingRelayTagChangeFfi
import dev.ipf.marmotkit.OnboardingRelayTagDispositionFfi
import dev.ipf.marmotkit.OnboardingRelayTagFfi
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

    /** Production SetupDetails keeps raw tags collapsed until Technical details is opened, then preserves order. */
    @Test fun repairDetailsDisplaysReadableTagsAndPlainContent() {
        val snapshot = previewWith(relayRepairFixture())
        composeRule.setContent {
            WhiteNoiseTheme { Column { SetupDetails(AccountSetupState(snapshot = snapshot), {}, { _, _, _ -> }) } }
        }
        composeRule.onAllNodesWithText("[\"r\",\"wss://Custom.example/path/\"]").assertCountEquals(0)
        composeRule.onNodeWithTag("setup.repair.technical").performClick()
        composeRule.onAllNodesWithText("[\"r\",\"wss://Custom.example/path/\"]").assertCountEquals(2)
        composeRule.onAllNodesWithText("preserved content").assertCountEquals(2)
        composeRule.onNodeWithText("[\"preserved content\"]").assertDoesNotExist()
    }

    /** Retained opaque extension tags stay behind Technical details instead of leaking JSON into ordinary Details. */
    @Test fun retainedOpaqueTagsStayBehindTechnicalDetails() {
        val opaqueFields = listOf("client", "keep")
        val repair =
            relayRepairFixture().copy(
                beforeTags =
                    relayRepairFixture().beforeTags +
                        OnboardingRelayTagFfi(opaqueFields, null, OnboardingRelayTagRoleFfi.OTHER),
                afterTags =
                    relayRepairFixture().afterTags +
                        OnboardingRelayTagFfi(opaqueFields, null, OnboardingRelayTagRoleFfi.OTHER),
                changes =
                    relayRepairFixture().changes +
                        OnboardingRelayTagChangeFfi(
                            OnboardingRelayTagDispositionFfi.RETAINED,
                            1uL,
                            1uL,
                            opaqueFields,
                            null,
                            OnboardingRelayTagRoleFfi.OTHER,
                            OnboardingRelayCapabilityFfi.NONE,
                            OnboardingRelayRemovalReasonFfi.NONE,
                        ),
            )
        val snapshot = previewWith(repair)
        composeRule.setContent {
            WhiteNoiseTheme { Column { SetupDetails(AccountSetupState(snapshot = snapshot), {}, { _, _, _ -> }) } }
        }
        composeRule.onNodeWithText("[\"client\",\"keep\"]").assertDoesNotExist()
        composeRule.onNodeWithText("1 other account detail preserved").assertExists()
        composeRule.onNodeWithTag("setup.repair.technical").performClick()
        composeRule.onAllNodesWithText("[\"client\",\"keep\"]", substring = true).assertCountEquals(2)
    }

    /** Separate read and write tags for one retired relay group into a single row with one retired explanation. */
    @Test fun groupedRetiredReadAndWriteTagsRenderEndpointAndReasonOnce() {
        val retired = "wss://retired.example"
        val repair =
            relayRepairFixture().copy(
                changes =
                    listOf(
                        OnboardingRelayTagChangeFfi(
                            OnboardingRelayTagDispositionFfi.REMOVED,
                            0uL,
                            null,
                            listOf("r", retired, "read"),
                            retired,
                            OnboardingRelayTagRoleFfi.READ,
                            OnboardingRelayCapabilityFfi.NONE,
                            OnboardingRelayRemovalReasonFfi.RETIRED,
                        ),
                        OnboardingRelayTagChangeFfi(
                            OnboardingRelayTagDispositionFfi.REMOVED,
                            1uL,
                            null,
                            listOf("r", retired, "write"),
                            retired,
                            OnboardingRelayTagRoleFfi.WRITE,
                            OnboardingRelayCapabilityFfi.NONE,
                            OnboardingRelayRemovalReasonFfi.RETIRED,
                        ),
                    ),
            )
        val findings = listOf(setupFinding(OnboardingIssueFfi.RETIRED_RELAY, retired))
        composeRule.setContent { WhiteNoiseTheme { Column { SetupRelayRepairContent(repair, findings) } } }
        composeRule.onAllNodesWithText("retired.example").assertCountEquals(1)
        composeRule.onAllNodesWithText("Read & write").assertCountEquals(1)
        composeRule.onAllNodesWithText("This relay is retired.").assertCountEquals(1)
    }

    /** Empty native content is labelled without inventing an empty JSON array once Technical details is expanded. */
    @Test fun emptyContentUsesEmptyValueLabel() {
        val snapshot = previewWith(relayRepairFixture().copy(originalContent = "", proposedContent = ""))
        composeRule.setUiOtherContent {
            Column { SetupDetails(AccountSetupState(snapshot = snapshot), {}, { _, _, _ -> }) }
        }
        composeRule.onNodeWithTag("setup.repair.technical").performClick()
        composeRule.onAllNodesWithText("None").assertCountEquals(2)
        composeRule.onNodeWithText("[\"\"]").assertDoesNotExist()
    }

    private fun previewWith(repair: OnboardingRelayRepairFfi) =
        relayPreviewSnapshot().let { base ->
            base.copy(proposal = base.proposal?.copy(relayRepair = repair))
        }
}
