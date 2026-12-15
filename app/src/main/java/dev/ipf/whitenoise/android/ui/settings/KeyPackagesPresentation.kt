package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.marmotkit.AccountKeyPackageFfi
import dev.ipf.marmotkit.AccountKeyPackageInventoryEntryFfi
import dev.ipf.marmotkit.AccountKeyPackageLocalStateFfi
import dev.ipf.marmotkit.AccountKeyPackageRelayEventFfi
import dev.ipf.marmotkit.DeviceSecurityStatusFfi
import dev.ipf.marmotkit.KeyPackageSlotStatusFfi
import dev.ipf.whitenoise.android.state.QuantumSafeReadiness
import java.util.Locale

/** Display classification for a KeyPackage ciphersuite. */
internal enum class KeyPackageKind(
    val sortOrder: Int,
) {
    QUANTUM_SAFE(0),
    CLASSICAL(1),
    UNKNOWN(2),
}

/** Classifies a KeyPackage ciphersuite from authoritative MDK slot metadata. */
internal fun keyPackageKindForCiphersuite(ciphersuite: UShort): KeyPackageKind =
    when {
        QuantumSafeReadiness.isOperatedQuantumSafe(ciphersuite) -> KeyPackageKind.QUANTUM_SAFE
        ciphersuite == QuantumSafeReadiness.CLASSICAL_CIPHERSUITE -> KeyPackageKind.CLASSICAL
        else -> KeyPackageKind.UNKNOWN
    }

/** Human-readable ciphersuite summary matching iOS/macOS key-package diagnostics. */
internal fun ciphersuiteSummary(ciphersuite: UShort): String =
    when (ciphersuite) {
        QuantumSafeReadiness.QUANTUM_SAFE_CIPHERSUITE -> "0x0020 · X-Wing + ML-DSA-44"
        QuantumSafeReadiness.CLASSICAL_CIPHERSUITE -> "0x0001 · X25519 + Ed25519"
        else -> String.format(Locale.US, "0x%04x", ciphersuite.toInt())
    }

/** One active KeyPackage slot on this device, enriched with any matching relay/local inventory record. */
internal data class KeyPackageCurrentSlot(
    val ciphersuite: UShort,
    val kind: KeyPackageKind,
    val primary: Boolean,
    val slotIdHex: String?,
    val published: Boolean,
    val replacementPending: Boolean,
    val eventIdHex: String?,
    val publishedAt: ULong?,
    val accountPqKeyHashHex: String?,
    val keyPackageBytes: ULong?,
    val sourceRelays: List<String>,
)

/**
 * Splits KeyPackage inventory into this device's active slots, other relay-backed packages, and retained
 * local-only material, deduplicating current slots out of the relay list by state and event ID.
 */
internal data class KeyPackagesPresentation(
    val currentSlots: List<KeyPackageCurrentSlot>,
    val otherPublished: List<AccountKeyPackageInventoryEntryFfi>,
    val retained: List<AccountKeyPackageInventoryEntryFfi>,
    private val kindByEventIdLower: Map<String, KeyPackageKind>,
    private val kindBySlotIdLower: Map<String, KeyPackageKind>,
) {
    val hasCurrentSlots: Boolean get() = currentSlots.isNotEmpty()

    /**
     * Authoritative kind lookup for an inventory or relay-history entry: matches exact event ID first,
     * then slot d-tag, and classifies unmatched history as [KeyPackageKind.UNKNOWN] rather than guessing.
     */
    fun kindFor(
        eventIdHex: String,
        keyPackageId: String,
    ): KeyPackageKind {
        val byEvent = eventIdHex.takeIf(String::isNotBlank)?.lowercase(Locale.ROOT)?.let(kindByEventIdLower::get)
        if (byEvent != null) return byEvent
        val bySlot = keyPackageId.takeIf(String::isNotBlank)?.lowercase(Locale.ROOT)?.let(kindBySlotIdLower::get)
        return bySlot ?: KeyPackageKind.UNKNOWN
    }

    /** Convenience lookup for a relay-history event. */
    fun kindForRelayEvent(event: AccountKeyPackageRelayEventFfi): KeyPackageKind =
        kindFor(
            eventIdHex = event.eventIdHex,
            keyPackageId = event.keyPackageId,
        )
}

/** Builds [KeyPackagesPresentation] from MDK's inventory and optional device security status. */
internal fun buildKeyPackagesPresentation(
    inventory: List<AccountKeyPackageInventoryEntryFfi>,
    deviceSecurityStatus: DeviceSecurityStatusFfi?,
): KeyPackagesPresentation {
    val retained = inventory.filter { it.localState != AccountKeyPackageLocalStateFfi.NOT_LOCAL && !it.record.relay }
    val rawSlots = deviceSecurityStatus?.keyPackageSlots.orEmpty()
    if (rawSlots.isEmpty()) {
        return KeyPackagesPresentation(
            currentSlots = emptyList(),
            otherPublished = inventory.filter { it.record.relay },
            retained = retained,
            kindByEventIdLower = emptyMap(),
            kindBySlotIdLower = emptyMap(),
        )
    }
    val currentSlots =
        rawSlots
            .map { slot -> buildCurrentSlot(slot, inventory) }
            .sortedWith(compareBy<KeyPackageCurrentSlot> { it.kind.sortOrder }.thenBy { it.ciphersuite })
    val kindByEventIdLower =
        buildMap {
            currentSlots.forEach { slot ->
                slot.eventIdHex
                    ?.takeIf(String::isNotBlank)
                    ?.lowercase(Locale.ROOT)
                    ?.let { put(it, slot.kind) }
            }
        }
    val kindBySlotIdLower =
        buildMap {
            currentSlots.forEach { slot ->
                slot.slotIdHex
                    ?.takeIf(String::isNotBlank)
                    ?.lowercase(Locale.ROOT)
                    ?.let { put(it, slot.kind) }
            }
        }
    val publishedCurrentEventIds =
        currentSlots
            .filter { it.published }
            .mapNotNull { it.eventIdHex?.takeIf(String::isNotBlank)?.lowercase(Locale.ROOT) }
            .toSet()
    val otherPublished =
        inventory.filter { entry ->
            entry.record.relay &&
                entry.localState != AccountKeyPackageLocalStateFfi.CURRENT &&
                entry.record.eventIdHex.lowercase(Locale.ROOT) !in publishedCurrentEventIds
        }
    return KeyPackagesPresentation(
        currentSlots = currentSlots,
        otherPublished = otherPublished,
        retained = retained,
        kindByEventIdLower = kindByEventIdLower,
        kindBySlotIdLower = kindBySlotIdLower,
    )
}

private fun buildCurrentSlot(
    slot: KeyPackageSlotStatusFfi,
    inventory: List<AccountKeyPackageInventoryEntryFfi>,
): KeyPackageCurrentSlot {
    val matched: AccountKeyPackageFfi? = findMatchingRecord(slot, inventory)
    val eventId = slot.eventIdHex?.takeIf(String::isNotBlank) ?: matched?.eventIdHex?.takeIf(String::isNotBlank)
    return KeyPackageCurrentSlot(
        ciphersuite = slot.ciphersuite,
        kind = keyPackageKindForCiphersuite(slot.ciphersuite),
        primary = slot.primary,
        slotIdHex = slot.slotIdHex?.takeIf(String::isNotBlank),
        published = slot.published,
        replacementPending = slot.replacementPending,
        eventIdHex = eventId,
        publishedAt = slot.publishedAt ?: matched?.publishedAt?.takeIf { it > 0uL },
        accountPqKeyHashHex = slot.accountPqKeyHashHex?.takeIf(String::isNotBlank),
        keyPackageBytes = matched?.keyPackageBytes?.takeIf { it > 0uL },
        sourceRelays = matched?.sourceRelays.orEmpty(),
    )
}

private fun findMatchingRecord(
    slot: KeyPackageSlotStatusFfi,
    inventory: List<AccountKeyPackageInventoryEntryFfi>,
): AccountKeyPackageFfi? {
    val slotEventId = slot.eventIdHex?.takeIf(String::isNotBlank)
    val byEvent =
        slotEventId?.let { id ->
            inventory.firstOrNull { it.record.eventIdHex.equals(id, ignoreCase = true) }?.record
        }
    val slotId = slot.slotIdHex?.takeIf(String::isNotBlank)
    return byEvent ?: slotId?.let { id ->
        inventory
            .firstOrNull { entry ->
                entry.localState == AccountKeyPackageLocalStateFfi.CURRENT &&
                    entry.record.keyPackageId.equals(id, ignoreCase = true)
            }?.record
    }
}
