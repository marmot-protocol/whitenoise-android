package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Keyboard Send and dictation Send share one claim, so a staged shelf is only ever queued once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class StagedAttachmentSendClaimTest {
    @Test
    fun keyboardSendWhileDictationDispatchIsHeldQueuesExactlyOneBatch() =
        runBlocking {
            val screen = StagedScreen()
            val dictation = StagedAttachmentSender(screen::hasStaged, screen::isBusy, screen::send)
            val dictationOutcome = async(start = CoroutineStart.UNDISPATCHED) { dictation.sendWithCaption("spoken") {} }
            assertTrue("the dictation dispatch is held, not yet accepted", dictationOutcome.isActive)
            assertEquals(listOf(Batch("spoken", PHOTOS)), screen.queued)
            val keyboardResults = mutableListOf<Boolean>()
            screen.send("typed") { keyboardResults += it }
            assertEquals(listOf(false), keyboardResults)
            assertEquals("only the dictation batch was queued", listOf(Batch("spoken", PHOTOS)), screen.queued)
            assertTrue("the refused keyboard Send left the dictation claim alone", screen.claim.isHeld)
            screen.settle(0, accepted = true)
            assertTrue(dictationOutcome.await())
            assertEquals(1, screen.queued.size)
            assertTrue("the shelf was cleared by the accepted send", screen.shelf.isEmpty())
        }

    @Test
    fun dictationDispatchThatPassedTheEarlyBusyCheckIsRefusedByTheClaim() =
        runBlocking {
            val screen = StagedScreen()
            val keyboardResults = mutableListOf<Boolean>()
            screen.send("typed") { keyboardResults += it }
            val staleEarlyCheck =
                StagedAttachmentSender(hasStaged = { true }, isBusy = { false }, dispatch = screen::send)
            val published =
                withTimeout(REFUSAL_TIMEOUT_MS) { staleEarlyCheck.sendWithCaption("spoken") { fail("held") } }
            assertFalse(published)
            assertEquals(listOf(Batch("typed", PHOTOS)), screen.queued)
            assertTrue(keyboardResults.isEmpty())
            assertTrue("the keyboard send still owns the shelf", screen.claim.isHeld)
        }

    @Test
    fun claimIsReleasedAfterAcceptanceAndALaterSendIsAllowed() =
        withScreen { screen, results ->
            screen.send("first", results::add)
            assertTrue(screen.claim.isHeld)
            screen.settle(0, accepted = true)
            assertEquals(listOf(true), results)
            assertFalse("acceptance released the claim", screen.claim.isHeld)
            screen.shelf = listOf("later.jpg")
            screen.send("second", results::add)
            assertEquals(listOf(Batch("first", PHOTOS), Batch("second", listOf("later.jpg"))), screen.queued)
            assertTrue(screen.claim.isHeld)
        }

    @Test
    fun claimIsReleasedAfterRejectionAndTheShelfCanBeRetried() =
        withScreen { screen, results ->
            screen.send("first", results::add)
            screen.settle(0, accepted = false)
            assertEquals(listOf(false), results)
            assertFalse("rejection released the claim", screen.claim.isHeld)
            assertEquals("a rejected send keeps the shelf", PHOTOS, screen.shelf)
            screen.send("retry", results::add)
            assertEquals(listOf(Batch("first", PHOTOS), Batch("retry", PHOTOS)), screen.queued)
        }

    @Test
    fun refusedSendDoesNotResetTheFirstSendsClaim() =
        withScreen { screen, results ->
            screen.send("first", results::add)
            repeat(3) { screen.send("competing", results::add) }
            assertEquals(listOf(false, false, false), results)
            assertTrue("the first send still owns the claim", screen.claim.isHeld)
            assertEquals(1, screen.queued.size)
            screen.settle(0, accepted = true)
            assertEquals(listOf(false, false, false, true), results)
            assertFalse(screen.claim.isHeld)
        }

    @Test
    fun heldClaimRefusesWithoutConsultingTheOverLimitCheck() =
        withClaim { claim, results ->
            val first = claim.tryClaim()
            var consulted = false
            var started = false
            claim.send(results::add, canStart = { true.also { consulted = true } }) { _, _ -> started = true }
            assertNotNull(first)
            assertFalse(consulted)
            assertFalse(started)
            assertEquals(listOf(false), results)
            assertTrue(claim.isHeld)
        }

    @Test
    fun refusalBeforeClaimingLeavesTheClaimFree() =
        withClaim { claim, results ->
            var started = false
            claim.send(results::add, canStart = { false }) { _, _ -> started = true }
            assertFalse(started)
            assertEquals(listOf(false), results)
            assertFalse(claim.isHeld)
        }

    @Test
    fun dispatchThatThrowsBeforeStartingReleasesTheClaim() =
        withClaim { claim, results ->
            try {
                claim.send(results::add) { _, _ -> error("could not start") }
                fail("the failure must propagate")
            } catch (expected: IllegalStateException) {
                assertEquals("could not start", expected.message)
            }
            assertTrue(results.isEmpty())
            assertFalse(claim.isHeld)
        }

    @Test
    fun synchronousRejectionReleasesTheClaim() =
        withClaim { claim, results ->
            claim.send(results::add) { _, onRejected -> onRejected() }
            assertEquals(listOf(false), results)
            assertFalse(claim.isHeld)
        }

    @Test
    fun staleOrRepeatedReleaseCannotFreeANewerClaim() {
        val claim = StagedAttachmentSendClaim()
        val first = claim.tryClaim()
        assertNotNull(first)
        assertNull("a held claim cannot be taken again", claim.tryClaim())
        first!!.release()
        assertFalse(claim.isHeld)
        val second = claim.tryClaim()
        assertNotNull(second)
        first.release()
        assertTrue("the earlier hold cannot free the newer claim", claim.isHeld)
        second!!.release()
        second.release()
        assertFalse(claim.isHeld)
    }

    private fun withScreen(block: (StagedScreen, MutableList<Boolean>) -> Unit) = block(StagedScreen(), mutableListOf())

    private fun withClaim(block: (StagedAttachmentSendClaim, MutableList<Boolean>) -> Unit) {
        val results = mutableListOf<Boolean>()
        block(StagedAttachmentSendClaim(), results)
    }

    private data class Batch(
        val caption: String,
        val attachments: List<String>,
    )

    private class StagedScreen {
        val claim = StagedAttachmentSendClaim()
        var shelf: List<String> = PHOTOS
        val queued = mutableListOf<Batch>()
        private val settlers = mutableListOf<(accepted: Boolean) -> Unit>()

        fun hasStaged(): Boolean = shelf.isNotEmpty()

        fun isBusy(): Boolean = claim.isHeld

        fun send(
            caption: String,
            onResult: (Boolean) -> Unit,
        ) {
            claim.send(onResult) { onAccepted, onRejected ->
                val captured = shelf
                queued += Batch(caption, captured)
                settlers += { accepted ->
                    if (accepted) {
                        shelf = shelf - captured.toSet()
                        onAccepted()
                    } else {
                        onRejected()
                    }
                }
            }
        }

        fun settle(
            index: Int,
            accepted: Boolean,
        ) = settlers[index](accepted)
    }

    private companion object {
        const val REFUSAL_TIMEOUT_MS = 5_000L
        val PHOTOS = listOf("one.jpg", "two.jpg")
    }
}
