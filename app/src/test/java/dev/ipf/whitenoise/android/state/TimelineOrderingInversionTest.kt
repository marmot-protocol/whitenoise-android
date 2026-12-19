package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.conversationControllerSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainMotionSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineOrderingInversionTest {
    @Test
    fun orphanReleaseTargetsPreservesWhoseBubbleIsGoneAndProjectionLanded() {
        val orphaned =
            orphanedOptimisticSendPreserveIds(
                optimisticSendPreserveIds = setOf("confirmed"),
                optimisticKeys = emptySet(),
                projectedMessageIds = setOf("confirmed"),
            )
        assertEquals(setOf("confirmed"), orphaned)
    }

    @Test
    fun orphanReleaseKeepsAPreserveWhileItsOptimisticBubbleStillCoexists() {
        val orphaned =
            orphanedOptimisticSendPreserveIds(
                optimisticSendPreserveIds = setOf("confirmed"),
                // The "Sent" bubble for this id is still on screen during handoff.
                optimisticKeys = setOf("msg:confirmed"),
                projectedMessageIds = setOf("confirmed"),
            )
        assertTrue(orphaned.isEmpty())
    }

    @Test
    fun orphanReleaseWaitsUntilTheProjectionActuallyExists() {
        val orphaned =
            orphanedOptimisticSendPreserveIds(
                optimisticSendPreserveIds = setOf("confirmed"),
                optimisticKeys = emptySet(),
                // Projection not yet applied — nothing to settle onto.
                projectedMessageIds = emptySet(),
            )
        assertTrue(orphaned.isEmpty())
    }

    @Test
    fun preserveOwnershipSurvivesControllerReplacementAndCanBeReleasedByTheReplacement() {
        val conversationPreserves = OptimisticSendPositionPreserves()
        conversationPreserves.add("confirmed")

        // AppState hands the retained owner to a replacement controller after the sender's leaves.
        val replacementControllerPreserves = conversationPreserves
        assertEquals(setOf("confirmed"), replacementControllerPreserves.snapshot())
        val released =
            replacementControllerPreserves.releaseOrphaned(
                optimisticKeys = emptySet(),
                projectedMessageIds = setOf("confirmed"),
            )
        assertEquals(setOf("confirmed"), released)
        assertTrue(conversationPreserves.snapshot().isEmpty())
    }

    @Test
    fun confirmedMediaBridgeBecomesPrunableAsSoonAsItsProjectionExists() {
        assertEquals(
            setOf("msg:confirmed"),
            confirmedOptimisticMessageKeys(
                optimisticKeys = setOf("msg:pending", "msg:confirmed"),
                projectedMessageIds = setOf("confirmed"),
            ),
        )
    }

    @Test
    fun controllerReplacementRoutesTheHandoffToTheNewestMatchingController() {
        data class AttachedController(
            val name: String,
            val conversation: String,
        )
        val old = AttachedController("old", "group")
        val replacement = AttachedController("replacement", "group")
        val unrelated = AttachedController("unrelated", "other")
        assertEquals(
            replacement,
            newestMatchingController(listOf(old, unrelated, replacement)) {
                it.conversation == "group"
            },
        )
    }

    @Test
    fun settlementPublishesOnceOnTheNextTurnAndCoalescesDuplicateRequests() =
        runTest {
            var publications = 1
            var settlementJob: Job? = null
            settlementJob =
                deferTimelinePositionSettlement(backgroundScope, settlementJob) {
                    publications += 1
                }
            val firstJob = settlementJob
            settlementJob =
                deferTimelinePositionSettlement(backgroundScope, settlementJob) {
                    publications += 1
                }
            assertSame(firstJob, settlementJob)
            assertEquals("the handoff snapshot must remain observable first", 1, publications)
            runCurrent()
            assertEquals("true projected order must publish exactly once afterward", 2, publications)
        }

    @Test
    fun confirmedSnapshotIsBuiltBeforeOrphanedPreservesAreReleased() {
        val publishBody = conversationControllerSource().functionBody("publishTimelineFromIndexesInternal")
        val snapshotHelperBody =
            mainMotionSource("state/TimelineIncrementalApply.kt").functionBody("publishTimelineSnapshot")
        val snapshotAssignment = publishBody.indexOf("publishTimelineSnapshot(")
        val orphanRelease = publishBody.indexOf("releaseOrphanedOptimisticSendPreserves()")
        val settlementSchedule = publishBody.indexOf("scheduleTimelinePositionSettlement()")
        assertTrue("publishTimelineSnapshot must assign timeline", "timeline =" in snapshotHelperBody)
        assertTrue("timeline snapshot assignment must exist", snapshotAssignment >= 0)
        assertTrue(
            "the confirmed row must publish once with its optimistic position before cleanup",
            orphanRelease > snapshotAssignment,
        )
        assertTrue(
            "cleanup must schedule a second observable publication in true order",
            settlementSchedule > orphanRelease,
        )
    }

    @Test
    fun mediaBridgeUsesTheTrackedOptimisticPreserveLifecycle() {
        val uploadBody = conversationControllerSource().functionBody("performMediaUpload")
        val bridgeInsert = uploadBody.indexOf("optimisticMessages[\"msg:\$confirmedId\"]")
        val trackedPreserve =
            uploadBody.indexOf("preserveOptimisticDisplayPosition(confirmedId, confirmedId)", startIndex = bridgeInsert)
        assertTrue("confirmed media bridge insertion must exist", bridgeInsert >= 0)
        assertTrue("media bridge overrides must be registered for orphan cleanup", trackedPreserve > bridgeInsert)
        assertTrue(
            "media completion must route reconciliation to the attached controller",
            uploadBody.indexOf(
                "appState.deliverConfirmedMediaHandoff(",
                startIndex = trackedPreserve,
            ) >
                trackedPreserve,
        )
        val handoffBody = conversationControllerSource().functionBody("acceptConfirmedMediaHandoff")
        assertTrue(
            "the receiving controller must prune the exact confirmed bridge",
            "optimisticMessages.remove(\"msg:\$confirmedId\")" in handoffBody,
        )
        assertTrue(
            "the receiving controller must publish without another engine event",
            "publishTimelineFromIndexes()" in handoffBody,
        )
    }

    @Test
    fun adjacentInversionsCaptureAnOverrideThatReversesEngineOrder() {
        // "older" displays below newer (override 200) but its engine time (100) is older: #1578.
        val older = projectedMsg("older", displayedAt = 200uL, timelineAt = 100uL, receivedAt = 100uL, order = 9uL)
        val newer = projectedMsg("newer", displayedAt = 150uL, timelineAt = 150uL, receivedAt = 150uL, order = 0uL)
        val inversion =
            adjacentTimelineInversions(
                listOf(older, newer).sortedWith(::compareTimelineMessages),
            ).single()
        assertEquals("newer", inversion.above.record.messageIdHex)
        assertEquals("older", inversion.below.record.messageIdHex)
        assertTrue(inversion.sourceTimelineInverted)
        assertTrue(inversion.arrivalInverted)
    }

    @Test
    fun adjacentInversionsCaptureSenderTimeSkewAgainstArrivalOrder() {
        // A delayed relay delivery is arrival-inverted but not source-inverted (#3).
        val delayedOlder =
            projectedMsg("older", displayedAt = 100uL, timelineAt = 100uL, receivedAt = 200uL, order = 0uL)
        val arrivedFirst =
            projectedMsg("newer", displayedAt = 150uL, timelineAt = 150uL, receivedAt = 100uL, order = 0uL)
        val inversion =
            adjacentTimelineInversions(
                listOf(delayedOlder, arrivedFirst).sortedWith(::compareTimelineMessages),
            ).single()
        assertFalse(inversion.sourceTimelineInverted)
        assertTrue(inversion.arrivalInverted)
    }

    @Test
    fun adjacentInversionsIgnoreChronologicalAndOptimisticPairs() {
        val older = projectedMsg("older", displayedAt = 100uL, timelineAt = 100uL, receivedAt = 100uL, order = 0uL)
        val newer = projectedMsg("newer", displayedAt = 150uL, timelineAt = 150uL, receivedAt = 150uL, order = 0uL)
        // An optimistic row has no projection yet, so it is never flagged.
        val optimistic = optimisticMsg("optimistic", recordedAt = 200uL, order = 1uL)
        assertTrue(adjacentTimelineInversions(listOf(older, newer, optimistic)).isEmpty())
    }

    /** Builds a received timeline message with the given displayed, timeline, received and ordering keys. */
    private fun projectedMsg(
        id: String,
        displayedAt: ULong,
        timelineAt: ULong,
        receivedAt: ULong,
        order: ULong,
    ): TimelineMessage {
        val projected =
            stateBTimelineRecord().copy(
                messageIdHex = id,
                sourceMessageIdHex = id,
                groupIdHex = "g",
                sender = "s",
                timelineAt = timelineAt,
                receivedAt = receivedAt,
            )
        return TimelineMessage(
            id = "msg:$id",
            record = record(id, recordedAt = displayedAt),
            status = MessageStatus.Sent,
            projected = projected,
            timelineOrder = order,
        )
    }

    private fun optimisticMsg(
        id: String,
        recordedAt: ULong,
        order: ULong,
    ): TimelineMessage =
        TimelineMessage(
            id = "msg:$id",
            record = record(id, recordedAt = recordedAt),
            status = MessageStatus.Pending,
            timelineOrder = order,
        )

    /** Builds an empty received message record with the given id and recording time. */
    private fun record(
        id: String,
        recordedAt: ULong,
    ): AppMessageRecordFfi =
        stateBMessageRecord().copy(
            messageIdHex = id,
            direction = "received",
            groupIdHex = "g",
            sender = "s",
            recordedAt = recordedAt,
            receivedAt = recordedAt,
        )
}
