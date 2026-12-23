package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ExistingDirectConversationFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessageDirectChatResolution
import dev.ipf.whitenoise.android.ui.chats.newchat.dmChatItem
import dev.ipf.whitenoise.android.ui.chats.newchat.existingDirectChatFromProvenance
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises how the shared Android resolver consumes MDK's durable per-peer answer. */
class DirectChatIndexedResolutionTest {
    /** A retained, low-activity match is validated without reading the unrelated, newer chats. */
    @Test fun matchingIndexedChatIsTheOnlyRead() =
        runTest {
            val target = chat("target", activity = 1uL)
            val reads = mutableListOf<String>()
            val result =
                resolveIndexedDirectChat(
                    lookup = match(target),
                    indexedItem = target,
                    excludingGroupIdHex = null,
                    retained = { List(40) { chat("unrelated-$it", activity = (it + 2).toULong()) } },
                    compatibility = { emptyList() },
                ) { id ->
                    reads += id
                    if (id == target.id) open(target) else missing
                }
            assertEquals(listOf(target.id), reads)
            assertEquals(target, result.item)
        }

    /** A higher-activity archived native match cannot bypass the active Android match. */
    @Test fun activeMatchStillOutranksArchivedIndexedChat() =
        runTest {
            val archived = chat("archived", activity = 30uL, archived = true)
            val active = chat("active", activity = 1uL)
            val result =
                resolveIndexedDirectChat(
                    lookup = match(archived),
                    indexedItem = archived,
                    excludingGroupIdHex = null,
                    retained = { listOf(active) },
                    compatibility = { emptyList() },
                ) { id ->
                    assertEquals(active.id, id)
                    open(active)
                }
            assertEquals(active, result.item)
        }

    /** A cached archived fallback must wait for active rows missing from the compatibility candidates. */
    @Test fun uncachedActiveMatchOutranksCachedArchivedFallback() =
        runTest {
            val indexed = chat("invalid-indexed", activity = 30uL)
            val active = chat("uncached-active", activity = 20uL)
            val archived = chat("cached-archived", activity = 40uL, archived = true)
            val reads = mutableListOf<String>()
            val result =
                resolveIndexedDirectChat(
                    lookup = match(indexed),
                    indexedItem = indexed,
                    retained = { listOf(indexed, active, archived) },
                    compatibility = { listOf(archived) },
                ) { id ->
                    reads += id
                    when (id) {
                        active.id -> open(active)
                        archived.id -> open(archived)
                        else -> missing
                    }
                }
            assertEquals(active, result.item)
            assertTrue(reads.containsAll(listOf(indexed.id, active.id)))
            assertEquals(reads.distinct(), reads)
        }

    /** The actual native failure boundary preserves fallback and never grants creation after a retained miss. */
    @Test fun failedNativeReadsCannotCreateOnARetainedMiss() =
        runTest {
            val failures =
                listOf(
                    MarmotKitException.DirectConversationIndexNotReady(),
                    MarmotKitException.UnknownAccount("account"),
                )
            for (failure in failures) {
                val lookup = readDirectChatLookup { throw failure }
                val result =
                    resolveIndexedDirectChat(
                        lookup = lookup,
                        indexedItem = null,
                        retained = { emptyList() },
                        compatibility = { error("a native failure cannot be a canonical miss") },
                    ) { error("no retained groups to read") }
                assertEquals(DirectLookup.Unavailable, lookup)
                assertFalse(result.createRequired)
            }
        }

    /** The indexed pending invite is checked and still follows Android's existing creation decision. */
    @Test fun pendingIndexedInviteDoesNotOpenAsAccepted() =
        runTest {
            val pending = chat("invited", activity = 1uL, pending = true)
            val result =
                resolveIndexedDirectChat(
                    lookup = match(pending),
                    indexedItem = pending,
                    excludingGroupIdHex = null,
                    retained = { emptyList() },
                    compatibility = { emptyList() },
                ) { id ->
                    assertEquals(pending.id, id)
                    missing
                }
            assertNull(result.item)
            assertTrue(result.createRequired)
        }

    /** A definite miss checks only Android rows that cannot be represented in the native kind index. */
    @Test fun indexedMissOnlyChecksLegacyCompatibilityRows() =
        runTest {
            val legacy = chat("legacy", activity = 1uL)
            val result =
                resolveIndexedDirectChat(
                    lookup = DirectLookup.Absent,
                    indexedItem = null,
                    excludingGroupIdHex = null,
                    retained = { error("a canonical miss must skip the ordinary retained rows") },
                    compatibility = { compareOrder ->
                        assertFalse(compareOrder)
                        listOf(legacy)
                    },
                ) { id ->
                    assertEquals(legacy.id, id)
                    open(legacy)
                }
            assertEquals(legacy, result.item)
        }

    /** A later authoritative read can confirm the indexed group has since been left. */
    @Test fun indexedChatRequiresSameGroupConfirmationBeforeReplacement() =
        runTest {
            val roster = listOf(StateRecords.groupMember("local", local = true), StateRecords.groupMember("peer"))
            val target = dmChatItem("indexed-chat", "local", roster)
            val current = AppliedGroupDetails(target.group, roster)
            val left = current.copy(group = target.group.copy(selfMembership = SelfMembershipFfi.LEFT))
            val unavailable = NewMessageDirectChatResolution(item = null, createRequired = false)
            val cases =
                listOf(
                    current to open(target),
                    left to missing,
                    left.copy(group = left.group.copy(groupIdHex = "other-chat")) to unavailable,
                    null to unavailable,
                )
            for ((details, expected) in cases) {
                var detailReads = 0
                val result =
                    resolveIndexedDirectChat(
                        lookup = match(target),
                        indexedItem = target,
                        retained = { listOf(target) },
                        compatibility = { emptyList() },
                    ) { id ->
                        existingDirectChatFromProvenance(
                            provenanceGroupIdHex = id,
                            targetReference = "peer",
                            activeAccountIdHex = "local",
                            equivalentTarget = { false },
                            chatItemForGroup = { key -> target.takeIf { key == it.id } },
                            authoritativeGroupDetails = { key ->
                                assertEquals(target.id, key)
                                detailReads++
                                details
                            },
                        )
                    }
                assertEquals(1, detailReads)
                assertEquals(
                    "Authoritative group: ${details?.group?.groupIdHex}, membership: ${details?.group?.selfMembership}",
                    expected,
                    result,
                )
            }
        }

    /** A definitive miss without any legacy candidates can create without a group-details read. */
    @Test fun indexedMissCanCreateWithoutLookingUpOrdinaryChats() =
        runTest {
            val result =
                resolveIndexedDirectChat(
                    lookup = DirectLookup.Absent,
                    indexedItem = null,
                    retained = { error("ordinary retained rows must not be read") },
                    compatibility = { emptyList() },
                ) { error("no group-details reads") }
            assertTrue(result.createRequired)
        }

    /** A failed or timed-out index can still find a retained match; a fallback miss cannot create. */
    @Test fun unavailableIndexChecksRetainedRowsAndFailsClosedOnAMiss() =
        runTest {
            val result =
                resolveIndexedDirectChat(
                    lookup = DirectLookup.Unavailable,
                    indexedItem = null,
                    excludingGroupIdHex = null,
                    retained = { listOf(chat("unrelated", activity = 1uL)) },
                    compatibility = { error("unavailable lookup must scan retained rows") },
                ) { id ->
                    assertEquals("unrelated", id)
                    missing
                }
            assertNull(result.item)
            assertFalse(result.createRequired)
        }

    /** An indexed match without a current row is not a definitive miss. */
    @Test fun unavailableIndexedRowCannotCreateADuplicate() =
        runTest {
            val result =
                resolveIndexedDirectChat(
                    lookup = match(chat("outside-window", activity = 1uL)),
                    indexedItem = null,
                    excludingGroupIdHex = null,
                    retained = { emptyList() },
                    compatibility = { emptyList() },
                ) { error("no readable group row") }
            assertFalse(result.createRequired)
        }

    private val missing = NewMessageDirectChatResolution(item = null, createRequired = true)

    /** Builds a retained/presented row with the matching native order fields. */
    private fun chat(
        id: String,
        activity: ULong,
        archived: Boolean = false,
        pending: Boolean = false,
    ): ChatListItem =
        dmChatItem(
            id,
            "local",
            members = emptyList(),
            archived = archived,
            activitySortAt = activity,
            pendingConfirmation = pending,
        )

    /** Projects the typed result the native per-peer index would return for this row. */
    private fun match(item: ChatListItem): DirectLookup.Match =
        DirectLookup.Match(
            ExistingDirectConversationFfi(
                groupIdHex = item.id,
                reusable = true,
                lifecycleState = GroupLifecycleStateFfi.STABLE,
                selfMembership = SelfMembershipFfi.MEMBER,
                pendingConfirmation = item.group.pendingConfirmation,
                leaveRequestPending = false,
                disbanding = false,
                archived = item.group.archived,
                activitySortAt = requireNotNull(item.projection).activitySortAt,
            ),
        )

    /** Simulates the result of validating the candidate's current group details. */
    private fun open(item: ChatListItem) = NewMessageDirectChatResolution(item = item, createRequired = false)
}
