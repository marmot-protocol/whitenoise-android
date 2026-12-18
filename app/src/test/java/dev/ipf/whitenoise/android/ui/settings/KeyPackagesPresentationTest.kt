package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.marmotkit.AccountKeyPackageFfi
import dev.ipf.marmotkit.AccountKeyPackageInventoryEntryFfi
import dev.ipf.marmotkit.AccountKeyPackageLocalStateFfi
import dev.ipf.marmotkit.AccountKeyPackageRelayEventFfi
import dev.ipf.marmotkit.DeviceSecurityStatusFfi
import dev.ipf.marmotkit.KeyPackageSlotStatusFfi
import dev.ipf.whitenoise.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyPackagesPresentationTest {
    @Test fun sortsQuantumSafeBeforeClassicalAndDeduplicatesCurrentSlotsFromOtherPublished() {
        val pqEventId = "aa".repeat(32)
        val classicalEventId = "bb".repeat(32)
        val otherDeviceEventId = "cc".repeat(32)
        val retainedRef = "dd".repeat(32)

        val status = dualSlotStatus(classicalEventId.uppercase(), pqEventId)
        val inventory =
            listOf(
                entry(
                    record(keyPackageId = "slot-pq", eventIdHex = pqEventId, bytes = 2400uL, relay = true),
                    AccountKeyPackageLocalStateFfi.CURRENT,
                ),
                entry(
                    record(keyPackageId = "slot-classical", eventIdHex = classicalEventId, bytes = 512uL, relay = true),
                    AccountKeyPackageLocalStateFfi.OTHER_OWNED,
                ),
                entry(
                    record(keyPackageId = "other-slot", eventIdHex = otherDeviceEventId, bytes = 512uL, relay = true),
                    AccountKeyPackageLocalStateFfi.NOT_LOCAL,
                ),
                entry(
                    record(
                        keyPackageId = "retained-slot",
                        keyPackageRefHex = retainedRef,
                        eventIdHex = "",
                        relay = false,
                    ),
                    AccountKeyPackageLocalStateFfi.RETAINED_PRIVATE_MATERIAL,
                ),
            )

        val presentation = buildKeyPackagesPresentation(inventory, status)

        assertTrue(presentation.hasCurrentSlots)
        assertEquals(
            listOf(KeyPackageKind.QUANTUM_SAFE, KeyPackageKind.CLASSICAL),
            presentation.currentSlots.map { it.kind },
        )
        assertEquals(2400uL, presentation.currentSlots[0].keyPackageBytes)
        assertEquals(listOf(otherDeviceEventId), presentation.otherPublished.map { it.record.eventIdHex })
        assertEquals(listOf(retainedRef), presentation.retained.map { it.record.keyPackageRefHex })
    }

    private fun dualSlotStatus(
        classicalEventId: String,
        pqEventId: String,
    ) = DeviceSecurityStatusFfi(
        deviceGroup = null,
        accountPqKeyHashHex = "ee".repeat(32),
        keyPackageSlots =
            listOf(
                slot(
                    ciphersuite = 0x0001u,
                    primary = true,
                    slotIdHex = "slot-classical",
                    published = true,
                    eventIdHex = classicalEventId,
                ),
                slot(
                    ciphersuite = 0x0020u,
                    primary = false,
                    slotIdHex = "slot-pq",
                    published = true,
                    eventIdHex = pqEventId,
                    pqHash = "ee".repeat(32),
                ),
            ),
    )

    @Test fun classifiesRelayHistoryAuthoritativelyWithoutGuessingFromPayloadSize() {
        val pqEventId = "aa".repeat(32)
        val status =
            DeviceSecurityStatusFfi(
                deviceGroup = null,
                accountPqKeyHashHex = "ee".repeat(32),
                keyPackageSlots =
                    listOf(
                        slot(
                            ciphersuite = 0x0020u,
                            primary = false,
                            slotIdHex = "slot-pq",
                            published = true,
                            eventIdHex = pqEventId,
                            pqHash = "ee".repeat(32),
                        ),
                    ),
            )
        val presentation = buildKeyPackagesPresentation(emptyList(), status)

        val matchedByEvent = relayEvent(eventIdHex = pqEventId.uppercase(), keyPackageId = "other", bytes = 128uL)
        val matchedBySlot = relayEvent(eventIdHex = "ff".repeat(32), keyPackageId = "SLOT-PQ", bytes = 128uL)
        val unmatchedLarge = relayEvent(eventIdHex = "99".repeat(32), keyPackageId = "unknown-slot", bytes = 4096uL)

        assertEquals(KeyPackageKind.QUANTUM_SAFE, presentation.kindForRelayEvent(matchedByEvent))
        assertEquals(KeyPackageKind.QUANTUM_SAFE, presentation.kindForRelayEvent(matchedBySlot))
        assertEquals(KeyPackageKind.UNKNOWN, presentation.kindForRelayEvent(unmatchedLarge))
    }

    @Test fun formatsCiphersuiteSummariesAndSlotStatusLabels() {
        assertEquals("0x0020 · X-Wing + ML-DSA-44", ciphersuiteSummary(0x0020u))
        assertEquals("0x0001 · X25519 + Ed25519", ciphersuiteSummary(0x0001u))
        assertEquals("0x0021", ciphersuiteSummary(0x0021u))

        val base =
            KeyPackageCurrentSlot(
                ciphersuite = 0x0020u,
                kind = KeyPackageKind.QUANTUM_SAFE,
                primary = false,
                slotIdHex = null,
                published = false,
                replacementPending = false,
                eventIdHex = null,
                publishedAt = null,
                accountPqKeyHashHex = null,
                keyPackageBytes = null,
                sourceRelays = emptyList(),
            )
        assertEquals(R.string.key_package_status_not_published, slotStatusLabelRes(base))
        assertEquals(R.string.key_package_status_published, slotStatusLabelRes(base.copy(published = true)))
        assertEquals(
            R.string.key_package_status_updating,
            slotStatusLabelRes(base.copy(published = true, replacementPending = true)),
        )
    }

    /** Leaves unmatched retired `CURRENT` entries visible and skips slot-ID fallback when `eventIdHex` is set. */
    @Test fun unmatchedRetiredCurrentEntryStaysVisibleAndExplicitEventIdDoesNotFallbackToSlotId() {
        val oldEventId = "11".repeat(32)
        val rotatedEventId = "22".repeat(32)
        val retiredEventId = "33".repeat(32)
        val status =
            DeviceSecurityStatusFfi(
                deviceGroup = null,
                accountPqKeyHashHex = "ee".repeat(32),
                keyPackageSlots =
                    listOf(
                        slot(
                            ciphersuite = 0x0020u,
                            primary = false,
                            slotIdHex = "slot-pq",
                            published = true,
                            eventIdHex = oldEventId,
                            pqHash = "ee".repeat(32),
                        ),
                    ),
            )
        val inventory =
            listOf(
                entry(
                    record(keyPackageId = "slot-pq", eventIdHex = rotatedEventId, bytes = 2400uL, relay = true),
                    AccountKeyPackageLocalStateFfi.CURRENT,
                ),
                entry(
                    record(keyPackageId = "retired-0021", eventIdHex = retiredEventId, bytes = 2600uL, relay = true),
                    AccountKeyPackageLocalStateFfi.CURRENT,
                ),
            )

        val presentation = buildKeyPackagesPresentation(inventory, status)

        assertEquals(null, presentation.currentSlots.single().matchedEntry)
        assertEquals(listOf(rotatedEventId, retiredEventId), presentation.otherPublished.map { it.record.eventIdHex })
    }

    /** Treats relay events matching an active slot or local CURRENT entry as current even when `isCurrent` is false. */
    @Test fun relayHistoryCurrentDetectionMatchesActiveSlotAndLocalCurrentEventIds() {
        val pqEventId = "aa".repeat(32)
        val localCurrentEventId = "bb".repeat(32)
        val olderEventId = "cc".repeat(32)
        val status =
            DeviceSecurityStatusFfi(
                deviceGroup = null,
                accountPqKeyHashHex = "ee".repeat(32),
                keyPackageSlots =
                    listOf(
                        slot(0x0020u, primary = false, slotIdHex = "slot-pq", published = true, eventIdHex = pqEventId),
                    ),
            )
        val inventory =
            listOf(
                entry(
                    record(keyPackageId = "slot-local", eventIdHex = localCurrentEventId, relay = true),
                    AccountKeyPackageLocalStateFfi.CURRENT,
                ),
            )
        val presentation = buildKeyPackagesPresentation(inventory, status)

        assertTrue(presentation.isCurrentRelayEvent(relayEvent(pqEventId.uppercase(), "slot-pq", 2400uL)))
        assertTrue(presentation.isCurrentRelayEvent(relayEvent(localCurrentEventId, "slot-local", 2400uL)))
        assertFalse(presentation.isCurrentRelayEvent(relayEvent(olderEventId, "slot-pq", 2400uL)))
    }

    private fun slot(
        ciphersuite: UShort,
        primary: Boolean,
        slotIdHex: String,
        published: Boolean,
        eventIdHex: String?,
        pqHash: String? = null,
    ) = KeyPackageSlotStatusFfi(
        ciphersuite = ciphersuite,
        primary = primary,
        slotIdHex = slotIdHex,
        published = published,
        eventIdHex = eventIdHex,
        publishedAt = if (published) 1_700_000_000uL else null,
        replacementPending = false,
        accountPqKeyHashHex = pqHash,
    )

    private fun record(
        keyPackageId: String,
        eventIdHex: String,
        keyPackageRefHex: String = "34".repeat(32),
        bytes: ULong = 128uL,
        relay: Boolean,
    ) = AccountKeyPackageFfi(
        accountRef = "acct",
        accountIdHex = "12".repeat(32),
        keyPackageId = keyPackageId,
        keyPackageRefHex = keyPackageRefHex,
        eventIdHex = eventIdHex,
        publishedAt = 1_700_000_000uL,
        keyPackageBytes = bytes,
        sourceRelays = if (relay) listOf("wss://relay.example") else emptyList(),
        local = true,
        relay = relay,
    )

    private fun entry(
        record: AccountKeyPackageFfi,
        localState: AccountKeyPackageLocalStateFfi,
    ) = AccountKeyPackageInventoryEntryFfi(record = record, localState = localState)

    private fun relayEvent(
        eventIdHex: String,
        keyPackageId: String,
        bytes: ULong,
    ) = AccountKeyPackageRelayEventFfi(
        accountIdHex = "12".repeat(32),
        keyPackageId = keyPackageId,
        keyPackageRefHex = "77".repeat(32),
        eventIdHex = eventIdHex,
        createdAt = 1_700_000_000uL,
        keyPackageBytes = bytes,
        sourceRelays = listOf("wss://relay.example"),
        isCurrent = false,
    )
}
