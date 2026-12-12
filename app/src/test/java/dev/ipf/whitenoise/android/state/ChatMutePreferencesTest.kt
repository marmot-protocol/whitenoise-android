package dev.ipf.whitenoise.android.state

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatMutePreferencesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearPreferences() {
        context.clearPrefs("whitenoise.chat_mute")
    }

    @Test
    fun persistsOnlyHostOwnedMentionsMode() {
        ChatMutePreferences(context).setNotifyForMode("account", "group", ChatNotifyMode.MENTIONS_ONLY)
        val restored = ChatMutePreferences(context)
        assertEquals(ChatNotifyMode.MENTIONS_ONLY, restored.mode("account", "group"))
        assertFalse(
            restored.state.value.notificationModes
                .containsValue(ChatNotifyMode.NONE),
        )
    }

    @Test
    fun noneIsNeverPersistedAsAnAndroidMute() {
        ChatMutePreferences(context).setMode("account", "group", ChatNotifyMode.NONE)
        assertEquals(ChatNotifyMode.ALL, ChatMutePreferences(context).mode("account", "group"))
    }

    @Test
    fun muteCommandDoesNotReplaceSavedMentionsPreference() {
        val preferences = ChatMutePreferences(context)
        preferences.setNotifyForMode("account", "group", ChatNotifyMode.MENTIONS_ONLY)
        preferences.setMode("account", "group", ChatNotifyMode.NONE)
        assertEquals(ChatNotifyMode.MENTIONS_ONLY, ChatMutePreferences(context).mode("account", "group"))
        preferences.setNotifyForMode("account", "group", ChatNotifyMode.ALL)
        assertEquals(ChatNotifyMode.ALL, ChatMutePreferences(context).mode("account", "group"))
    }

    @Test
    fun legacyMuteRemainsUntilMdkConfirmation() {
        val shared = context.privatePrefs("whitenoise.chat_mute")
        shared
            .edit()
            .putStringSet("mutedConversations", setOf("account|group"))
            .putStringSet("muteExpiries", setOf("5000\u0000MENTIONS_ONLY\u0000account|group"))
            .commit()
        val preferences = ChatMutePreferences(context, shared)
        val legacy = preferences.legacyMuteEntries().single()
        assertEquals("account", legacy.accountRef)
        assertEquals("group", legacy.groupIdHex)
        assertEquals(5_000L, legacy.expiryMillis)
        assertEquals(ChatNotifyMode.MENTIONS_ONLY, legacy.restoreMode)
        assertTrue("account|group" in ChatMutePreferences.readMutedSet(shared))
        preferences.confirmLegacyMuteMigrated(legacy.key)
        assertTrue(ChatMutePreferences.readMutedSet(shared).isEmpty())
        assertTrue(ChatMutePreferences.readMuteExpiries(shared).isEmpty())
    }

    @Test
    fun corruptLegacyExpiryIsIgnoredWithoutInventingState() {
        val shared = context.privatePrefs("whitenoise.chat_mute")
        shared
            .edit()
            .putStringSet("mutedConversations", setOf("account|group"))
            .putStringSet("muteExpiries", setOf("broken\u0000NONE\u0000account|group"))
            .commit()
        val legacy = ChatMutePreferences(context, shared).legacyMuteEntries().single()
        assertEquals(null, legacy.expiryMillis)
        assertEquals(ChatNotifyMode.ALL, legacy.restoreMode)
    }

    @Test
    fun implicitAllAndExplicitMentionsSurviveRestart() {
        ChatMutePreferences(context).setNotifyForMode("alice", "mentions", ChatNotifyMode.MENTIONS_ONLY)
        val restored = ChatMutePreferences(context)
        assertEquals(ChatNotifyMode.ALL, restored.mode("alice", "old"))
        assertEquals(ChatNotifyMode.ALL, restored.mode("alice", "new"))
        assertEquals(ChatNotifyMode.ALL, restored.mode("bob", "mentions"))
        assertEquals(ChatNotifyMode.MENTIONS_ONLY, restored.mode("alice", "mentions"))
    }

    @Test
    fun explicitChoicesSurviveRestartAndAccountRemovalIsIsolated() {
        val preferences = ChatMutePreferences(context)
        preferences.setNotifyForMode("alice", "group", ChatNotifyMode.MENTIONS_ONLY)
        preferences.setNotifyForMode("bob", "group", ChatNotifyMode.MENTIONS_ONLY)
        val restored = ChatMutePreferences(context)
        assertEquals(ChatNotifyMode.MENTIONS_ONLY, restored.mode("alice", "group"))
        restored.setNotifyForMode("alice", "group", ChatNotifyMode.ALL)
        assertEquals(ChatNotifyMode.ALL, ChatMutePreferences(context).mode("alice", "group"))
        assertEquals(ChatNotifyMode.ALL, ChatMutePreferences(context).state.value.notificationModes["alice|group"])
        restored.removeAccount("alice")
        val afterRemoval = ChatMutePreferences(context)
        assertFalse(
            afterRemoval.state.value.notificationModes
                .containsKey("alice|group"),
        )
        assertEquals(ChatNotifyMode.MENTIONS_ONLY, afterRemoval.mode("bob", "group"))
    }

    @Test
    fun accountWipeMatchesTheEntireNormalizedLabel() {
        val preferences = ChatMutePreferences(context)
        preferences.setNotifyForMode("alice", "group", ChatNotifyMode.MENTIONS_ONLY)
        preferences.setNotifyForMode("alice|other", "group", ChatNotifyMode.MENTIONS_ONLY)
        preferences.removeAccount("   ")
        assertEquals(ChatNotifyMode.MENTIONS_ONLY, preferences.mode("alice", "group"))
        preferences.removeAccount(" alice ")
        val restored = ChatMutePreferences(context)
        assertEquals(ChatNotifyMode.ALL, restored.mode("alice", "group"))
        assertEquals(ChatNotifyMode.MENTIONS_ONLY, restored.mode("alice|other", "group"))
    }
}
