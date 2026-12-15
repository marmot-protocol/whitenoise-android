package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.DeviceSecurityStatusFfi
import dev.ipf.marmotkit.KeyPackageSlotStatusFfi
import dev.ipf.marmotkit.MarmotEventFfi
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuantumSafeReadinessTest {
    @Test fun publishedOperatedQuantumSafeSlotWithPqKeyIsReady() {
        val status =
            DeviceSecurityStatusFfi(
                deviceGroup = null,
                accountPqKeyHashHex = "ab".repeat(32),
                keyPackageSlots =
                    listOf(
                        slot(ciphersuite = 0x0001u, primary = true, published = true, pqHash = null),
                        slot(ciphersuite = 0x0020u, primary = false, published = true, pqHash = "ab".repeat(32)),
                    ),
            )
        assertTrue(QuantumSafeReadiness.isReady(status))
    }

    @Test fun retiredOrClassicalOrUnpublishedOrMissingPqKeyIsNotReady() {
        val classicalOnly =
            DeviceSecurityStatusFfi(
                deviceGroup = null,
                accountPqKeyHashHex = "ab".repeat(32),
                keyPackageSlots = listOf(slot(0x0001u, primary = true, published = true, pqHash = "ab".repeat(32))),
            )
        val retired0021 =
            DeviceSecurityStatusFfi(
                deviceGroup = null,
                accountPqKeyHashHex = "ab".repeat(32),
                keyPackageSlots = listOf(slot(0x0021u, primary = false, published = true, pqHash = "ab".repeat(32))),
            )
        val retired0022 =
            DeviceSecurityStatusFfi(
                deviceGroup = null,
                accountPqKeyHashHex = "ab".repeat(32),
                keyPackageSlots = listOf(slot(0x0022u, primary = false, published = true, pqHash = "ab".repeat(32))),
            )
        val unpublishedPq =
            DeviceSecurityStatusFfi(
                deviceGroup = null,
                accountPqKeyHashHex = "ab".repeat(32),
                keyPackageSlots = listOf(slot(0x0020u, primary = false, published = false, pqHash = "ab".repeat(32))),
            )
        val missingHash =
            DeviceSecurityStatusFfi(
                deviceGroup = null,
                accountPqKeyHashHex = null,
                keyPackageSlots = listOf(slot(0x0020u, primary = false, published = true, pqHash = "  ")),
            )

        assertFalse(QuantumSafeReadiness.isReady(null))
        assertFalse(QuantumSafeReadiness.isReady(classicalOnly))
        assertFalse(QuantumSafeReadiness.isReady(retired0021))
        assertFalse(QuantumSafeReadiness.isReady(retired0022))
        assertFalse(QuantumSafeReadiness.isReady(unpublishedPq))
        assertFalse(QuantumSafeReadiness.isReady(missingHash))
    }

    @Test fun deviceSecurityEventFilterMatchesOnlyActiveAccountRelevantEvents() {
        assertTrue(
            MarmotEventFfi
                .LinkedDevicesChanged(accountIdHex = "id-a", accountLabel = "acct-a")
                .affectsDeviceSecurityStatus("acct-a"),
        )
        assertTrue(
            MarmotEventFfi
                .KeyPackageRefreshOverdueChanged(accountIdHex = "id-a", accountLabel = "acct-a")
                .affectsDeviceSecurityStatus("acct-a"),
        )
        assertFalse(
            MarmotEventFfi
                .LinkedDevicesChanged(accountIdHex = "id-b", accountLabel = "acct-b")
                .affectsDeviceSecurityStatus("acct-a"),
        )
        assertFalse(
            MarmotEventFfi
                .KeyPackageRefreshOverdueChanged(accountIdHex = "id-b", accountLabel = "acct-b")
                .affectsDeviceSecurityStatus("acct-a"),
        )
        assertFalse(
            MarmotEventFfi
                .RelayHealthChanged(accountIdHex = "id-a", accountLabel = "acct-a")
                .affectsDeviceSecurityStatus("acct-a"),
        )
    }

    private fun slot(
        ciphersuite: UShort,
        primary: Boolean,
        published: Boolean,
        pqHash: String?,
    ) = KeyPackageSlotStatusFfi(
        ciphersuite = ciphersuite,
        primary = primary,
        slotIdHex = "11".repeat(16),
        published = published,
        eventIdHex = if (published) "22".repeat(32) else null,
        publishedAt = if (published) 1_700_000_000uL else null,
        replacementPending = false,
        accountPqKeyHashHex = pqHash,
    )
}
