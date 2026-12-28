package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.marmotkit.AccountKeyPackageInventoryEntryFfi
import dev.ipf.marmotkit.AccountKeyPackageLocalStateFfi
import dev.ipf.marmotkit.AccountKeyPackageRelayEventFfi
import dev.ipf.marmotkit.DeviceSecurityStatusFfi
import dev.ipf.marmotkit.KeyPackageSlotStatusFfi
import dev.ipf.whitenoise.android.state.QuantumSafeReadiness
import kotlinx.coroutines.CancellationException
import java.util.Locale

/** Result of reading [DeviceSecurityStatusFfi] during a KeyPackages refresh. */
internal data class DeviceSecurityReadOutcome(
    val status: DeviceSecurityStatusFfi?,
    val failed: Boolean,
)

/** The outcome of asking about a device that has no status, which is all a screen without an account can know. */
internal val NoDeviceStatus = DeviceSecurityReadOutcome(status = null, failed = false)

/**
 * Reads device security status without retaining stale slots if a refresh fails: on failure or unexpected
 * disappearance of previously loaded slots, clears slots and marks [DeviceSecurityReadOutcome.failed].
 */
internal suspend fun readDeviceSecurityStatus(
    previousStatus: DeviceSecurityStatusFfi?,
    load: suspend () -> DeviceSecurityStatusFfi?,
): DeviceSecurityReadOutcome =
    try {
        val loaded = load()
        val failed = loaded == null && previousStatus != null
        DeviceSecurityReadOutcome(status = if (failed) null else loaded, failed = failed)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        DeviceSecurityReadOutcome(status = null, failed = true)
    }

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

/** Human-readable ciphersuite summary for KeyPackage slot diagnostics. */
internal fun ciphersuiteSummary(ciphersuite: UShort): String =
    when (ciphersuite) {
        QuantumSafeReadiness.QUANTUM_SAFE_CIPHERSUITE -> "0x0020 · X-Wing + ML-DSA-44"
        QuantumSafeReadiness.CLASSICAL_CIPHERSUITE -> "0x0001 · X25519 + Ed25519"
        else -> String.format(Locale.US, "0x%04x", ciphersuite.toInt())
    }

/** One active KeyPackage slot on this device, enriched with any matching relay/local inventory entry. */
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
    val matchedEntry: AccountKeyPackageInventoryEntryFfi? = null,
)

/**
 * Splits KeyPackage inventory into this device's active slots, other relay-backed packages, and retained
 * local-only material, excluding only records matched to a displayed current slot.
 */
internal data class KeyPackagesPresentation(
    val currentSlots: List<KeyPackageCurrentSlot>,
    val otherPublished: List<AccountKeyPackageInventoryEntryFfi>,
    val retained: List<AccountKeyPackageInventoryEntryFfi>,
    private val kindByEventIdLower: Map<String, KeyPackageKind>,
    private val kindBySlotIdLower: Map<String, KeyPackageKind>,
    private val currentEventIdsLower: Set<String> = emptySet(),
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

    /** True when MDK marks [event] current or its event ID matches an active slot or local current entry. */
    fun isCurrentRelayEvent(event: AccountKeyPackageRelayEventFfi): Boolean {
        val normalizedId = normalizedHexOrNull(event.eventIdHex)
        return event.isCurrent || (normalizedId != null && normalizedId in currentEventIdsLower)
    }
}

private fun normalizedHexOrNull(raw: String?): String? = raw?.takeIf(String::isNotBlank)?.lowercase(Locale.ROOT)

/** Builds [KeyPackagesPresentation] from MDK's inventory and optional device security status. */
internal fun buildKeyPackagesPresentation(
    inventory: List<AccountKeyPackageInventoryEntryFfi>,
    deviceSecurityStatus: DeviceSecurityStatusFfi?,
): KeyPackagesPresentation {
    val retained = inventory.filter { it.localState != AccountKeyPackageLocalStateFfi.NOT_LOCAL && !it.record.relay }
    val localCurrentEventIds =
        inventory
            .filter { it.localState == AccountKeyPackageLocalStateFfi.CURRENT }
            .mapNotNull { normalizedHexOrNull(it.record.eventIdHex) }
            .toSet()
    val rawSlots = deviceSecurityStatus?.keyPackageSlots.orEmpty()
    if (rawSlots.isEmpty()) {
        return KeyPackagesPresentation(
            currentSlots = emptyList(),
            otherPublished = inventory.filter { it.record.relay },
            retained = retained,
            kindByEventIdLower = emptyMap(),
            kindBySlotIdLower = emptyMap(),
            currentEventIdsLower = localCurrentEventIds,
        )
    }
    val currentSlots =
        rawSlots
            .map { slot -> buildCurrentSlot(slot, inventory) }
            .sortedWith(compareBy<KeyPackageCurrentSlot> { it.kind.sortOrder }.thenBy { it.ciphersuite })
    val matchedEntries = currentSlots.mapNotNull { it.matchedEntry }.toSet()
    val publishedCurrentEventIds =
        currentSlots
            .filter { it.published }
            .mapNotNull { it.eventIdHex?.takeIf(String::isNotBlank)?.lowercase(Locale.ROOT) }
            .toSet()
    val otherPublished =
        inventory.filter { entry ->
            entry.record.relay &&
                entry !in matchedEntries &&
                entry.record.eventIdHex.lowercase(Locale.ROOT) !in publishedCurrentEventIds
        }
    return KeyPackagesPresentation(
        currentSlots = currentSlots,
        otherPublished = otherPublished,
        retained = retained,
        kindByEventIdLower = slotKindLookup(currentSlots) { it.eventIdHex },
        kindBySlotIdLower = slotKindLookup(currentSlots) { it.slotIdHex },
        currentEventIdsLower = localCurrentEventIds + publishedCurrentEventIds,
    )
}

private fun slotKindLookup(
    slots: List<KeyPackageCurrentSlot>,
    keyOf: (KeyPackageCurrentSlot) -> String?,
): Map<String, KeyPackageKind> =
    buildMap {
        slots.forEach { slot ->
            keyOf(slot)?.takeIf(String::isNotBlank)?.lowercase(Locale.ROOT)?.let { put(it, slot.kind) }
        }
    }

/** Maps one native [KeyPackageSlotStatusFfi] into display state paired with any matching inventory entry. */
private fun buildCurrentSlot(
    slot: KeyPackageSlotStatusFfi,
    inventory: List<AccountKeyPackageInventoryEntryFfi>,
): KeyPackageCurrentSlot {
    val matchedEntry = findMatchingEntry(slot, inventory)
    val matched = matchedEntry?.record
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
        matchedEntry = matchedEntry,
    )
}

/**
 * Matches a slot to its inventory entry strictly by explicit [KeyPackageSlotStatusFfi.eventIdHex] when present,
 * falling back to `slotIdHex` only when no event ID is recorded so a rotated package never attaches to an older event.
 */
private fun findMatchingEntry(
    slot: KeyPackageSlotStatusFfi,
    inventory: List<AccountKeyPackageInventoryEntryFfi>,
): AccountKeyPackageInventoryEntryFfi? {
    val slotEventId = slot.eventIdHex?.takeIf(String::isNotBlank)
    if (slotEventId != null) {
        return inventory.firstOrNull { it.record.eventIdHex.equals(slotEventId, ignoreCase = true) }
    }
    val slotId = slot.slotIdHex?.takeIf(String::isNotBlank)
    return slotId?.let { id ->
        inventory.firstOrNull { entry ->
            entry.localState == AccountKeyPackageLocalStateFfi.CURRENT &&
                entry.record.keyPackageId.equals(id, ignoreCase = true)
        }
    }
}
