package dev.ipf.whitenoise.android.ui.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Consent belongs to one target, one shown destination and one explicit request. */
class ProfileWebsiteSessionTest {
    private val website = requireNotNull(sanitizeProfileWebsite("https://example.com/a?q=%2f#part"))

    /** Reading a website does not imply consent, and another target cannot see or request it. */
    @Test
    fun displayAndConsentAreScopedToTheViewedTarget() {
        val session = ProfileWebsiteSession()
        session.publish("alice", website)
        assertEquals(website, session.websiteFor("alice"))
        assertNull(session.websiteFor("bob"))
        assertNull(session.websiteFor(null))
        assertNull(session.pendingFor("alice"))
        session.requestOpen("bob", canAct = true)
        assertNull(session.pendingFor("bob"))
        session.requestOpen("alice", canAct = false)
        assertNull(session.pendingFor("alice"))
        session.requestOpen("alice", canAct = true)
        assertEquals(website, session.pendingFor("alice")?.shown?.website)
    }

    /** An accepted request is consumed once and returns the exact approved destination. */
    @Test
    fun confirmationIsConsumedAtMostOnce() {
        val session = openedSession()
        val request = requireNotNull(session.pendingFor("alice"))
        assertEquals(website.destination, session.consumeConfirmed(request, "alice", canAct = true))
        assertNull(session.consumeConfirmed(request, "alice", canAct = true))
        assertNull(session.pendingFor("alice"))
    }

    /** An identical reread preserves active consent; changed, absent or invalid data withdraws it. */
    @Test
    fun rereadsKeepConsentOnlyForAnUnchangedDestination() {
        val session = openedSession()
        val request = requireNotNull(session.pendingFor("alice"))
        session.publish("alice", website.copy())
        assertSame(request, session.pendingFor("alice"))
        session.publish("alice", sanitizeProfileWebsite("https://example.com/changed"))
        assertNull(session.pendingFor("alice"))
        assertNull(session.consumeConfirmed(request, "alice", canAct = true))
        session.requestOpen("alice", canAct = true)
        session.publish("alice", null)
        assertNull(session.websiteFor("alice"))
        assertNull(session.pendingFor("alice"))
    }

    /** An old closing-animation callback cannot consume a new request for the very same URL. */
    @Test
    fun staleCallbackCannotConsumeAReplacementRequest() {
        val session = openedSession()
        val oldRequest = requireNotNull(session.pendingFor("alice"))
        session.dismissPending(oldRequest)
        session.requestOpen("alice", canAct = true)
        val newRequest = requireNotNull(session.pendingFor("alice"))
        session.dismissPending(oldRequest)
        assertSame(newRequest, session.pendingFor("alice"))
        assertNotEquals(oldRequest, newRequest)
        assertEquals(oldRequest.shown, newRequest.shown)
        assertNull(session.consumeConfirmed(oldRequest, "alice", canAct = true))
        assertSame(newRequest, session.pendingFor("alice"))
        assertEquals(website.destination, session.consumeConfirmed(newRequest, "alice", canAct = true))
    }

    /** Re-requesting while a confirmation is still pending issues a distinct identity even for the same URL. */
    @Test
    fun repeatedRequestOpenReplacesPendingIdentityForSameUrl() {
        val session = openedSession()
        val first = requireNotNull(session.pendingFor("alice"))
        session.requestOpen("alice", canAct = true)
        val second = requireNotNull(session.pendingFor("alice"))
        assertNotEquals(first, second)
        session.dismissPending(first)
        assertSame(second, session.pendingFor("alice"))
        assertNull(session.consumeConfirmed(first, "alice", canAct = true))
        assertEquals(website.destination, session.consumeConfirmed(second, "alice", canAct = true))
    }

    /** Clearing and republishing the same URL issues a fresh confirmation identity that ignores pre-clear callbacks. */
    @Test
    fun clearAndRepublishSameUrlRejectsPreClearCallback() {
        val session = openedSession()
        val first = requireNotNull(session.pendingFor("alice"))
        session.clear()
        session.publish("alice", website)
        session.requestOpen("alice", canAct = true)
        val second = requireNotNull(session.pendingFor("alice"))
        assertNotEquals(first, second)
        session.dismissPending(first)
        assertSame(second, session.pendingFor("alice"))
        assertNull(session.consumeConfirmed(first, "alice", canAct = true))
        assertEquals(website.destination, session.consumeConfirmed(second, "alice", canAct = true))
    }

    /** Owner loss and target replacement are checked when the delayed confirmation actually runs. */
    @Test
    fun delayedConfirmationChecksTheCurrentOwnerAndTarget() {
        val session = openedSession()
        val request = requireNotNull(session.pendingFor("alice"))
        assertNull(session.consumeConfirmed(request, "alice", canAct = false))
        assertNull(session.pendingFor("alice"))
        session.requestOpen("alice", canAct = true)
        val replacement = requireNotNull(session.pendingFor("alice"))
        assertNull(session.consumeConfirmed(replacement, "bob", canAct = true))
        assertNull(session.consumeConfirmed(replacement, "alice", canAct = true))
    }

    /** Closing or locking the profile revokes both the row and any outstanding callback. */
    @Test
    fun clearRevokesDisplayAndPendingConsent() {
        val session = openedSession()
        val request = requireNotNull(session.pendingFor("alice"))
        session.clear()
        assertNull(session.websiteFor("alice"))
        assertNull(session.pendingFor("alice"))
        assertNull(session.consumeConfirmed(request, "alice", canAct = true))
    }

    /** The launch boundary revalidates even a value that was supplied without passing the normal reader. */
    @Test
    fun confirmationRejectsUnsafeOrMismatchedCanonicalValues() {
        listOf(
            ProfileWebsite("javascript:alert(1)", "javascript:"),
            website.copy(authority = "https://other.example"),
            website.copy(destination = "HTTPS://EXAMPLE.COM/a?q=%2f#part"),
        ).forEach { invalid ->
            val session = ProfileWebsiteSession()
            session.publish("alice", invalid)
            session.requestOpen("alice", canAct = true)
            val request = requireNotNull(session.pendingFor("alice"))
            assertNull(session.consumeConfirmed(request, "alice", canAct = true))
        }
    }

    /** Relay completion increments the read signal even if ordinary profile fields did not change. */
    @Test
    fun refreshCompletionAlwaysAdvancesTheReadSignal() {
        val session = ProfileWebsiteSession()
        assertEquals(0, session.refreshes)
        session.refreshCompleted()
        session.refreshCompleted()
        assertEquals(2, session.refreshes)
    }

    /** Supplies one visible website with an explicit user request, never pre-granted consent. */
    private fun openedSession(): ProfileWebsiteSession =
        ProfileWebsiteSession().apply {
            publish("alice", website)
            requestOpen("alice", canAct = true)
        }
}
