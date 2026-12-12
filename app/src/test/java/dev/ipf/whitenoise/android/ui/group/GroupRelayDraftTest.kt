package dev.ipf.whitenoise.android.ui.group

import dev.ipf.marmotkit.RelayProbeFfi
import dev.ipf.marmotkit.RelayProbeStatusFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The admin relay draft's editing rules (mdk#1369); MDK still validates the list it is given. */
class GroupRelayDraftTest {
    @Test fun addingCanonicalizesAndRefusesRepeatsInsecureAndOverflow() {
        val draft = groupRelayDraftOf(listOf(A))
        val added = draft.add("  WSS://Third.Example.net  ") as GroupRelayAddResult.Added
        assertEquals(listOf(A, "wss://third.example.net"), added.draft.relays)
        assertEquals(GroupRelayAddResult.Duplicate, added.draft.add("wss://THIRD.example.net"))
        assertEquals(GroupRelayAddResult.Invalid, draft.add("ws://plain.example.net"))
        assertEquals(GroupRelayAddResult.Invalid, draft.add("wss://127.0.0.1"))
        assertEquals(GroupRelayAddResult.Invalid, draft.add("not a url"))
        val full = GroupRelayDraft((1..GROUP_RELAYS_MAX).map { "wss://r$it.example.com" })
        assertEquals(GroupRelayAddResult.Full, full.add("wss://one-more.example.com"))
    }

    @Test fun theLastRelayCannotBeRemoved() {
        val single = groupRelayDraftOf(listOf(A))
        assertFalse(single.canRemove())
        assertEquals(single, single.remove(A))
        assertEquals(listOf(B), groupRelayDraftOf(listOf(A, B)).remove(A).relays)
    }

    @Test fun diffComparesCanonicalAddressesAndGatesSaving() {
        val committed = listOf(A, B)
        assertTrue(groupRelayDraftOf(committed).diffFrom(committed).isEmpty)
        assertFalse(groupRelayDraftOf(committed).canSave(committed))
        val respelled = GroupRelayDraft(listOf("wss://RELAY.example.com/", B))
        assertFalse(respelled.canSave(committed))
        val edited = GroupRelayDraft(listOf(B, C))
        assertEquals(GroupRelayDiff(added = listOf(C), removed = listOf(A)), edited.diffFrom(committed))
        assertTrue(edited.canSave(committed))
        assertFalse(GroupRelayDraft(emptyList()).canSave(committed))
    }

    @Test fun onlyRefusedOrSilentAddedRelaysBlockASave() {
        val diff = GroupRelayDiff(added = listOf(B, C), removed = emptyList())
        val probes =
            listOf(
                RelayProbeFfi(A, RelayProbeStatusFfi.UNREACHABLE, null, false, false, false),
                RelayProbeFfi(B, RelayProbeStatusFfi.RESTRICTED, "PaymentRequired", false, false, false),
                RelayProbeFfi(C, RelayProbeStatusFfi.REFUSED, "unsafe", false, false, false),
            )
        assertEquals(listOf(C), blockingProbes(diff, probes).map { it.relay })
    }

    private companion object {
        const val A = "wss://relay.example.com"
        const val B = "wss://second.example.org"
        const val C = "wss://third.example.net"
    }
}
