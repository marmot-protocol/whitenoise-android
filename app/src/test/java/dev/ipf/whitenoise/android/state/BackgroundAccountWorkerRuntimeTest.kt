package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.core.MarmotClientRootGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.lang.reflect.Proxy

class BackgroundAccountWorkerRuntimeTest {
    /** A cold visit opens once, and bootstrap becomes the only owner of the exact preflight client. */
    @Test
    fun bootstrapAdoptsThePreflightClient() =
        runTest {
            val fixture = ClientFixture()
            fixture.worker.visit(skipped = Unit) {
                assertSame(fixture.runtime, MarmotClientRootGate.withLease { fixture.worker.takeForBootstrap() })
            }

            assertEquals(1, fixture.opens)
            assertEquals(0, fixture.closes)
        }

    /** Signed-out inventory closes its temporary client without admitting work or leaving a bootstrap offer. */
    @Test
    fun noEligibleAccountsClosesTheClient() =
        runTest {
            val fixture = ClientFixture(accounts = emptyList())
            assertEquals("skipped", fixture.worker.visit(skipped = "skipped") { error("must skip work") })

            assertEquals(1, fixture.opens)
            assertEquals(1, fixture.closes)
            assertNull(MarmotClientRootGate.withLease { fixture.worker.takeForBootstrap() })
        }

    /** Cancelling one of two overlapping visits cannot revoke the second visit's client. */
    @Test
    fun overlappingVisitsShareOneClientAcrossCancellation() =
        runTest {
            val fixture = ClientFixture()
            val firstEntered = CompletableDeferred<Unit>()
            val secondEntered = CompletableDeferred<Unit>()
            val allowBootstrap = CompletableDeferred<Unit>()
            val first =
                launch {
                    fixture.worker.visit(skipped = Unit) {
                        firstEntered.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    }
                }
            firstEntered.await()
            val second =
                async {
                    fixture.worker.visit<AppMarmotRuntime?>(skipped = null) {
                        secondEntered.complete(Unit)
                        allowBootstrap.await()
                        MarmotClientRootGate.withLease { fixture.worker.takeForBootstrap() }
                    }
                }
            secondEntered.await()

            first.cancelAndJoin()
            allowBootstrap.complete(Unit)
            assertSame(fixture.runtime, second.await())
            assertEquals(1, fixture.opens)
            assertEquals(0, fixture.closes)
        }

    /** Work cancelled before bootstrap can claim the client releases the native root for a fresh visit. */
    @Test
    fun cancelledLastVisitClosesTheUnclaimedClient() =
        runTest {
            val fixture = ClientFixture()
            val entered = CompletableDeferred<Unit>()
            val worker =
                launch {
                    fixture.worker.visit(skipped = Unit) {
                        entered.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    }
                }
            entered.await()

            worker.cancelAndJoin()

            assertEquals(1, fixture.closes)
            assertNull(MarmotClientRootGate.withLease { fixture.worker.takeForBootstrap() })
        }

    /** A cold lightweight visit receives the borrowed client and account inventory, then closes it on completion. */
    @Test
    fun visitWithRuntimeProvidesColdClientAndClosesWhenUnadopted() =
        runTest {
            val fixture = ClientFixture()
            val visitedLabels =
                fixture.worker.visitWithRuntime(skipped = emptyList()) { visit ->
                    assertSame(fixture.runtime.marmot, visit.marmot)
                    visit.accounts.map { it.label }
                }

            assertEquals(listOf("fixture"), visitedLabels)
            assertEquals(1, fixture.opens)
            assertEquals(1, fixture.closes)
            assertNull(MarmotClientRootGate.withLease { fixture.worker.takeForBootstrap() })
        }

    /** A warm lightweight visit reuses the existing runtime without opening or closing a client. */
    @Test
    fun visitWithRuntimeReusesLiveRuntimeWithoutClosingIt() =
        runTest {
            val fixture = ClientFixture()
            val worker =
                BackgroundAccountWorkerRuntime(
                    existingRuntime = { fixture.runtime.marmot },
                    openRuntime = { error("must reuse live runtime") },
                )
            val visitedLabels =
                worker.visitWithRuntime(skipped = emptyList()) { visit ->
                    assertSame(fixture.runtime.marmot, visit.marmot)
                    visit.accounts.map { it.label }
                }

            assertEquals(listOf("fixture"), visitedLabels)
            assertEquals(0, fixture.opens)
            assertEquals(0, fixture.closes)
        }

    private class ClientFixture(
        val accounts: List<AccountSummaryFfi> = listOf(signingAccount()),
    ) {
        var opens = 0
            private set
        var closes = 0
            private set
        val runtime = borrowedRuntimeFixture({ accounts }) { closes += 1 }
        val worker =
            BackgroundAccountWorkerRuntime(existingRuntime = { null }, openRuntime = {
                opens += 1
                runtime
            })
    }

    companion object {
        /** A signed-in identity the normal background inventory accepts. */
        private fun signingAccount(): AccountSummaryFfi =
            AccountSummaryFfi(
                label = "fixture",
                accountIdHex = "fixture-id",
                localSigning = true,
                externalSigning = false,
                running = false,
                unlinked = false,
                signedOut = false,
            )
    }
}

/** Supplies real inventory contents and observes closure for worker and handoff tests. */
internal fun borrowedRuntimeFixture(
    accounts: () -> List<AccountSummaryFfi>,
    onClose: () -> Unit = {},
): AppMarmotRuntime {
    val client =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "listAccounts" -> accounts()
                "shutdownAndClose" -> onClose()
                else -> error("unexpected native call: ${method.name}")
            }
        } as MarmotInterface
    return AppMarmotRuntime("fixture", client)
}
