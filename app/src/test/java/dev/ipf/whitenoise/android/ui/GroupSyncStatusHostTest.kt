package dev.ipf.whitenoise.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** When the group-sync host may read MDK's recovery status for the active account. */
class GroupSyncStatusHostTest {
    /** An open account is not read while native start runs, so no worker starts before `Marmot.start()`. */
    @Test fun noReadBeforeTheRuntimeStarted() {
        assertNull(groupSyncReadAccount(runtimeStarted = false, ACCOUNT))
    }

    @Test fun readsTheActiveAccountOnceTheRuntimeStarted() {
        assertEquals(ACCOUNT, groupSyncReadAccount(runtimeStarted = true, ACCOUNT))
        assertNull(groupSyncReadAccount(runtimeStarted = true, null))
    }

    private companion object {
        const val ACCOUNT = "account-a"
    }
}
