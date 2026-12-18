package dev.ipf.whitenoise.android.ui.account

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import org.junit.Assert.assertEquals
import org.junit.Test

class AccountSelectorStateTest {
    @Test fun preservesAccountOrderAndDerivesActiveHighlight() {
        val state =
            accountSelectorState(
                accounts = listOf(account("work"), account("personal"), account("archive")),
                activeAccountRef = "personal",
                refreshing = false,
            )
        assertEquals(listOf("work", "personal", "archive"), state.accounts.map { it.label })
        assertEquals(listOf(false, true, false), state.accounts.map { it.isActive })
    }

    /** Builds a running, locally signing account summary for the given label. */
    private fun account(label: String): AccountSummaryFfi = UiOtherFixtures.account(label, "hex-$label")
}
