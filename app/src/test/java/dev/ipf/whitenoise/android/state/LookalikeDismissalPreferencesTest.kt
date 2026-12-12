package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LookalikeDismissalPreferencesTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context
            .getSharedPreferences(LOOKALIKE_DISMISSAL_PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun persistsDismissalScopedToAccountAndPair() {
        val candidate = "aa".repeat(32)
        val matched = "11".repeat(32)
        val otherMatched = "22".repeat(32)

        val store = LookalikeDismissalPreferences(context)
        assertEquals(emptySet<Pair<String, String>>(), store.dismissedPairs("acct-a"))

        store.dismiss("acct-a", candidate.uppercase(), matched.uppercase())
        assertEquals(setOf(candidate to matched), store.dismissedPairs("acct-a"))
        assertEquals(emptySet<Pair<String, String>>(), store.dismissedPairs("acct-b"))

        val reloaded = LookalikeDismissalPreferences(context)
        assertEquals(setOf(candidate to matched), reloaded.dismissedPairs("acct-a"))
        assertEquals(emptySet<Pair<String, String>>(), reloaded.dismissedPairs("acct-b"))
        assertEquals(
            setOf(candidate to matched),
            reloaded.dismissedPairs("acct-a") - (candidate to otherMatched),
        )
    }

    @Test
    fun removeAccountsPrunesInMemoryAndDiskStateWithoutRecreatingStore() {
        val candidate = "aa".repeat(32)
        val matched = "11".repeat(32)
        val store = LookalikeDismissalPreferences(context)
        store.dismiss("acct-a", candidate, matched)
        store.dismiss("acct-b", candidate, matched)

        store.removeAccounts { it == "acct-a" }

        assertEquals(emptySet<Pair<String, String>>(), store.dismissedPairs("acct-a"))
        assertEquals(setOf(candidate to matched), store.dismissedPairs("acct-b"))

        val reloadedAfterWipe = LookalikeDismissalPreferences(context)
        assertEquals(emptySet<Pair<String, String>>(), reloadedAfterWipe.dismissedPairs("acct-a"))
        assertEquals(setOf(candidate to matched), reloadedAfterWipe.dismissedPairs("acct-b"))

        store.removeAccounts { it == "acct-b" }
        assertEquals(emptySet<Pair<String, String>>(), store.dismissedPairs("acct-b"))
        assertEquals(emptySet<String>(), store.state.value)
    }

    @Test
    fun entryKeyMatchesLengthPrefixedAccountCleanupFormat() {
        val key = LookalikeDismissalPreferences.entryKey("acct:1", "AA".repeat(32), "11".repeat(32))
        assertEquals("acct:1", lengthPrefixedAccount(requireNotNull(key), keyPrefix = ""))
    }
}
