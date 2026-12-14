package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationAlertPreferencesTest {
    @Test
    fun existingAccountsKeepTheirLegacyChoiceUntilExplicitlyChanged() {
        val store = store()
        assertNull(store.choice("account", "group", NotificationChannelSpec.GROUP_MESSAGES))
        assertNull(store.choice("account", "group", NotificationChannelSpec.MENTIONS))
        assertTrue(store.state.value.isEmpty())
    }

    @Test
    fun switchesPersistIndependentlyAndStayScopedToTheirAccountAndChat() {
        val store = store()
        assertTrue(store.setEnabled("account", "group", NotificationChannelSpec.GROUP_MESSAGES, false))
        assertTrue(store.setEnabled("account", "group", NotificationChannelSpec.MENTIONS, true))
        assertFalse(store.choice("account", "group", NotificationChannelSpec.GROUP_MESSAGES)!!)
        assertTrue(store.choice("account", "group", NotificationChannelSpec.MENTIONS)!!)
        assertNull(store.choice("other", "group", NotificationChannelSpec.GROUP_MESSAGES))
        assertNull(store.choice("account", "other", NotificationChannelSpec.GROUP_MESSAGES))
        assertNull(store.choice("account", "group", NotificationChannelSpec.REACTIONS))
        assertEquals(false, store().choice("account", "group", NotificationChannelSpec.GROUP_MESSAGES))
    }

    @Test
    fun directMessagesAreIndependentAndUnsupportedCategoriesCannotBeHidden() {
        val store = store()
        assertTrue(store.setEnabled("account", "dm", NotificationChannelSpec.DIRECT_MESSAGES, false))
        assertNull(store.choice("account", "dm", NotificationChannelSpec.GROUP_MESSAGES))
        assertFalse(store.setEnabled("account", "dm", NotificationChannelSpec.GROUP_MEMBERSHIP, false))
        assertFalse(store.setEnabled("", "dm", NotificationChannelSpec.MENTIONS, false))
    }

    /** A pre-index installation can recover only matching old ids from its local chat snapshot. */
    @Test
    fun legacyChoicesAreIndexedOnlyForTheirOwnerAndPersistAcrossRestart() {
        val context = RuntimeEnvironment.getApplication().applicationContext
        val storage = context.getSharedPreferences("alert-test", Context.MODE_PRIVATE)
        store().setEnabled("account", "old", NotificationChannelSpec.REACTIONS, false)
        val indexes = storage.all.filterValues { it is Set<*> }.keys
        indexes.forEach { storage.edit().remove(it).apply() }
        val choices = store()
        assertTrue(choices.groupIdsForAccount("account").isEmpty())
        assertTrue(choices.groupIdsForAccount("other", listOf("old")).isEmpty())
        assertEquals(setOf("old"), choices.groupIdsForAccount("account", listOf("old", "unrelated")))
        assertEquals(setOf("old"), store().groupIdsForAccount("account"))
        choices.moveAlertChoices("account", "old", "new")
        assertEquals(setOf("new"), store().groupIdsForAccount("account"))
    }

    /** A stale orphan must not mask a different pre-index choice simply because their counts match. */
    @Test
    fun matchingHashesRecoverMissingIdsDespiteStaleEntriesAndMixedCase() {
        val context = RuntimeEnvironment.getApplication().applicationContext
        val storage = context.getSharedPreferences("alert-test", Context.MODE_PRIVATE)
        val channel = NotificationChannelSpec.REACTIONS
        store().setEnabled("account", "AA11", channel, false)
        val index =
            storage.all
                .filterValues { it is Set<*> }
                .keys
                .single()
        storage.edit().putStringSet(index, setOf("cc33")).apply()

        val choices = store()
        assertEquals(setOf("aa11"), choices.groupIdsForAccount("account", listOf("Aa11")))
        assertEquals(setOf("aa11"), store().groupIdsForAccount("account"))
        choices.moveAlertChoices("account", "AA11", "Bb22")
        val restarted = store()
        assertEquals(setOf("bb22"), restarted.groupIdsForAccount("account"))
        assertEquals(false, restarted.choice("account", "BB22", channel))
        assertNull(restarted.choice("account", "aa11", channel))
    }

    @Test
    fun accountRemovalErasesItsAlertChoicesButKeepsOtherAccounts() {
        val store = store()
        store.setEnabled("removed", "group", NotificationChannelSpec.MENTIONS, false)
        store.setEnabled("kept", "group", NotificationChannelSpec.MENTIONS, false)
        assertTrue(store.clearAccount("removed"))
        assertNull(store.choice("removed", "group", NotificationChannelSpec.MENTIONS))
        assertEquals(false, store.choice("kept", "group", NotificationChannelSpec.MENTIONS))
        val restarted = store()
        assertNull(restarted.choice("removed", "group", NotificationChannelSpec.MENTIONS))
        assertTrue(restarted.groupIdsForAccount("removed").isEmpty())
        assertTrue(restarted.retainAccounts(listOf("kept")))
        assertEquals(setOf("group"), restarted.groupIdsForAccount("kept"))
        assertEquals(false, restarted.choice("kept", "group", NotificationChannelSpec.MENTIONS))
        assertTrue(restarted.retainAccounts(emptyList()))
        assertTrue(store().state.value.isEmpty())
        assertTrue(store().groupIdsForAccount("kept").isEmpty())
    }

    @Test
    fun failedSavingRestoresThePreviousInMemoryPreference() {
        val context = RuntimeEnvironment.getApplication().applicationContext
        val delegate = context.getSharedPreferences("alert-failure-test", Context.MODE_PRIVATE)
        val failing =
            object : SharedPreferences by delegate {
                override fun edit(): SharedPreferences.Editor {
                    val editor = delegate.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun putBoolean(
                            key: String?,
                            value: Boolean,
                        ): SharedPreferences.Editor {
                            editor.putBoolean(key, value)
                            return this
                        }

                        override fun commit(): Boolean {
                            editor.commit()
                            return false
                        }
                    }
                }
            }
        val store = ConversationAlertPreferences(context, failing)
        assertFalse(store.setEnabled("account", "group", NotificationChannelSpec.MENTIONS, false))
        assertNull(store.choice("account", "group", NotificationChannelSpec.MENTIONS))
        val restarted = ConversationAlertPreferences(context, delegate)
        assertNull(restarted.choice("account", "group", NotificationChannelSpec.MENTIONS))
        assertTrue(restarted.groupIdsForAccount("account").isEmpty())
        val channel = NotificationChannelSpec.MENTIONS
        assertTrue(restarted.setEnabled("account", "group", channel, false))
        val indexes = delegate.all.filterValues { it is Set<*> }.keys
        indexes.forEach { delegate.edit().remove(it).apply() }
        val preIndex = ConversationAlertPreferences(context, failing)
        preIndex.groupIdsForAccount("account", listOf("group"))
        assertTrue(preIndex.needsLegacyIndex("account"))
        assertTrue(preIndex.groupIdsForAccount("account").isEmpty())
    }

    private fun store(): ConversationAlertPreferences {
        val context = RuntimeEnvironment.getApplication().applicationContext
        return ConversationAlertPreferences(context, context.getSharedPreferences("alert-test", Context.MODE_PRIVATE))
    }
}
