package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignOutOutcomeTest {
    private fun account(
        label: String,
        signedOut: Boolean = false,
    ) = StateRecords.accountSummary(label, "hex-$label", signedOut = signedOut, running = !signedOut)

    @Test
    fun unlinkSkipsUnsignedBlankAndSignedOutAccounts() {
        val external = account("home").copy(localSigning = false, externalSigning = true, running = false)
        val unsigned = account("view").copy(localSigning = false)
        val skipped = listOf(account("work"), account(""), account("old", signedOut = true), unsigned)
        assertNull(signOutOutcome(skipped, "work").nextActiveRef)
        assertEquals("home", signOutOutcome(skipped + external, "work").nextActiveRef)
    }

    @Test
    fun removingAnotherProfileKeepsTheOneInView() {
        val left = listOf(account("alice"), account("bob"), account("carol"))
        assertEquals("carol", nextActiveAfterWipe(left, wipedRef = "old", inView = "carol"))
        assertEquals("bob", nextActiveAfterWipe(left, wipedRef = "old", inView = "bob"))
    }

    @Test
    fun wipingTheProfileInViewMovesToARemainingOne() {
        val left = listOf(account("alice"), account("bob", signedOut = true))
        assertEquals("alice", nextActiveAfterWipe(left, wipedRef = "old", inView = "old"))
        assertEquals("alice", nextActiveAfterWipe(left, wipedRef = "old", inView = "bob"))
        assertEquals("alice", nextActiveAfterWipe(left, wipedRef = "old", inView = null))
        assertNull(nextActiveAfterWipe(emptyList(), wipedRef = "old", inView = "old"))
    }

    @Test
    fun switchesToARemainingAccountAndStaysReady() {
        val outcome = signOutOutcome(listOf(account("alice"), account("bob")), activeRef = "alice")
        assertEquals("bob", outcome.nextActiveRef)
        assertEquals(AppPhase.Ready, outcome.phase)
    }

    @Test
    fun signingOutTheLastAccountDropsToOnboarding() {
        val outcome = signOutOutcome(listOf(account("alice")), activeRef = "alice")
        assertNull(outcome.nextActiveRef)
        assertEquals(AppPhase.Onboarding, outcome.phase)
    }

    @Test
    fun signingOutWithNoAccountsLeftGoesToOnboarding() {
        val outcome = signOutOutcome(emptyList(), activeRef = "alice")
        assertNull(outcome.nextActiveRef)
        assertEquals(AppPhase.Onboarding, outcome.phase)
    }

    @Test
    fun retainedSignedOutAccountDoesNotBecomeTheNextActiveSession() {
        val outcome = signOutOutcome(listOf(account("alice"), account("bob", signedOut = true)), activeRef = "alice")
        assertNull(outcome.nextActiveRef)
        assertEquals(AppPhase.Onboarding, outcome.phase)
    }

    @Test
    fun skipsRetainedSignedOutAccountBeforeAUsableAccount() {
        val accounts = listOf(account("alice"), account("bob", signedOut = true), account("carol"))
        val outcome = signOutOutcome(accounts, activeRef = "alice")
        assertEquals("carol", outcome.nextActiveRef)
        assertEquals(AppPhase.Ready, outcome.phase)
    }
}

class ShouldResetNavOnAccountChangeTest {
    @Test
    fun resetsWhenSwitchingBetweenTwoDistinctAccounts() {
        assertTrue(shouldResetNavOnAccountChange(previous = "alice", current = "bob"))
    }

    @Test
    fun doesNotResetOnInitialComposition() {
        assertFalse(shouldResetNavOnAccountChange(previous = null, current = "alice"))
    }

    @Test
    fun doesNotResetWhenAccountUnchanged() {
        assertFalse(shouldResetNavOnAccountChange(previous = "alice", current = "alice"))
    }

    @Test
    fun doesNotResetWhenAccountGoesAway() {
        assertFalse(shouldResetNavOnAccountChange(previous = "alice", current = null))
    }
}

class OtherAccountAvatarsTest {
    private fun account(
        label: String,
        signedOut: Boolean = false,
        localSigning: Boolean = true,
        externalSigning: Boolean = false,
    ) = StateRecords.accountSummary(label, "hex-$label", localSigning, externalSigning, signedOut)

    @Test
    fun showsOtherSignedInAccountsBesideTheActiveOne() {
        val others = otherAccountAvatars(listOf(account("A"), account("B"), account("C")), activeLabel = "A")
        assertEquals(listOf("B", "C"), others.map { it.label })
    }

    @Test
    fun showsExternallySignedAccountsBesideTheActiveOne() {
        val accounts =
            listOf(
                account("A"),
                account("Amber", localSigning = false, externalSigning = true),
                account("read-only", localSigning = false),
            )
        assertEquals(listOf("Amber"), otherAccountAvatars(accounts, activeLabel = "A").map { it.label })
    }

    @Test
    fun signedInSigningAccountIncludesExternalSignersButNotReadOnlyOrSignedOut() {
        assertTrue(account("local").isSignedInSigningAccount())
        assertTrue(account("amber", localSigning = false, externalSigning = true).isSignedInSigningAccount())
        assertFalse(account("read-only", localSigning = false).isSignedInSigningAccount())
        assertFalse(account("signed-out", signedOut = true).isSignedInSigningAccount())
        assertFalse(account("", externalSigning = true).isSignedInSigningAccount())
    }

    @Test
    fun signedInSigningAccountIdsExcludeRetainedAndReadOnlyIdentities() {
        val accounts =
            listOf(
                account("local"),
                account("amber", localSigning = false, externalSigning = true),
                account("read-only", localSigning = false),
                account("signed-out", signedOut = true),
            )
        assertEquals(setOf("hex-local", "hex-amber"), accounts.signedInSigningAccountIds())
    }

    @Test
    fun excludesSignedOutReadOnlyAndBlankLabelAccounts() {
        val accounts =
            listOf(
                account("A"),
                account("B", signedOut = true),
                account("C", localSigning = false),
                account(""),
                account("D"),
            )
        assertEquals(listOf("D"), otherAccountAvatars(accounts, activeLabel = "A").map { it.label })
    }

    @Test
    fun presentsNothingWhileTheActiveAccountIsNull() {
        assertTrue(otherAccountAvatars(listOf(account("A"), account("B"), account("C")), activeLabel = null).isEmpty())
    }

    @Test
    fun settlesToOnlyTheRemainingAccountAfterWipe() {
        assertTrue(otherAccountAvatars(listOf(account("A")), activeLabel = "A").isEmpty())
    }
}

class NextNavAccountRefTest {
    @Test
    fun keepsLastRealRefAcrossWipeTeardownNull() {
        val afterTeardown = nextNavAccountRef(previous = "alice", current = null)
        assertEquals("alice", afterTeardown)
        assertTrue(shouldResetNavOnAccountChange(previous = afterTeardown, current = "bob"))
    }

    @Test
    fun adoptsTheSettledAccount() {
        assertEquals("bob", nextNavAccountRef(previous = "alice", current = "bob"))
        assertEquals("alice", nextNavAccountRef(previous = null, current = "alice"))
    }

    @Test
    fun retainsRefWhenDroppingToNoAccounts() {
        assertEquals("alice", nextNavAccountRef(previous = "alice", current = null))
    }
}
