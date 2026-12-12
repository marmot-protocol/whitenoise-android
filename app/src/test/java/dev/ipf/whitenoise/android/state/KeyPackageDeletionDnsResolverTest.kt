package dev.ipf.whitenoise.android.state

import android.net.DnsResolver
import android.net.DnsResolver.TYPE_A
import android.net.DnsResolver.TYPE_AAAA
import android.os.CancellationSignal
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 36])
@OptIn(ExperimentalCoroutinesApi::class)
class KeyPackageDeletionDnsResolverTest {
    @Test
    fun unsafeAddressInEitherFamilyBlocksDeletion() =
        runTest {
            for (unsafeType in BOTH_FAMILIES) {
                var deleteCalls = 0
                val result =
                    deleteWithDnsQuery({ _, type, _, callback ->
                        callback.onAnswer(listOf(if (type == unsafeType) loopback() else miscPublicInetAddress()), 0)
                    }) { deleteCalls++ }
                assertEquals(KeyPackageDeletionResult.NoUsableRelay, result)
                assertEquals(0, deleteCalls)
            }
        }

    @Test
    fun publicAddressAndSuccessfulEmptyFamilyReachDeletionOnce() =
        runTest {
            var deleteCalls = 0
            val result =
                deleteWithDnsQuery({ _, type, _, callback ->
                    callback.onAnswer(if (type == TYPE_A) listOf(miscPublicInetAddress()) else emptyList(), 0)
                }) {
                    assertEquals(listOf("wss://relay.example"), it)
                    deleteCalls++
                }
            assertEquals(KeyPackageDeletionResult.Deleted, result)
            assertEquals(1, deleteCalls)
        }

    @Test
    fun failedFamilyDoesNotReachDeletionBoundary() =
        runTest {
            var deleteCalls = 0
            val result =
                deleteWithDnsQuery({ _, type, _, callback ->
                    if (type == TYPE_A) {
                        callback.onAnswer(listOf(miscPublicInetAddress()), 0)
                    } else {
                        callback.onError(dnsError())
                    }
                }) { deleteCalls++ }
            assertEquals(KeyPackageDeletionResult.HostVerificationUnavailable, result)
            assertEquals(0, deleteCalls)
        }

    @Test
    fun queriesBothRecordTypesAndAcceptsSuccessfulEmptyFamily() =
        runTest {
            for (emptyType in BOTH_FAMILIES) {
                val types = mutableListOf<Int>()
                val signals = mutableListOf<CancellationSignal>()
                val result =
                    resolveKeyPackageDeletionHost("relay.example") { _, type, signal, callback ->
                        types += type
                        signals += signal
                        callback.onAnswer(if (type == emptyType) emptyList() else listOf(miscPublicInetAddress()), 0)
                    }
                assertEquals(setOf(TYPE_A, TYPE_AAAA), types.toSet())
                assertEquals(2, types.size)
                assertNotSame(signals[0], signals[1])
                assertEquals(listOf(miscPublicInetAddress()), result?.toList())
            }
        }

    @Test
    fun oneSuccessfulFamilyCannotMaskOtherFamilyFailure() =
        runTest {
            for (failedType in BOTH_FAMILIES) {
                for (protocolError in listOf(false, true)) {
                    val result =
                        resolveKeyPackageDeletionHost("relay.example") { _, type, _, callback ->
                            when {
                                type != failedType -> callback.onAnswer(listOf(miscPublicInetAddress()), 0)
                                protocolError -> callback.onAnswer(emptyList(), 2)
                                else -> callback.onError(dnsError())
                            }
                        }
                    assertNull(result)
                }
            }
        }

    @Test
    fun successfulFamilyCannotMaskStalledFamilyAndItsLateUnsafeAnswer() =
        runTest {
            for (stalledType in BOTH_FAMILIES) {
                lateinit var stalledSignal: CancellationSignal
                lateinit var stalledCallback: DnsResolver.Callback<List<InetAddress>>
                val result =
                    withTimeoutOrNull(10) {
                        resolveKeyPackageDeletionHost("relay.example") { _, type, signal, callback ->
                            if (type == stalledType) {
                                stalledSignal = signal
                                stalledCallback = callback
                            } else {
                                callback.onAnswer(listOf(miscPublicInetAddress()), 0)
                            }
                        }
                    }
                assertNull(result)
                assertTrue(stalledSignal.isCanceled)
                stalledCallback.onAnswer(listOf(loopback()), 0)
            }
        }

    @Test
    fun secondFamilyStartFailureCancelsTheFirstPlatformQuery() =
        runTest {
            val signals = mutableListOf<CancellationSignal>()
            val result =
                resolveKeyPackageDeletionHost("relay.example") { _, type, signal, _ ->
                    signals += signal
                    if (type == TYPE_AAAA) throw IOException("offline")
                }
            assertNull(result)
            assertEquals(2, signals.size)
            assertTrue(signals.all { it.isCanceled })
        }

    @Test
    fun familyErrorCancelsOutstandingSiblingQuery() =
        runTest {
            val signals = mutableListOf<CancellationSignal>()
            val callbacks = mutableListOf<DnsResolver.Callback<List<InetAddress>>>()
            val caller =
                async {
                    resolveKeyPackageDeletionHost("relay.example") { _, _, signal, callback ->
                        signals += signal
                        callbacks += callback
                    }
                }
            runCurrent()
            assertEquals(2, callbacks.size)
            callbacks[1].onError(dnsError())
            assertNull(caller.await())
            assertTrue(signals[0].isCanceled)
            callbacks[0].onAnswer(listOf(miscPublicInetAddress()), 0)
        }

    @Test
    fun successfulAnswerWinsOverDuplicateCallbacksAndLateStartFailure() =
        runTest {
            val addresses = listOf(miscPublicInetAddress(), loopback())
            val result =
                resolveKeyPackageDeletionHost("relay.example") { host, _, signal, callback ->
                    assertEquals("relay.example", host)
                    assertFalse(signal.isCanceled)
                    callback.onAnswer(addresses, 0)
                    callback.onAnswer(emptyList(), 0)
                    callback.onError(dnsError())
                    throw IOException("late failure")
                }
            assertEquals(addresses, result?.toList())
        }

    @Test
    fun unsuccessfulAndEmptyRepliesAreUnavailable() =
        runTest {
            assertNull(
                resolveKeyPackageDeletionHost("relay.example") { _, _, _, cb ->
                    cb.onAnswer(listOf(miscPublicInetAddress()), 3)
                },
            )
            assertNull(resolveKeyPackageDeletionHost("relay.example") { _, _, _, cb -> cb.onAnswer(emptyList(), 0) })
            assertNull(resolveKeyPackageDeletionHost("relay.example") { _, _, _, cb -> cb.onError(dnsError()) })
        }

    @Test
    fun synchronousQueryFailureIsUnavailable() =
        runTest {
            assertNull(resolveKeyPackageDeletionHost("relay.example") { _, _, _, _ -> throw IOException("offline") })
        }

    @Test
    fun timeoutCancelsThePlatformSignalAndIgnoresLateCallbacks() =
        runTest {
            val signals = mutableListOf<CancellationSignal>()
            val callbacks = mutableListOf<DnsResolver.Callback<List<InetAddress>>>()
            val result =
                withTimeoutOrNull(10) {
                    resolveKeyPackageDeletionHost("stalled.example") { _, _, signal, callback ->
                        signals += signal
                        callbacks += callback
                    }
                }
            assertNull(result)
            assertCanceledAndDrainLate(signals, callbacks)
        }

    @Test
    fun parentCancellationCancelsThePlatformSignalWithoutReturningAnAnswer() =
        runTest {
            val signals = mutableListOf<CancellationSignal>()
            val callbacks = mutableListOf<DnsResolver.Callback<List<InetAddress>>>()
            var returned = false
            val caller =
                async(start = CoroutineStart.UNDISPATCHED) {
                    resolveKeyPackageDeletionHost("stalled.example") { _, _, signal, callback ->
                        signals += signal
                        callbacks += callback
                    }
                    returned = true
                }
            runCurrent()
            caller.cancelAndJoin()
            assertTrue(caller.isCancelled)
            assertFalse(returned)
            assertCanceledAndDrainLate(signals, callbacks)
        }

    @Test
    fun numericAddressesDoNotUseDns() =
        runTest {
            listOf("8.8.8.8", "2606:4700:4700::1111").forEach { host ->
                val result = resolveKeyPackageDeletionHost(host) { _, _, _, _ -> error("numeric address queried") }
                assertNotNull(result)
                assertEquals(1, result?.size)
            }
        }

    @Test
    fun malformedIpv6IsRejectedWithoutDns() =
        runTest {
            assertNull(resolveKeyPackageDeletionHost("bad::address::") { _, _, _, _ -> error("invalid IPv6 queried") })
        }

    private fun assertCanceledAndDrainLate(
        signals: List<CancellationSignal>,
        callbacks: List<DnsResolver.Callback<List<InetAddress>>>,
    ) {
        assertEquals(2, signals.size)
        assertTrue(signals.all { it.isCanceled })
        callbacks.forEach { callback ->
            callback.onAnswer(listOf(miscPublicInetAddress()), 0)
            callback.onError(dnsError())
        }
    }

    private fun loopback(): InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    private suspend fun deleteWithDnsQuery(
        query: KeyPackageDeletionDnsQuery,
        delete: suspend (List<String>) -> Unit,
    ): KeyPackageDeletionResult =
        deleteKeyPackageThroughSafeSourceRelays(
            sourceRelays = listOf("wss://relay.example"),
            classify = ::miscAllowEveryRelay,
            resolve = { host -> resolveKeyPackageDeletionHost(host, query) },
            delete = delete,
        )

    private fun dnsError(): DnsResolver.DnsException =
        DnsResolver.DnsException::class.java
            .getDeclaredConstructor(Int::class.javaPrimitiveType, Throwable::class.java)
            .apply { isAccessible = true }
            .newInstance(DnsResolver.ERROR_SYSTEM, IOException("offline"))

    private companion object {
        val BOTH_FAMILIES = listOf(TYPE_A, TYPE_AAAA)
    }
}
