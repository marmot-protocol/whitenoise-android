package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.RelayRepairReasonFfi
import dev.ipf.marmotkit.RelayRoleFfi
import dev.ipf.whitenoise.android.ui.settings.RelayRepairNotice
import dev.ipf.whitenoise.android.ui.settings.RelayRepairPreview
import dev.ipf.whitenoise.android.ui.settings.RelayRepairSheet
import dev.ipf.whitenoise.android.ui.settings.repairEntry
import dev.ipf.whitenoise.android.ui.settings.repairProposal
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** The repair preview before a confirmation, once it went stale and after only one list was published. */
@Config(qualifiers = "en-w360dp-h1000dp-mdpi")
class RelayRepairSheetScreenshotTest : ShotsComposeTest() {
    @get:Rule val clock = ShotsClockRule()

    /** Relays removed, added and kept, each with its lists, and every change with its reason. */
    @Test fun applicableLight() = capture("relay_repair_applicable_light.png", APPLICABLE)

    /** The same preview in dark. */
    @Test fun applicableDark() = capture("relay_repair_applicable_dark.png", APPLICABLE, ShotsLook.Dark)

    /** The setup changed before the confirmation: nothing was published, and the new changes wait for consent. */
    @Test fun staleLight() = capture("relay_repair_stale_light.png", STALE)

    /** The same stale preview in dark. */
    @Test fun staleDark() = capture("relay_repair_stale_dark.png", STALE, ShotsLook.Dark)

    /** Only Where I post was published: the sheet names both lists and retries what is left. */
    @Test fun partialLight() = capture("relay_repair_partial_light.png", PARTIAL)

    /** The same partial result in dark. */
    @Test fun partialDark() = capture("relay_repair_partial_dark.png", PARTIAL, ShotsLook.Dark)

    /** Right to left at twice the font size, the changes scroll while the confirmation stays in view. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h800dp-mdpi")
    fun partialRtlLargeFont() = capture("relay_repair_partial_rtl_large_font.png", PARTIAL, ShotsLook.LargeRtl)

    private fun capture(
        name: String,
        preview: RelayRepairPreview,
        look: ShotsLook = ShotsLook.Light,
    ) {
        composeRule.setThemedContent(look) {
            RelayRepairSheet(preview = preview, busy = false, onConfirm = { _, _ -> }, onDismiss = {})
        }
        composeRule.onNodeWithTag("relay.repair.confirm").assertIsDisplayed().assertIsEnabled()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
    }

    private companion object {
        val POSTING = listOf(RelayRoleFfi.READ, RelayRoleFfi.WRITE)
        val PROPOSAL =
            repairProposal(
                removing =
                    listOf(
                        repairEntry(
                            "wss://retired.example.com",
                            RelayRepairReasonFfi.RETIRED,
                            listOf(RelayRoleFfi.INBOX) + POSTING,
                        ),
                        repairEntry("wss://offline.example.com", RelayRepairReasonFfi.PERSISTENTLY_UNREACHABLE),
                    ),
                adding =
                    listOf(
                        repairEntry("wss://new.example.com", RelayRepairReasonFfi.RESTORES_MINIMUM_REDUNDANCY),
                    ),
                retaining =
                    listOf(repairEntry("wss://relay.example.com", roles = listOf(RelayRoleFfi.INBOX) + POSTING)),
            )
        val APPLICABLE = RelayRepairPreview(PROPOSAL)
        val STALE = RelayRepairPreview(PROPOSAL, RelayRepairNotice.Stale)
        val PARTIAL =
            RelayRepairPreview(
                PROPOSAL.copy(
                    removing = PROPOSAL.removing.map { it.copy(roles = listOf(RelayRoleFfi.INBOX)) },
                    retaining = listOf(repairEntry("wss://relay.example.com")),
                ),
                RelayRepairNotice.InboxNotPublished,
            )
    }
}
