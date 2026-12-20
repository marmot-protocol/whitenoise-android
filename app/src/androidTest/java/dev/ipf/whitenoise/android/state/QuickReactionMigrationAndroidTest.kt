package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.core.RecentEmojiList
import dev.ipf.whitenoise.android.ui.RecentEmojiPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies legacy quick reaction retirement against Android's separate preference files. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class QuickReactionMigrationAndroidTest {
    /** A legacy write after an interrupted upgrade cannot replace the saved device order. */
    @Test
    fun repeatingImportPreservesTheCurrentDeviceOrder() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val scopedName = "quick-reaction-migration-test"
            val legacyName = "quick-reaction-legacy-test"
            val scoped = context.getSharedPreferences(scopedName, Context.MODE_PRIVATE)
            val legacy = context.getSharedPreferences(legacyName, Context.MODE_PRIVATE)
            val legacyKey = RecentEmojiPreferences.QuickReactionEmojiKey
            val original = RecentEmojiList.DefaultQuickChoices.reversed()
            val edited = listOf("🚀") + original.take(5)
            val device = SettingScope.Device
            try {
                assertTrue(scoped.edit().clear().commit())
                val seeded =
                    legacy
                        .edit()
                        .clear()
                        .putString(legacyKey, original.joinToString("\n"))
                        .commit()
                assertTrue(seeded)
                val store = ScopedSettingsStore(scoped, Mutex())
                store.migrate(quickReactionMigration, emptyList(), legacy).getOrThrow()
                assertEquals(original, store.resolve(QUICK_REACTION_SETTING, device).value)
                assertFalse(legacy.contains(legacyKey))
                store.set(QUICK_REACTION_SETTING, device, edited).getOrThrow()

                assertTrue(legacy.edit().putString(legacyKey, original.joinToString("\n")).commit())
                val reopened = ScopedSettingsStore(scoped, Mutex())
                reopened.migrate(quickReactionMigration, emptyList(), legacy).getOrThrow()
                assertEquals(edited, reopened.resolve(QUICK_REACTION_SETTING, device).value)
                assertFalse(legacy.contains(legacyKey))
            } finally {
                context.deleteSharedPreferences(scopedName)
                context.deleteSharedPreferences(legacyName)
            }
        }
}
