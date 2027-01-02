package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AgentMessageTargetPreferencesTest {
    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var store: AgentMessageTargetPreferences

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        prefs = context.getSharedPreferences("agent_message_target_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        store = AgentMessageTargetPreferences(prefs)
    }

    @Test
    fun persistsAndIsolatesTargetsPerAccountAndGroup() {
        assertNull(store.targetPubkeyHex(ACCOUNT_A, GROUP_1))

        store.updateTarget(ACCOUNT_A, GROUP_1, AGENT_1.uppercase())
        assertEquals(AGENT_1, store.targetPubkeyHex(ACCOUNT_A, GROUP_1))
        assertNull(store.targetPubkeyHex(ACCOUNT_A, GROUP_2))
        assertNull(store.targetPubkeyHex(ACCOUNT_B, GROUP_1))

        store.updateTarget(ACCOUNT_A, GROUP_1, AGENT_2)
        assertEquals(AGENT_2, store.targetPubkeyHex(ACCOUNT_A, GROUP_1))

        store.clearGroup(ACCOUNT_A, GROUP_1)
        assertNull(store.targetPubkeyHex(ACCOUNT_A, GROUP_1))
    }

    @Test
    fun explicitSuccessorClearSurvivesUpgradeRetryAndRestart() {
        store.updateTarget(ACCOUNT_A, GROUP_1, AGENT_1)
        store.updateTarget(ACCOUNT_A, GROUP_2, AGENT_2)
        store.updateTarget(ACCOUNT_A, GROUP_2, null)
        store.updateTarget(ACCOUNT_B, GROUP_2, AGENT_2)

        val restarted = AgentMessageTargetPreferences(prefs)
        restarted.moveGroup(ACCOUNT_A, GROUP_1, GROUP_2)

        assertNull(restarted.targetPubkeyHex(ACCOUNT_A, GROUP_1))
        assertNull(restarted.targetPubkeyHex(ACCOUNT_A, GROUP_2))
        assertEquals(AGENT_2, restarted.targetPubkeyHex(ACCOUNT_B, GROUP_2))
    }

    @Test
    fun trimsAccountAndNormalizesGroupAndPubkeyCase() {
        store.updateTarget("  $ACCOUNT_A  ", "  ${GROUP_1.uppercase()}  ", "  ${AGENT_1.uppercase()}  ")
        assertEquals(AGENT_1, store.targetPubkeyHex(ACCOUNT_A, GROUP_1))
    }

    @Test
    fun ignoresInvalidPubkeysAndBlankKeys() {
        store.updateTarget(ACCOUNT_A, GROUP_1, "not-a-hex-key")
        assertNull(store.targetPubkeyHex(ACCOUNT_A, GROUP_1))

        store.updateTarget("", GROUP_1, AGENT_1)
        store.updateTarget(ACCOUNT_A, "   ", AGENT_1)
        assertNull(store.targetPubkeyHex("", GROUP_1))
        assertNull(store.targetPubkeyHex(ACCOUNT_A, "   "))
    }

    @Test
    fun accountResidueMatcherRecognizesAgentMessageTargetKeys() {
        val leavingKey = requireNotNull(AgentMessageTargetPreferences.chatKey(ACCOUNT_A, GROUP_1))
        val stayingKey = requireNotNull(AgentMessageTargetPreferences.chatKey(ACCOUNT_B, GROUP_1))
        val match = AccountResidueMatch.departing(ACCOUNT_A, accountId = null)

        assertTrue(mainPreferenceAccountKey(leavingKey, match))
        assertFalse(mainPreferenceAccountKey(stayingKey, match))
    }

    /** Every saved target key of an account starts with its prefix, which a blank account does not have. */
    @Test
    fun accountPrefixStartsEveryTargetKeyOfThatAccount() {
        val prefix = requireNotNull(AgentMessageTargetPreferences.accountPrefix(" $ACCOUNT_A "))

        assertTrue(requireNotNull(AgentMessageTargetPreferences.chatKey(ACCOUNT_A, GROUP_1)).startsWith(prefix))
        assertFalse(requireNotNull(AgentMessageTargetPreferences.chatKey(ACCOUNT_B, GROUP_1)).startsWith(prefix))
        assertNull(AgentMessageTargetPreferences.accountPrefix(" "))
    }

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        const val GROUP_1 = "1122334455667788"
        const val GROUP_2 = "8877665544332211"
        val AGENT_1 = "aa".repeat(32)
        val AGENT_2 = "bb".repeat(32)
    }
}
