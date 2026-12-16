package dev.ipf.whitenoise.android.state

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import dev.ipf.marmotkit.DeviceSecurityStatusFfi
import dev.ipf.marmotkit.KeyPackageSlotStatusFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.whitenoise.android.ui.settings.collectSerializedQuantumSafeReadiness
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class QuantumSafeReadinessTest {
    /** Confirms a published operated `0x0020` slot with a non-empty PQ key hash counts as ready. */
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

    /** Rejects retired PQ suites, classical-only slots, unpublished slots, and blank PQ key hashes. */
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

    /** Matches only device-security-relevant events for the active account label. */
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

    /** Serializes signal and event triggers so an in-flight stale read cannot overlap or overwrite a newer one. */
    @Test fun serializedReadinessCollectorSerializesOverlappingTriggers() =
        runBlocking {
            withTimeout(5_000L) {
                val registry = startedLifecycleRegistry()
                val signals = MutableStateFlow(0L)
                val firstStarted = CompletableDeferred<Unit>()
                val releaseFirst = CompletableDeferred<Unit>()
                val secondFinished = CompletableDeferred<Unit>()
                val inFlight = AtomicInteger(0)
                val maxConcurrent = AtomicInteger(0)
                val callCount = AtomicInteger(0)
                val observed = mutableListOf<Boolean>()
                val readyStatus =
                    DeviceSecurityStatusFfi(
                        deviceGroup = null,
                        accountPqKeyHashHex = "ab".repeat(32),
                        keyPackageSlots = listOf(slot(0x0020u, false, true, "ab".repeat(32))),
                    )
                val job =
                    launch {
                        collectSerializedQuantumSafeReadiness(
                            lifecycle = registry,
                            signalFlow = signals,
                            followEvents = { trigger ->
                                firstStarted.await()
                                trigger()
                            },
                            fetchStatus = {
                                maxConcurrent.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
                                try {
                                    if (callCount.incrementAndGet() == 1) {
                                        firstStarted.complete(Unit)
                                        releaseFirst.await()
                                        DeviceSecurityStatusFfi(null, null, emptyList())
                                    } else {
                                        readyStatus
                                    }
                                } finally {
                                    inFlight.decrementAndGet()
                                }
                            },
                            onStatus = { status ->
                                val ready = QuantumSafeReadiness.isReady(status)
                                observed += ready
                                if (ready) secondFinished.complete(Unit)
                            },
                        )
                    }
                firstStarted.await()
                signals.value = 1L
                releaseFirst.complete(Unit)
                secondFinished.await()
                registry.currentState = Lifecycle.State.DESTROYED
                job.cancelAndJoin()
                assertEquals(1, maxConcurrent.get())
                assertEquals(listOf(false, true), observed)
            }
        }

    /** Clears readiness back to false when a refresh fails and returns null. */
    @Test fun failedReadinessRefreshClearsPreviouslyReadyBadge() =
        runBlocking {
            withTimeout(5_000L) {
                val registry = startedLifecycleRegistry()
                val signals = MutableStateFlow(0L)
                val readyPublished = CompletableDeferred<Unit>()
                val cleared = CompletableDeferred<Unit>()
                val calls = AtomicInteger(0)
                val observed = mutableListOf<Boolean>()
                val readyStatus =
                    DeviceSecurityStatusFfi(
                        deviceGroup = null,
                        accountPqKeyHashHex = "ab".repeat(32),
                        keyPackageSlots = listOf(slot(0x0020u, false, true, "ab".repeat(32))),
                    )
                val job =
                    launch {
                        collectSerializedQuantumSafeReadiness(
                            lifecycle = registry,
                            signalFlow = signals,
                            followEvents = {},
                            fetchStatus = { if (calls.incrementAndGet() == 1) readyStatus else null },
                            onStatus = { status ->
                                val ready = QuantumSafeReadiness.isReady(status)
                                observed += ready
                                if (ready) readyPublished.complete(Unit) else cleared.complete(Unit)
                            },
                        )
                    }
                readyPublished.await()
                signals.value = 1L
                cleared.await()
                registry.currentState = Lifecycle.State.DESTROYED
                job.cancelAndJoin()
                assertEquals(listOf(true, false), observed)
            }
        }

    private fun startedLifecycleRegistry(): LifecycleRegistry {
        lateinit var registry: LifecycleRegistry
        val owner =
            object : LifecycleOwner {
                override val lifecycle: Lifecycle get() = registry
            }
        registry = LifecycleRegistry(owner)
        registry.currentState = Lifecycle.State.STARTED
        return registry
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
