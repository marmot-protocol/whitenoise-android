package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignOutOutcomeTest {
    /** Builds a locally signing account summary, running unless signed out. */
    private fun account(
        label: String,
        signedOut: Boolean = false,
    ): AccountSummaryFfi = stateBAccount(label, "hex-$label").copy(signedOut = signedOut, running = !signedOut)

    /** An unlinked profile's successor must still be able to sign, including through an external signer. */
    @Test
    fun unlinkSkipsUnsignedBlankAndSignedOutAccounts() {
        val external = account("home").copy(localSigning = false, externalSigning = true, running = false)
        val unsigned = account("view").copy(localSigning = false)
        val skipped = listOf(account("work"), account(""), account("old", signedOut = true), unsigned)
        assertNull(signOutOutcome(skipped, "work").nextActiveRef)
        assertEquals("home", signOutOutcome(skipped + external, "work").nextActiveRef)
    }

    /** Removing a profile that was not in view leaves the one that was in view, wherever it sits in the list. */
    @Test
    fun removingAnotherProfileKeepsTheOneInView() =
        runBlocking {
            val left = listOf(account("alice"), account("bob"), account("carol"))
            assertEquals("carol", selectSuccessorAfterWipe(left, wipedRef = "old", inView = "carol") { true })
            assertEquals("bob", selectSuccessorAfterWipe(left, wipedRef = "old", inView = "bob") { true })
        }

    /** Wiping the profile in view, or one whose profile in view is gone or signed out, follows the sign-out rule. */
    @Test
    fun wipingTheProfileInViewMovesToARemainingOne() =
        runBlocking {
            val left = listOf(account("alice"), account("bob", signedOut = true))
            assertEquals("alice", selectSuccessorAfterWipe(left, wipedRef = "old", inView = "old") { true })
            assertEquals("alice", selectSuccessorAfterWipe(left, wipedRef = "old", inView = "bob") { true })
            assertEquals("alice", selectSuccessorAfterWipe(left, wipedRef = "old", inView = null) { true })
            assertNull(selectSuccessorAfterWipe(emptyList(), wipedRef = "old", inView = "old") { true })
        }

    @Test
    fun switchesToARemainingAccountAndStaysReady() {
        val outcome = signOutOutcome(accounts = listOf(account("alice"), account("bob")), activeRef = "alice")
        assertEquals("bob", outcome.nextActiveRef)
        assertEquals(AppPhase.Ready, outcome.phase)
    }

    @Test
    fun signingOutTheLastAccountDropsToOnboarding() {
        // Regression for #11: phase stayed Ready with no active account.
        val outcome = signOutOutcome(accounts = listOf(account("alice")), activeRef = "alice")
        assertNull(outcome.nextActiveRef)
        assertEquals(AppPhase.Onboarding, outcome.phase)
    }

    @Test
    fun signingOutWithNoAccountsLeftGoesToOnboarding() {
        val outcome = signOutOutcome(accounts = emptyList(), activeRef = "alice")
        assertNull(outcome.nextActiveRef)
        assertEquals(AppPhase.Onboarding, outcome.phase)
    }

    @Test
    fun retainedSignedOutAccountDoesNotBecomeTheNextActiveSession() {
        val outcome =
            signOutOutcome(accounts = listOf(account("alice"), account("bob", signedOut = true)), activeRef = "alice")
        assertNull(outcome.nextActiveRef)
        assertEquals(AppPhase.Onboarding, outcome.phase)
    }

    @Test
    fun skipsRetainedSignedOutAccountBeforeAUsableAccount() {
        val outcome =
            signOutOutcome(
                accounts =
                    listOf(account("alice"), account("bob", signedOut = true), account("carol")),
                activeRef = "alice",
            )
        assertEquals("carol", outcome.nextActiveRef)
        assertEquals(AppPhase.Ready, outcome.phase)
    }
}

class ShouldResetNavOnAccountChangeTest {
    @Test
    fun resetsWhenSwitchingBetweenTwoDistinctAccounts() {
        // #547: wiping the active account with another left stays Ready and pops deep nav to the chat list.
        assertTrue(shouldResetNavOnAccountChange(previous = "alice", current = "bob"))
    }

    @Test
    fun doesNotResetOnInitialComposition() {
        // A null previous (first composition or rebuild) keeps the saved screen (#386).
        assertFalse(shouldResetNavOnAccountChange(previous = null, current = "alice"))
    }

    @Test
    fun doesNotResetWhenAccountUnchanged() {
        // Recomposition with the same active ref keeps the current screen.
        assertFalse(shouldResetNavOnAccountChange(previous = "alice", current = "alice"))
    }

    @Test
    fun doesNotResetWhenAccountGoesAway() {
        // No accounts drops to Onboarding, which tears the shell down; no in-shell reset needed.
        assertFalse(shouldResetNavOnAccountChange(previous = "alice", current = null))
    }
}

class OtherAccountAvatarsTest {
    /** Builds a running account summary with the given sign-out and signing flags. */
    private fun account(
        label: String,
        signedOut: Boolean = false,
        localSigning: Boolean = true,
        externalSigning: Boolean = false,
    ): AccountSummaryFfi =
        stateBAccount(label, "hex-$label").copy(
            localSigning = localSigning,
            signedOut = signedOut,
            externalSigning = externalSigning,
        )

    @Test
    fun showsOtherSignedInAccountsBesideTheActiveOne() {
        val others = otherAccountAvatars(accounts = listOf(account("A"), account("B"), account("C")), activeLabel = "A")
        assertEquals(listOf("B", "C"), others.map { it.label })
    }

    @Test
    fun showsExternallySignedAccountsBesideTheActiveOne() {
        val others =
            otherAccountAvatars(
                accounts =
                    listOf(
                        account("A"),
                        account("Amber", localSigning = false, externalSigning = true),
                        account("read-only", localSigning = false),
                    ),
                activeLabel = "A",
            )
        assertEquals(listOf("Amber"), others.map { it.label })
    }

    /** Local and external signers are active identities; read-only, blank, and signed-out entries are not. */
    @Test
    fun signedInSigningAccountIncludesExternalSignersButNotReadOnlyOrSignedOut() {
        assertTrue(account("local").isSignedInSigningAccount())
        assertTrue(account("amber", localSigning = false, externalSigning = true).isSignedInSigningAccount())
        assertFalse(account("read-only", localSigning = false).isSignedInSigningAccount())
        assertFalse(account("signed-out", signedOut = true).isSignedInSigningAccount())
        assertFalse(account("", externalSigning = true).isSignedInSigningAccount())
    }

    /** Signing identity projection excludes retained signed-out and read-only accounts. */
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
        val others =
            otherAccountAvatars(
                accounts =
                    listOf(
                        account("A"),
                        account("B", signedOut = true),
                        account("C", localSigning = false),
                        account(""),
                        account("D"),
                    ),
                activeLabel = "A",
            )
        assertEquals(listOf("D"), others.map { it.label })
    }

    @Test
    fun presentsNothingWhileTheActiveAccountIsNull() {
        // #809: with a transiently null active label the row stays empty, flashing no wiped account.
        val staleSnapshot = listOf(account("A"), account("B"), account("C"))
        assertTrue(otherAccountAvatars(accounts = staleSnapshot, activeLabel = null).isEmpty())
    }

    @Test
    fun settlesToOnlyTheRemainingAccountAfterWipe() {
        // After the wipe, accounts is just A and active is A, so the row is empty.
        assertTrue(otherAccountAvatars(accounts = listOf(account("A")), activeLabel = "A").isEmpty())
    }
}

class NextNavAccountRefTest {
    @Test
    fun keepsLastRealRefAcrossWipeTeardownNull() {
        // #807: the tracker keeps the last real account across the wipe's null so the next is a change.
        val afterTeardown = nextNavAccountRef(previous = "alice", current = null)
        assertEquals("alice", afterTeardown)
        // Settling onto the next account is now a real alice -> bob change.
        assertTrue(shouldResetNavOnAccountChange(previous = afterTeardown, current = "bob"))
    }

    @Test
    fun adoptsTheSettledAccount() {
        // Once an account is active the tracker advances, so same-ref recomposition does not pop.
        assertEquals("bob", nextNavAccountRef(previous = "alice", current = "bob"))
        assertEquals("alice", nextNavAccountRef(previous = null, current = "alice"))
    }

    @Test
    fun retainsRefWhenDroppingToNoAccounts() {
        // Dropping to no accounts settles on null; the shell tears down at Onboarding anyway.
        assertEquals("alice", nextNavAccountRef(previous = "alice", current = null))
    }
}
