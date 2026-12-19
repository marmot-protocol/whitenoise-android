package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A group profile context keeps the account, group and member that opened it, canonically spelled. */
class ProfileGroupContextTest {
    private val account = "personal"
    private val group = "aa".repeat(32)
    private val member = "bb".repeat(32)

    /** MDK stores ids as lowercase hex, so a context built from any spelling queries the same records. */
    @Test
    fun foldsGroupAndMemberIdsToStoredLowercaseHex() {
        assertEquals(
            ProfileGroupContext(account, group, member),
            profileGroupContext(account, " ${group.uppercase()} ", " ${member.uppercase()} "),
        )
    }

    /** The account reference is an opaque label, so its exact spelling survives, not a trimmed copy. */
    @Test
    fun keepsTheAccountReferenceSpelling() {
        assertEquals(
            " Personal ",
            profileGroupContext(" Personal ", group, member)?.accountRef,
        )
    }

    /** Every entry point outside a group supplies no identity, and no context is invented for it. */
    @Test
    fun aMissingIdentityMeansNoGroupContext() {
        assertNull(profileGroupContext(null, group, member))
        assertNull(profileGroupContext(account, null, member))
        assertNull(profileGroupContext(account, group, null))
    }

    /** Whitespace is not an identity: a blank part leaves the profile ordinary rather than half-scoped. */
    @Test
    fun aBlankIdentityMeansNoGroupContext() {
        assertNull(profileGroupContext("  ", group, member))
        assertNull(profileGroupContext(account, " ", member))
        assertNull(profileGroupContext(account, group, "\t\n"))
    }
}
