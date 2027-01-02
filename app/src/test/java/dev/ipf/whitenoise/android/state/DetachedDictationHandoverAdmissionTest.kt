package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** Exercises the lock decision that lands while a detached send reads its destination from native. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class DetachedDictationHandoverAdmissionTest : ComposerExpansionDestructiveLifecycleFixture() {
    /** A probe started during a read waits at the claim and then makes a fresh read before sending. */
    @Test
    fun backgroundProbeDuringDestinationReadRequiresAFreshDestinationBeforeClaim() =
        runWithMainLoop {
            for (destinationMatches in listOf(true, false)) {
                val fixture = fixture(attachConversationController = false)
                val app = fixture.appState
                val reading = CompletableDeferred<Unit>()
                val readResult = CompletableDeferred<Unit>()
                val waitingForProbe = CompletableDeferred<Unit>()
                val probe = CompletableDeferred<Unit>()
                var admitted = true
                var claims = 0
                val destinationReads = AtomicInteger()
                val request =
                    dictationRequest(app).translated("translated").copy(
                        dispatchAdmissionIsCurrent = { admitted },
                        awaitDispatchAdmission = {
                            if (!admitted) {
                                waitingForProbe.complete(Unit)
                                probe.await()
                            }
                            admitted
                        },
                        beginDispatch = {
                            assertTrue(admitted)
                            claims++
                            true
                        },
                    )
                val handover = DetachedDictationHandover.of(request)
                val send =
                    async {
                        app.marmotIo {
                            admitDetachedDictationText(handover, request.payload) {
                                if (destinationReads.incrementAndGet() == 1) {
                                    reading.complete(Unit)
                                    readResult.await()
                                    true
                                } else {
                                    destinationMatches
                                }
                            }
                        }
                    }
                withTimeout(WAIT_MS) { reading.await() }
                admitted = false
                readResult.complete(Unit)
                withTimeout(WAIT_MS) { waitingForProbe.await() }
                assertFalse(send.isCompleted)
                assertEquals(0, claims)
                assertEquals(0, fixture.calls.tokenSend.get())

                admitted = true
                probe.complete(Unit)
                val summary = withTimeout(WAIT_MS) { send.await() }
                val expectedSends = if (destinationMatches) 1 else 0
                assertEquals(2, destinationReads.get())
                assertEquals(expectedSends, claims)
                assertEquals(expectedSends, fixture.calls.tokenSend.get())
                if (destinationMatches) assertTrue(handover.claimed) else assertNull(summary)
            }
        }

    private companion object {
        const val WAIT_MS = 15_000L
    }
}
