package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.RelayRepairReasonFfi
import dev.ipf.marmotkit.RelayRoleFfi
import dev.ipf.whitenoise.android.ui.settings.RelayRepairNotice
import dev.ipf.whitenoise.android.ui.settings.RelayRepairPreview
import dev.ipf.whitenoise.android.ui.settings.RelayRepairProblem
import dev.ipf.whitenoise.android.ui.settings.RelayRepairSheet
import dev.ipf.whitenoise.android.ui.settings.repairEntry
import dev.ipf.whitenoise.android.ui.settings.repairProposal
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** The repair preview before a confirmation, once it went stale, after one list was published and after a failure. */
@Config(qualifiers = "en-w360dp-h1000dp-mdpi")
class RelayRepairSheetScreenshotTest : ShotsComposeTest() {
    @get:Rule val clock = ShotsClockRule()

    /** Relays removed, added and kept, each with its lists, and every change with its reason. */
    @Test fun applicableLight() = capture("relay_repair_applicable_light.png", APPLICABLE)

    /** The same preview in dark. */
    @Test fun applicableDark() = capture("relay_repair_applicable_dark.png", APPLICABLE, ShotsLook.Dark)

    /** The setup changed before the confirmation: nothing was published, and the new changes wait to be reviewed. */
    @Test fun staleLight() = capture("relay_repair_stale_light.png", STALE)

    /** The same stale preview in dark. */
    @Test fun staleDark() = capture("relay_repair_stale_dark.png", STALE, ShotsLook.Dark)

    /** Only Profile relays was published: the sheet names both lists and retries what is left. */
    @Test fun partialLight() = capture("relay_repair_partial_light.png", PARTIAL)

    /** The same partial result in dark. */
    @Test fun partialDark() = capture("relay_repair_partial_dark.png", PARTIAL, ShotsLook.Dark)

    /** Right to left at twice the font size, the changes scroll while the confirmation stays in view. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h800dp-mdpi")
    fun partialRtlLargeFont() = capture("relay_repair_partial_rtl_large_font.png", PARTIAL, ShotsLook.LargeRtl)

    /** Nothing was published because the signer never answered: the notice says so and its report can be copied. */
    @Test fun failedLight() = capture("relay_repair_failed_light.png", FAILED)

    /** The same failure in dark. */
    @Test fun failedDark() = capture("relay_repair_failed_dark.png", FAILED, ShotsLook.Dark)

    /** A relay kept for reading that gains writing names its role in both groups. */
    @Test fun splitRolesLight() = capture("relay_repair_split_roles_light.png", SPLIT)

    private fun capture(
        name: String,
        preview: RelayRepairPreview,
        look: ShotsLook = ShotsLook.Light,
    ) {
        composeRule.setThemedContent(look) {
            RelayRepairSheet(preview = preview, busy = false, onConfirm = { _, _ -> }, onDismiss = {})
        }
        val confirm = composeRule.onNodeWithTag("relay.repair.confirm").assertIsDisplayed()
        if (preview.unread) confirm.assertIsNotEnabled() else confirm.assertIsEnabled()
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
        val STALE = RelayRepairPreview(PROPOSAL, RelayRepairProblem(RelayRepairNotice.Stale), unread = true)
        val FAILED =
            RelayRepairPreview(
                PROPOSAL,
                RelayRepairProblem(
                    RelayRepairNotice.Failed,
                    MarmotKitException.ExternalSignerUnanswered("screenshot account"),
                ),
            )
        val SPLIT =
            RelayRepairPreview(
                repairProposal(
                    adding =
                        listOf(
                            repairEntry(
                                "wss://relay.example.com",
                                RelayRepairReasonFfi.RESTORES_MINIMUM_REDUNDANCY,
                                listOf(RelayRoleFfi.WRITE),
                            ),
                        ),
                    retaining =
                        listOf(
                            repairEntry(
                                "wss://relay.example.com",
                                roles = listOf(RelayRoleFfi.INBOX, RelayRoleFfi.READ),
                            ),
                        ),
                ),
            )
        val PARTIAL =
            RelayRepairPreview(
                PROPOSAL.copy(
                    removing = PROPOSAL.removing.map { it.copy(roles = listOf(RelayRoleFfi.INBOX)) },
                    retaining = listOf(repairEntry("wss://relay.example.com")),
                ),
                RelayRepairProblem(RelayRepairNotice.InboxNotPublished),
            )
    }
}
