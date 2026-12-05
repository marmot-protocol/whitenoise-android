package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatMutePreferencesTest {
    @Test
    fun persistsOnlyHostOwnedMentionsMode() {
        val context = RuntimeEnvironment.getApplication()
        clear(context)
        val preferences = ChatMutePreferences(context)

        preferences.setNotifyForMode("account", "group", ChatNotifyMode.MENTIONS_ONLY)
        val restored = ChatMutePreferences(context)

        assertEquals(ChatNotifyMode.MENTIONS_ONLY, restored.mode("account", "group"))
        assertFalse(
            restored.state.value.notificationModes
                .containsValue(ChatNotifyMode.NONE),
        )
    }

    @Test
    fun noneIsNeverPersistedAsAnAndroidMute() {
        val context = RuntimeEnvironment.getApplication()
        clear(context)
        val preferences = ChatMutePreferences(context)

        preferences.setMode("account", "group", ChatNotifyMode.NONE)

        assertEquals(ChatNotifyMode.ALL, ChatMutePreferences(context).mode("account", "group"))
    }

    /** A command-only mute does not replace the preference restored after durable unmute. */
    @Test
    fun muteCommandDoesNotReplaceSavedMentionsPreference() {
        val context = RuntimeEnvironment.getApplication()
        clear(context)
        val preferences = ChatMutePreferences(context)
        preferences.setNotifyForMode("account", "group", ChatNotifyMode.MENTIONS_ONLY)

        preferences.setMode("account", "group", ChatNotifyMode.NONE)

        assertEquals(ChatNotifyMode.MENTIONS_ONLY, ChatMutePreferences(context).mode("account", "group"))
        preferences.setNotifyForMode("account", "group", ChatNotifyMode.ALL)
        assertEquals(ChatNotifyMode.ALL, ChatMutePreferences(context).mode("account", "group"))
    }

    @Test
    fun legacyMuteRemainsUntilMdkConfirmation() {
        val context = RuntimeEnvironment.getApplication()
        clear(context)
        val shared = context.getSharedPreferences("whitenoise.chat_mute", Context.MODE_PRIVATE)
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
        val context = RuntimeEnvironment.getApplication()
        clear(context)
        val shared = context.getSharedPreferences("whitenoise.chat_mute", Context.MODE_PRIVATE)
        shared
            .edit()
            .putStringSet("mutedConversations", setOf("account|group"))
            .putStringSet("muteExpiries", setOf("broken\u0000NONE\u0000account|group"))
            .commit()

        val legacy = ChatMutePreferences(context, shared).legacyMuteEntries().single()

        assertEquals(null, legacy.expiryMillis)
        assertEquals(ChatNotifyMode.ALL, legacy.restoreMode)
    }

    /** New and previously implicit groups keep All without scanning accounts or migrating startup state. */
    @Test
    fun implicitAllAndExplicitMentionsSurviveRestart() {
        val context = RuntimeEnvironment.getApplication()
        clear(context)
        val preferences = ChatMutePreferences(context)
        preferences.setNotifyForMode("alice", "mentions", ChatNotifyMode.MENTIONS_ONLY)
        val restored = ChatMutePreferences(context)
        assertEquals(ChatNotifyMode.ALL, restored.mode("alice", "old"))
        assertEquals(ChatNotifyMode.ALL, restored.mode("alice", "new"))
        assertEquals(ChatNotifyMode.ALL, restored.mode("bob", "mentions"))
        assertEquals(ChatNotifyMode.MENTIONS_ONLY, restored.mode("alice", "mentions"))
    }

    /** Both explicit choices survive restart/rejoin and removal erases only the intended identity. */
    @Test
    fun explicitChoicesSurviveRestartAndAccountRemovalIsIsolated() {
        val context = RuntimeEnvironment.getApplication()
        clear(context)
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

    /** Normalization and the final group separator protect similarly prefixed account labels. */
    @Test
    fun accountWipeMatchesTheEntireNormalizedLabel() {
        val context = RuntimeEnvironment.getApplication()
        clear(context)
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

    /** Construction leaves the file unread; the first read returns the stored choices, so startup never waits on it. */
    @Test
    fun storedChoicesLoadOnFirstReadInsteadOfConstruction() {
        val context = RuntimeEnvironment.getApplication()
        clear(context)
        ChatMutePreferences(context).setNotifyForMode("alice", "group", ChatNotifyMode.MENTIONS_ONLY)
        val backing = CountingPreferences(context.getSharedPreferences("whitenoise.chat_mute", Context.MODE_PRIVATE))

        val restored = ChatMutePreferences(context, backing)

        assertEquals(0, backing.reads)
        assertEquals(ChatNotifyMode.MENTIONS_ONLY, restored.mode("alice", "group"))
        val firstLoad = backing.reads
        assertTrue(firstLoad > 0)
        assertEquals(ChatNotifyMode.MENTIONS_ONLY, restored.state.value.notificationModes["alice|group"])
        assertEquals(ChatNotifyMode.ALL, restored.mode("alice", "other"))
        assertEquals(firstLoad, backing.reads)
    }

    /** Counts reads of the stored choice sets so a test can see when the file is first read. */
    private class CountingPreferences(
        private val delegate: SharedPreferences,
    ) : SharedPreferences by delegate {
        var reads = 0

        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? {
            reads += 1
            return delegate.getStringSet(key, defValues)
        }
    }

    /** Isolates persisted preference scenarios from earlier test instances. */
    private fun clear(context: Context) {
        context
            .getSharedPreferences("whitenoise.chat_mute", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }
}
