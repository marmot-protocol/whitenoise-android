package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.notifications.InMemorySharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The "Your agent" marks: one account's own, kept by public key, and gone with the account. */
@RunWith(RobolectricTestRunner::class)
class MyAgentsStoreTest {
    private val preferences =
        ApplicationProvider
            .getApplicationContext<Context>()
            .getSharedPreferences("test.my_agents", Context.MODE_PRIVATE)

    /** Each test starts without stored marks. */
    @Before
    fun setUp() {
        preferences.edit().clear().commit()
    }

    /** A second store reads what the first one saved, as after a restart. */
    private fun newStore() = MyAgentsStore(preferences)

    /** A mark survives a restart and goes away when the user removes it. */
    @Test
    fun marksPersistAndCanBeTakenBack() {
        val store = newStore()
        assertTrue(store.setMine("acct-1", AGENT_A.uppercase(), mine = true))
        val marked = store.revision.value
        assertTrue("it is already stored", store.setMine("acct-1", AGENT_A, mine = true))
        assertEquals("marking twice changes nothing", marked, store.revision.value)
        assertEquals(setOf(AGENT_A), newStore().marked("acct-1"))

        assertTrue(store.setMine("acct-1", AGENT_A, mine = false))
        assertTrue(newStore().marked("acct-1").isEmpty())
        assertTrue("nothing is left behind", preferences.all.isEmpty())
    }

    /** A name, an npub or part of a key is never a mark; only a complete public key is. */
    @Test
    fun onlyACompletePublicKeyCanBeMarked() {
        val store = newStore()
        listOf("", "   ", "Codex", "npub1" + "a".repeat(58), "a".repeat(63), "g".repeat(64)).forEach {
            assertFalse(it, store.setMine("acct-1", it, mine = true))
        }
        assertFalse(store.setMine("", AGENT_A, mine = true))
        assertTrue(preferences.all.isEmpty())
    }

    /** Accounts with similar names stay apart as well. */
    @Test
    fun accountsNeverSeeEachOthersMarks() {
        val store = newStore()
        store.setMine("acct-1", AGENT_A, mine = true)
        store.setMine("acct-10", AGENT_B, mine = true)

        assertTrue(store.snapshot("acct-1", OWN).contains(AGENT_A))
        assertFalse(store.snapshot("acct-1", OWN).contains(AGENT_B))
        assertFalse(store.snapshot("acct-10", OWN).contains(AGENT_A))
        assertEquals(MyAgents.None, store.snapshot(null, null))
    }

    /** Removing one account takes its marks along, also when a new process never loaded them. */
    @Test
    fun removingAnAccountRemovesOnlyItsMarks() {
        newStore().apply {
            setMine("acct-1", AGENT_A, mine = true)
            setMine("acct-10", AGENT_B, mine = true)
        }
        val store = newStore()
        val before = store.revision.value
        store.removeAccounts(AccountResidueMatch.departing("acct-1", accountId = null))

        assertTrue(store.marked("acct-1").isEmpty())
        assertEquals(setOf(AGENT_B), newStore().marked("acct-10"))
        assertEquals(before + 1L, store.revision.value)
    }

    /** The user's own key never shows the mark. */
    @Test
    fun theAccountItselfIsNeverItsOwnAgent() {
        val store = newStore()
        store.setMine("acct-1", OWN, mine = true)
        assertFalse(store.snapshot("acct-1", OWN.uppercase()).contains(OWN))
    }

    /** Damaged entries are dropped and the valid ones stay. */
    @Test
    fun aDamagedPreferenceReadsAsTheMarksThatAreLeft() {
        newStore().setMine("acct-1", AGENT_A, mine = true)
        val key = preferences.all.keys.single()
        preferences.edit().putString(key, "Codex,,$AGENT_B,${"a".repeat(10)}").commit()
        assertEquals(setOf(AGENT_B), newStore().marked("acct-1"))
        preferences.edit().putInt(key, 1).commit()
        assertTrue(newStore().marked("acct-1").isEmpty())
    }

    /** A mark that never reached the disk would be gone after a restart, so it is not shown at all. */
    @Test
    fun aMarkThatCannotBeSavedIsNotShown() {
        val disk = InMemorySharedPreferences(failNextCommit = true)
        val store = MyAgentsStore(disk)
        assertFalse(store.setMine("acct-1", AGENT_A, mine = true))
        assertTrue(store.marked("acct-1").isEmpty())
        assertEquals(0L, store.revision.value)

        assertTrue(store.setMine("acct-1", AGENT_B, mine = true))
        disk.restart()
        assertEquals("a later mark must not save the failed one", setOf(AGENT_B), MyAgentsStore(disk).marked("acct-1"))
    }

    /** A mark that is still on disk would be back after a restart, so it stays visible. */
    @Test
    fun aMarkThatCannotBeRemovedStays() {
        val disk = InMemorySharedPreferences()
        val store = MyAgentsStore(disk)
        store.setMine("acct-1", AGENT_A, mine = true)
        disk.failNextCommit = true
        assertFalse(store.setMine("acct-1", AGENT_A, mine = false))
        assertEquals(setOf(AGENT_A), store.marked("acct-1"))
        disk.restart()
        assertEquals(setOf(AGENT_A), MyAgentsStore(disk).marked("acct-1"))
    }

    /** Cleanup that did not reach the disk reports it, and a second try finishes it. */
    @Test
    fun aFailedCleanupIsReportedAndCanBeRepeated() {
        val disk = InMemorySharedPreferences()
        val store = MyAgentsStore(disk)
        store.setMine("acct-1", AGENT_A, mine = true)
        val account = AccountResidueMatch.departing("acct-1", accountId = null)
        disk.failNextCommit = true
        assertThrows(IllegalStateException::class.java) { store.removeAccounts(account) }

        store.removeAccounts(account)
        disk.restart()
        assertTrue(MyAgentsStore(disk).marked("acct-1").isEmpty())
    }

    private companion object {
        val AGENT_A = "a".repeat(64)
        val AGENT_B = "b".repeat(64)
        val OWN = "c".repeat(64)
    }
}
