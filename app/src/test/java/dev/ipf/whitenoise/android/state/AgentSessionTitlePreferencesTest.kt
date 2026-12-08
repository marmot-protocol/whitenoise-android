package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentSessionTitlePreferencesTest {
    /** Chats show session titles by default; turning the default off reaches every chat that follows it. */
    @Test
    fun chatsFollowTheDeviceDefault() {
        val prefs = preferences("default")
        val owner = AgentSessionTitlePreferences(prefs)
        assertTrue(owner.showByDefault)
        assertEquals(AgentSessionTitleMode.Inherit, owner.mode(ACCOUNT, GROUP))
        assertTrue(owner.shows(ACCOUNT, GROUP))
        owner.updateDefault(false)
        assertFalse(owner.shows(ACCOUNT, GROUP))
        assertFalse(AgentSessionTitlePreferences(prefs).showByDefault)
    }

    /** A chat's own choice beats the default in both directions, survives a fresh reader and can follow it again. */
    @Test
    fun chatChoiceOverridesTheDefault() {
        val prefs = preferences("override")
        val owner = AgentSessionTitlePreferences(prefs)
        owner.updateMode(ACCOUNT, GROUP, AgentSessionTitleMode.Off)
        assertFalse(owner.shows(ACCOUNT, GROUP))
        assertTrue(owner.shows(ACCOUNT, OTHER_GROUP))
        owner.updateDefault(false)
        owner.updateMode(ACCOUNT, OTHER_GROUP, AgentSessionTitleMode.On)
        val fresh = AgentSessionTitlePreferences(prefs)
        assertEquals(AgentSessionTitleMode.Off, fresh.mode(ACCOUNT, GROUP))
        assertTrue(fresh.shows(ACCOUNT, OTHER_GROUP))
        owner.updateMode(ACCOUNT, GROUP, AgentSessionTitleMode.Inherit)
        assertNull(prefs.getString(AgentSessionTitlePreferences.chatKey(ACCOUNT, GROUP), null))
        assertEquals(AgentSessionTitleMode.Inherit, owner.mode(ACCOUNT, GROUP))
    }

    /** Choices are kept per account under the residue prefix, so removing an account removes them. */
    @Test
    fun chatKeysArePerAccountAndCarryTheResiduePrefix() {
        val key = AgentSessionTitlePreferences.chatKey(" $ACCOUNT ", GROUP.uppercase())
        assertEquals("${AgentSessionTitlePreferences.CHAT_KEY_PREFIX}$ACCOUNT:$GROUP", key)
        assertNull(AgentSessionTitlePreferences.chatKey(null, GROUP))
        assertNull(AgentSessionTitlePreferences.chatKey(ACCOUNT, " "))
        val owner = AgentSessionTitlePreferences(preferences("accounts"))
        owner.updateMode(ACCOUNT, GROUP, AgentSessionTitleMode.Off)
        assertEquals(AgentSessionTitleMode.Inherit, owner.mode(OTHER_ACCOUNT, GROUP))
    }

    /** An unknown stored value, or the stored name of the default, reads as following the default. */
    @Test
    fun unknownStoredValueFollowsTheDefault() {
        val prefs = preferences("unknown")
        prefs.edit().putString(AgentSessionTitlePreferences.chatKey(ACCOUNT, GROUP), "Sometimes").commit()
        prefs.edit().putString(AgentSessionTitlePreferences.chatKey(ACCOUNT, OTHER_GROUP), "Inherit").commit()
        val owner = AgentSessionTitlePreferences(prefs)
        assertEquals(AgentSessionTitleMode.Inherit, owner.mode(ACCOUNT, GROUP))
        assertEquals(AgentSessionTitleMode.Inherit, owner.mode(ACCOUNT, OTHER_GROUP))
    }

    private fun preferences(name: String): SharedPreferences =
        ApplicationProvider
            .getApplicationContext<Context>()
            .getSharedPreferences("agent-session-title-test-$name", Context.MODE_PRIVATE)
            .also { it.edit().clear().commit() }

    private companion object {
        val ACCOUNT = "ab".repeat(32)
        val OTHER_ACCOUNT = "cd".repeat(32)
        val GROUP = "01".repeat(32)
        val OTHER_GROUP = "02".repeat(32)
    }
}
