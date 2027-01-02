package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.ConversationDictationSend
import dev.ipf.whitenoise.android.audio.withTranslatedPayload
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
                val original =
                    dictationRequest(app).copy(
                        beginDispatch = {
                            assertTrue(admitted)
                            claims++
                            true
                        },
                    )
                val sendTranslated =
                    detachedTextSender(app) {
                        if (destinationReads.incrementAndGet() != 1) return@detachedTextSender destinationMatches
                        reading.complete(Unit)
                        readResult.await()
                        true
                    }
                val send =
                    async {
                        sendTranslated.withTranslatedPayload(
                            text = "translated",
                            translationStillCurrent = { admitted },
                            awaitTranslationAdmission = {
                                if (!admitted) {
                                    waitingForProbe.complete(Unit)
                                    probe.await()
                                }
                                admitted
                            },
                        )(original)
                    }
                withTimeout(WAIT_MS) { reading.await() }
                admitted = false
                readResult.complete(Unit)
                assertTrue("handover must wait for the late probe", waitsForProbe(waitingForProbe, send))
                assertFalse(send.isCompleted)
                assertEquals(0, claims)
                assertEquals(0, fixture.calls.tokenSend.get())

                admitted = true
                probe.complete(Unit)
                val sent = withTimeout(WAIT_MS) { send.await() }
                val expectedSends = if (destinationMatches) 1 else 0
                assertEquals(2, destinationReads.get())
                assertEquals(expectedSends, claims)
                assertEquals(expectedSends, fixture.calls.tokenSend.get())
                assertEquals(destinationMatches, sent)
            }
        }

    /** A premature send completion fails the assertion immediately. */
    private suspend fun waitsForProbe(
        waitingForProbe: Deferred<Unit>,
        send: Deferred<Boolean>,
    ): Boolean =
        withTimeout(WAIT_MS) {
            select {
                waitingForProbe.onAwait { true }
                send.onAwait { false }
            }
        }

    /** Uses the native text admission with a test-controlled final destination read. */
    private fun detachedTextSender(
        app: WhiteNoiseAppState,
        targetStillCurrent: suspend () -> Boolean,
    ): ConversationDictationSend =
        { request ->
            val handover = DetachedDictationHandover.of(request)
            app.marmotIo { admitDetachedDictationText(handover, request.payload, targetStillCurrent) != null }
        }

    private companion object {
        const val WAIT_MS = 15_000L
    }
}
