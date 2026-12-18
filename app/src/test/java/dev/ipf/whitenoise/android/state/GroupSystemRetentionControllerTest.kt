package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class GroupSystemRetentionControllerTest {
    @Test
    fun groupSystemHistorySurvivesPublishSweepAndControllerRecreation() =
        runTest {
            val firstController = controller()
            firstController.load(groupSystemPage())
            assertTrue(firstController.timeline.any { it.record.messageIdHex == SYSTEM_MESSAGE_ID })
            firstController.send("anchor retention state")
            assertTrue(firstController.timeline.any { it.record.messageIdHex == SYSTEM_MESSAGE_ID })
            assertFalse(SYSTEM_MESSAGE_ID in firstController.testSweepExpiryIds())
            assertTrue(CONFIRMED_MESSAGE_ID in firstController.testSweepExpiryIds())
            val recreatedController = controller()
            recreatedController.load(groupSystemPage())
            assertTrue(recreatedController.timeline.any { it.record.messageIdHex == SYSTEM_MESSAGE_ID })
            assertFalse(SYSTEM_MESSAGE_ID in recreatedController.testSweepExpiryIds())
        }

    private fun controller(): ConversationController =
        ConversationController(
            appState = appState(),
            initialGroup = group(),
            initialMemberSnapshot =
                GroupMemberSnapshot(
                    listOf(AppGroupMemberRecordFfi(memberIdHex = ACCOUNT_ID, account = ACCOUNT_REF, local = true)),
                ),
            textPublisher = { _, _, _, _ ->
                SendSummaryFfi(
                    published = 1u,
                    messageIds = listOf(CONFIRMED_MESSAGE_ID),
                    acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
                    maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                )
            },
        )

    private suspend fun ConversationController.load(page: TimelinePageFfi) {
        testRefreshCurrentTimeline(ACCOUNT_REF) { page }
    }

    private fun appState() =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(StateBNoDrafts),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts =
                listOf(stateBAccount(ACCOUNT_REF, ACCOUNT_ID)),
            activeAccountRef = ACCOUNT_REF,
        )

    private fun group() =
        stateBGroupRecord().copy(
            groupIdHex = GROUP_ID,
            profilePresent = true,
            name = "Retention group",
            admins = listOf(ACCOUNT_ID),
            nostrGroupIdHex = "04".repeat(32),
            disappearingMessageSecs = 60uL,
        )

    private fun groupSystemPage() =
        TimelinePageFfi(
            messages = listOf(groupSystemRecord()),
            hasMoreBefore = false,
            hasMoreAfter = false,
        )

    /** Builds a retained group-system record with an explicit non-message preview surface. */
    private fun groupSystemRecord() =
        stateBTimelineRecord().copy(
            messageIdHex = SYSTEM_MESSAGE_ID,
            sourceMessageIdHex = SOURCE_MESSAGE_ID,
            groupIdHex = GROUP_ID,
            sender = ACCOUNT_ID,
            plaintext =
                """{"v":1,"system_type":"disappearing_timer_changed","data":""" +
                    """{"old_retention_seconds":0,"new_retention_seconds":60}}""",
            kind = 1210uL,
        )

    private companion object {
        const val ACCOUNT_REF = "alice"
        val ACCOUNT_ID = "a1".repeat(32)
        val GROUP_ID = "b2".repeat(32)
        val SYSTEM_MESSAGE_ID = "c3".repeat(32)
        val SOURCE_MESSAGE_ID = "d4".repeat(32)
        val CONFIRMED_MESSAGE_ID = "e5".repeat(32)
    }
}
