package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.core.RecentEmojiList
import dev.ipf.whitenoise.android.ui.RecentEmojiPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Quick reactions retain the old device order and isolate account and chat choices across restarts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class QuickReactionSettingTest {
    /** Import retires only the device's old quick reactions, and clearing each override follows the parent. */
    @Test
    fun importAndOverridesKeepOrderAndScopesAfterRestart() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val legacy = requireNotNull(quickReactionMigration.legacyPreferences(context))
            val preferences = context.getSharedPreferences("quick-reaction-test", Context.MODE_PRIVATE)
            val device = RecentEmojiList.DefaultQuickChoices + listOf(":marmot:", "🚀")
            val account = listOf("🎉") + device.take(5)
            val chat = listOf("👀") + device.take(5)
            val alice = SettingOwner("alice", "aa")
            val bob = SettingOwner("bob", "bb")
            val aliceChat = SettingScope.Chat(alice, "group")
            val bobChat = SettingScope.Chat(bob, "group")
            val key = QUICK_REACTION_SETTING

            RecentEmojiPreferences.save(context, listOf("🔥"))
            RecentEmojiPreferences.saveQuickReactions(context, device)
            val store = createScopedSettingsStore(preferences, Mutex(), context)
            store.migrate(quickReactionMigration, listOf(alice, bob), legacy).getOrThrow()
            store.set(key, SettingScope.Account(alice), account).getOrThrow()
            store.set(key, aliceChat, chat).getOrThrow()

            val restarted = createScopedSettingsStore(preferences, Mutex(), context)
            assertFalse(legacy.contains(RecentEmojiPreferences.QuickReactionEmojiKey))
            assertEquals(listOf("🔥"), RecentEmojiPreferences.load(context))
            assertEquals(ResolvedSetting(chat, SettingSource.Chat, chat), restarted.resolve(key, aliceChat))
            assertEquals(ResolvedSetting(device, SettingSource.Device, null), restarted.resolve(key, bobChat))
            assertEquals(account, restarted.resolve(key, SettingScope.Chat(alice, "other")).value)
            restarted.clear(key, aliceChat).getOrThrow()
            assertEquals(ResolvedSetting(account, SettingSource.Account, null), restarted.resolve(key, aliceChat))
            restarted.clear(key, SettingScope.Account(alice)).getOrThrow()
            assertEquals(device, restarted.resolve(key, aliceChat).value)
        }
}
