package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.notifications.AgentSenderRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class KnownAgentAccountsStoreTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context
            .getSharedPreferences(TEST_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        AgentSenderRegistry.clearForTest()
        AgentSenderRegistry.onRemembered = null
    }

    @After
    fun tearDown() {
        AgentSenderRegistry.clearForTest()
        AgentSenderRegistry.onRemembered = null
    }

    private fun newStore(): KnownAgentAccountsStore =
        KnownAgentAccountsStore(
            context.getSharedPreferences(TEST_PREFS_NAME, Context.MODE_PRIVATE),
        )

    @Test
    fun rememberedAgentsPersistAcrossStoreInstances() {
        val first = newStore()
        assertTrue(first.remember("acct-1", "  ABCDEF0123  "))
        assertFalse(first.remember("acct-1", "abcdef0123"))

        val reloaded = newStore()
        assertTrue(reloaded.isKnownAgent("acct-1", "abcdef0123"))
        assertTrue(reloaded.isKnownAgent("acct-1", "ABCDEF0123"))
        assertEquals(setOf("abcdef0123"), reloaded.knownAgents("acct-1"))
    }

    @Test
    fun accountsAreIsolatedAndClearAccountOnlyClearsTarget() {
        val store = newStore()
        store.remember("acct-1", AGENT_A)
        store.remember("acct-2", AGENT_B)

        assertTrue(store.isKnownAgent("acct-1", AGENT_A))
        assertFalse(store.isKnownAgent("acct-1", AGENT_B))
        assertTrue(store.isKnownAgent("acct-2", AGENT_B))
        assertFalse(store.isKnownAgent("acct-2", AGENT_A))

        store.clearAccount("acct-1")
        assertFalse(store.isKnownAgent("acct-1", AGENT_A))
        assertTrue(store.isKnownAgent("acct-2", AGENT_B))

        val reloaded = newStore()
        assertTrue(reloaded.knownAgents("acct-1").isEmpty())
        assertEquals(setOf(AGENT_B), reloaded.knownAgents("acct-2"))
    }

    @Test
    fun snapshotExcludesOwnAccountAndNormalizesLookups() {
        val store = newStore()
        store.rememberAll("acct-1", listOf(AGENT_A, OWN_ACCOUNT.uppercase()))

        val snapshot = store.snapshot("acct-1", ownAccountIdHex = OWN_ACCOUNT)
        assertTrue(snapshot.contains(AGENT_A))
        assertTrue(snapshot.contains("  ${AGENT_A.uppercase()}  "))
        assertFalse(snapshot.contains(OWN_ACCOUNT))
        assertFalse(snapshot.contains(null))
        assertFalse(snapshot.contains("   "))
    }

    @Test
    fun revisionBumpsOnlyWhenPersistedSetChanges() {
        val store = newStore()
        val initial = store.revision.value

        assertFalse(store.remember("", AGENT_A))
        assertFalse(store.remember("acct-1", "   "))
        assertEquals(initial, store.revision.value)

        assertTrue(store.remember("acct-1", AGENT_A))
        assertEquals(initial + 1L, store.revision.value)

        assertFalse(store.remember("acct-1", AGENT_A.uppercase()))
        assertEquals(initial + 1L, store.revision.value)

        assertTrue(store.rememberAll("acct-1", listOf(AGENT_A, AGENT_B)))
        assertEquals(initial + 2L, store.revision.value)

        store.clearAccount("acct-1")
        assertEquals(initial + 3L, store.revision.value)
    }

    @Test
    fun storeEvictsOldestEntriesWhenExceedingMaxCapacity() {
        val store = newStore()
        val total = KnownAgentAccountsStore.MAX_ENTRIES_PER_ACCOUNT + 5
        val ids = (0 until total).map { index -> index.toString(16).padStart(64, '0') }
        assertTrue(store.rememberAll("acct-1", ids))

        val reloaded = newStore()
        val retained = reloaded.knownAgents("acct-1")
        assertEquals(KnownAgentAccountsStore.MAX_ENTRIES_PER_ACCOUNT, retained.size)
        for (i in 0 until 5) {
            assertFalse("oldest entry $i should be evicted", ids[i] in retained)
        }
        for (i in 5 until total) {
            assertTrue("newer entry $i should be kept", ids[i] in retained)
        }
    }

    @Test
    fun agentSenderRegistryHookMirrorsRememberedSendersIntoStore() {
        val store = newStore()
        AgentSenderRegistry.onRemembered = { account, sender -> store.remember(account, sender) }

        AgentSenderRegistry.remember("acct-1", "group-1", AGENT_A.uppercase())
        AgentSenderRegistry.remember("acct-2", "group-2", AGENT_B)

        assertTrue(store.isKnownAgent("acct-1", AGENT_A))
        assertFalse(store.isKnownAgent("acct-1", AGENT_B))
        assertEquals(setOf(AGENT_A), AgentSenderRegistry.knownSenders("acct-1"))
        assertEquals(setOf(AGENT_B), AgentSenderRegistry.knownSenders("acct-2"))
    }

    @Test
    fun removeAccountsClearsDepartedAccountResidueAndRegistryWhileKeepingOthers() {
        val store = newStore()
        AgentSenderRegistry.onRemembered = { account, sender -> store.remember(account, sender) }
        AgentSenderRegistry.remember("acct-1", "group-1", AGENT_A)
        AgentSenderRegistry.remember("acct-2", "group-2", AGENT_B)

        store.removeAccounts(AccountResidueMatch.departing(label = "acct-1", accountId = null))

        assertFalse(store.isKnownAgent("acct-1", AGENT_A))
        assertTrue(AgentSenderRegistry.knownSenders("acct-1").isEmpty())
        assertTrue(store.isKnownAgent("acct-2", AGENT_B))
        assertEquals(setOf(AGENT_B), AgentSenderRegistry.knownSenders("acct-2"))

        // Reactivating the wiped account cannot reimport stale entries from either disk or registry.
        val reloaded = newStore()
        reloaded.rememberAll("acct-1", AgentSenderRegistry.knownSenders("acct-1"))
        assertTrue(reloaded.knownAgents("acct-1").isEmpty())
        assertEquals(setOf(AGENT_B), reloaded.knownAgents("acct-2"))
    }

    private companion object {
        const val TEST_PREFS_NAME = "whitenoise.known_agent_accounts.test"
        val AGENT_A = "a".repeat(64)
        val AGENT_B = "b".repeat(64)
        val OWN_ACCOUNT = "f".repeat(64)
    }
}
