package dev.ipf.whitenoise.android.ui.account

import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import org.junit.Assert.assertEquals
import org.junit.Test

/** Presentation order never mutates the source ordering used for native quick cycling. */
class ProfileSwitcherPresentationTest {
    @Test fun activeFirstRetainsNativeOrderAndRecoveryStates() {
        val accounts =
            listOf(
                UiOtherFixtures.account("a", "aa"),
                UiOtherFixtures.account("b", "bb"),
                UiOtherFixtures.account("retained", "cc").copy(signedOut = true, running = false),
                UiOtherFixtures.account("read-only", "dd").copy(localSigning = false, running = false),
            )
        val state = accountSelectorState(accounts, "b", true)
        val presented = profileSwitcherPresentation(state)
        assertEquals(listOf("b", "a", "retained", "read-only"), presented.map { it.label })
        assertEquals(listOf("a", "b", "retained", "read-only"), state.accounts.map { it.label })
        assertEquals(true, presented[2].isSignedOut)
        assertEquals(true, presented[3].isReadOnly)
    }

    /** A profile another device unlinked is marked, so its row can say so and offer removal instead of a switch. */
    @Test fun anUnlinkedProfileIsMarked() {
        val accounts =
            listOf(
                UiOtherFixtures.account("main", "aa"),
                UiOtherFixtures.account("old", "bb").copy(signedOut = true, running = false, unlinked = true),
            )
        val presented = profileSwitcherPresentation(accountSelectorState(accounts, "main", false))
        assertEquals(listOf(false, true), presented.map { it.isUnlinked })
    }

    @Test fun removedActiveDoesNotCreateAPhantomProfile() {
        val state = accountSelectorState(emptyList(), "removed", false)
        assertEquals(emptyList<AccountSelectorAccountState>(), profileSwitcherPresentation(state))
    }
}
