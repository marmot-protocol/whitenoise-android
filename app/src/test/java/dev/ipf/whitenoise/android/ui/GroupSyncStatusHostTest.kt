package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.state.AppPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** When the group-sync host may read MDK's recovery status for the active account. */
class GroupSyncStatusHostTest {
    /** A restored account is not read while bootstrap runs, so no worker starts before `Marmot.start()`. */
    @Test
    fun noReadBeforeBootstrapIsReady() {
        assertNull(groupSyncReadAccount(AppPhase.Bootstrapping, ACCOUNT))
        assertNull(groupSyncReadAccount(AppPhase.Onboarding, ACCOUNT))
    }

    /** Once local activation publishes Ready, the active account is read. */
    @Test
    fun readsTheActiveAccountOnceReady() {
        assertEquals(ACCOUNT, groupSyncReadAccount(AppPhase.Ready, ACCOUNT))
        assertNull(groupSyncReadAccount(AppPhase.Ready, null))
    }

    private companion object {
        const val ACCOUNT = "account-a"
    }
}
