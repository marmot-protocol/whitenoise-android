package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Restoration decisions for a persisted forward request: requests belonging to
 * another conversation or source owner are ignored, and requests whose bound
 * owners can no longer sign are discarded — never silently re-owned by the
 * source, active, or fallback account.
 */
class RestoredForwardRequestDispositionTest {
    private fun request(
        origin: String = ORIGIN,
        source: String = "account-a",
        destination: String? = "account-b",
    ) = PendingForwardRequest(
        requestId = "request-1",
        sourceAccountRef = source,
        originGroupIdHex = origin,
        payloads =
            listOf(
                ForwardMessagePayload.Text(
                    sourceGroupIdHex = origin,
                    sourceMessageIdHex = "01".repeat(32),
                    text = "body",
                ),
            ),
        destinationAccountRef = destination,
        selectedGroupIds = listOf("11".repeat(32)),
    )

    private fun disposition(
        request: PendingForwardRequest,
        boundGroupIdHex: String = ORIGIN,
        boundAccountRef: String? = "account-a",
        signedIn: Set<String> = setOf("account-a", "account-b"),
    ) = restoredForwardRequestDisposition(
        request = request,
        boundGroupIdHex = boundGroupIdHex,
        boundAccountRef = boundAccountRef,
        isOwnerSignedIn = signedIn::contains,
    )

    @Test
    fun validRequestsRestore() {
        assertEquals(RestoredForwardDisposition.Restore, disposition(request()))
        assertEquals(RestoredForwardDisposition.Restore, disposition(request(destination = null)))
    }

    @Test
    fun foreignConversationOrOwnerIsIgnored() {
        assertEquals(RestoredForwardDisposition.Ignore, disposition(request(), boundGroupIdHex = "ff".repeat(32)))
        assertEquals(RestoredForwardDisposition.Ignore, disposition(request(), boundAccountRef = "account-z"))
    }

    @Test
    fun signedOutSourceIsDiscarded() {
        assertEquals(RestoredForwardDisposition.Discard, disposition(request(), signedIn = setOf("account-b")))
    }

    /** The surviving profile's first unrelated conversation also retires a forward from a removed profile. */
    @Test
    fun removedOwnerIsDiscardedEvenInAForeignConversation() {
        assertEquals(
            RestoredForwardDisposition.Discard,
            disposition(
                request(),
                boundGroupIdHex = "ff".repeat(32),
                boundAccountRef = "account-b",
                signedIn = setOf("account-b"),
            ),
        )
    }

    @Test
    fun signedOutDestinationIsDiscardedNotSubstituted() {
        assertEquals(RestoredForwardDisposition.Discard, disposition(request(), signedIn = setOf("account-a")))
    }

    @Test
    fun originMatchIsCaseInsensitive() {
        assertEquals(RestoredForwardDisposition.Restore, disposition(request(origin = ORIGIN.uppercase())))
    }

    private companion object {
        val ORIGIN = "aa".repeat(32)
    }
}
