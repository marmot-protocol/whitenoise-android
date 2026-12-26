package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A message MDK no longer stores, such as an expired disappearing one, has no timeline cursor, so reading its row
 * fails instead of finding nothing. That must not stop the rest of the conversation's notifications.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class PrunedNotificationMessageTest : NotificationContentRetractionTestBase() {
    /** An expired entry and a read one leave the card, and an unread one stays. */
    @Test
    fun aPrunedEntryDoesNotKeepReadOnesOnTheCard() =
        runBlocking {
            val stored = listOf(record(READ_ID, 12uL), record(MESSAGE_ID, 200uL))
            withStored(stored) { fixture ->
                val texts = listOf(OLDER_ID to "expired text", READ_ID to "read text", MESSAGE_ID to "unread text")
                texts.forEachIndexed { index, (id, text) ->
                    val update = fixture.update.copy(messageIdHex = id, previewText = text)
                    // The short names differ, so each one is a real rewrite of the card.
                    assertTrue(LocalNotificationPresenter(context).show(update, shortNpub = { "s$index" }))
                }
                texts.forEach { (_, text) -> assertTrue(text, activeCardText().orEmpty().contains(text)) }
                fixture.bootstrap()
                fixture.awaitRuntimeEventSubscription()
                awaitMainLooper(AWAIT_TIMEOUT_MS) {
                    val text = activeCardText().orEmpty()
                    "expired text" !in text && "read text" !in text.replace("unread text", "")
                }
                assertTrue(activeCardText().orEmpty().contains("unread text"))
            }
        }

    /** A message that is not stored still alerts, as it did before agent turns were looked up by id. */
    @Test
    fun aMessageWithNoStoredRowStillAlerts() =
        runBlocking {
            withStored(listOf(record(READ_ID, 12uL))) { fixture ->
                fixture.bootstrap()
                fixture.awaitRuntimeEventSubscription()
                fixture.runWithMainLooperPumping {
                    fixture.appState.processNotificationUpdateForTest(fixture.update)
                }
                assertTrue(cardActive())
            }
        }

    /** Only an absent row reads as null; a stored one is found and failed storage still throws. */
    @Test
    fun onlyAnAbsentRowReadsAsNull() {
        val rows = listOf(record(READ_ID, 12uL))
        NotificationBootstrapTestFixture(
            context = context,
            groupIdHex = GROUP_ID,
            messageIdHex = MESSAGE_ID,
            onTimelineQuery = { _, query ->
                requireStoredCursor(query, rows)
                val beside = query.beforeMessageId != null || query.afterMessageId != null
                TimelinePageFfi(rows.takeUnless { beside }.orEmpty(), hasMoreBefore = false, hasMoreAfter = false)
            },
        ).use { fixture ->
            assertNull(fixture.marmot.timelineRowById(ACCOUNT_REF, GROUP_ID, OLDER_ID))
            assertEquals(READ_ID, fixture.marmot.timelineRowById(ACCOUNT_REF, GROUP_ID, READ_ID)?.messageIdHex)
        }
        NotificationBootstrapTestFixture(
            context = context,
            groupIdHex = GROUP_ID,
            messageIdHex = MESSAGE_ID,
            onTimelineQuery = { _, _ -> throw MarmotKitException.StorageBusy("busy") },
        ).use { fixture ->
            assertThrows(MarmotKitException.StorageBusy::class.java) {
                fixture.marmot.timelineRowById(ACCOUNT_REF, GROUP_ID, READ_ID)
            }
        }
    }

    /** Runs [block] against an app whose conversation holds only [rows] and was read up to [READ_ID]. */
    private suspend fun withStored(
        rows: List<TimelineMessageRecordFfi>,
        block: suspend (NotificationBootstrapTestFixture) -> Unit,
    ) = NotificationBootstrapTestFixture(
        context = context,
        groupIdHex = GROUP_ID,
        messageIdHex = MESSAGE_ID,
        emitStartupNotification = false,
        onChatListRow = { _, _ -> readRow(marker = READ_ID, unread = 1uL, firstUnread = MESSAGE_ID) },
        onTimelineMessages = { _, _ -> TimelinePageFfi(rows, hasMoreBefore = false, hasMoreAfter = false) },
    ).use { fixture -> block(fixture) }

    private companion object {
        val READ_ID = "bb".repeat(32)
    }
}
