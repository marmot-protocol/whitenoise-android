package dev.ipf.whitenoise.android.state

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ShortcutManager
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.notifications.ConversationNotificationChannels
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.PinnedConversationNavigation
import dev.ipf.whitenoise.android.notifications.PinnedConversationTokens
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.notifications.pinnedGroupIds
import dev.ipf.whitenoise.android.notifications.setPinnedConversationTestKey
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/** The chat upgrade store is opened once per process, and what stays in memory always matches the disk. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatUpgradeResourceCacheTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context: Context get() = RuntimeEnvironment.getApplication()

    /** Counts every open and seal. A new instance starts with nothing cached, like a new process. */
    private class CountingKeyProvider : SecureStoreKeyProvider {
        var uses = 0

        override fun secretKey(): SecretKey = KEY.also { uses++ }
    }

    @Before
    fun setUp() = setPinnedConversationTestKey(KEY)

    @After
    fun tearDown() {
        setPinnedConversationTestKey(null)
        installLocalStoreTestKeys()
    }

    /** Each account reads its pins, known chats and unmatched hashes, but the Keystore opens the file once. */
    @Test
    fun startupOpensTheStoreOnceForAllAccounts() =
        runTest {
            val accounts =
                listOf("acct-a" to "11", "acct-b" to "22", "acct-c" to "33").map { (label, byte) ->
                    AccountSummaryFfi(label, byte.repeat(32), true, false, false, true, false)
                }
            accounts.forEach { pin(it.label) }
            createOrphanChannel()
            newProcess()
            coldAppState().indexLegacyAlertGroups(accounts) { emptyList() }

            val provider = newProcess()
            val app = coldAppState()
            app.indexLegacyAlertGroups(accounts) { error("a settled account must not read its chat list") }

            assertEquals(1, provider.uses)
            val resources = app.conversationAlertPreferences.resources
            accounts.forEach {
                assertEquals(mapOf(PINNED to PINNED), resources.entries(it.label))
                assertEquals(1, resources.unmatchedHashes(it.label).size)
            }
            assertEquals(1, provider.uses)
        }

    /** Plain sign-out keeps the inventory for signing back in, in memory and on disk alike. */
    @Test
    fun plainSignOutKeepsTheInventory() =
        runMainLooperTest {
            newProcess()
            val app = emptyAppState()
            app.installSignOutRuntime()
            val resources = app.conversationAlertPreferences.resources
            resources.remember(ACCOUNT_REF, listOf("aa")) { true }

            assertEquals(SignOutCompletion.Complete, app.signOutActiveAccount())

            assertEquals(mapOf("aa" to "aa"), resources.entries(ACCOUNT_REF))
            assertEquals(mapOf("aa" to "aa"), afterRestart().entries(ACCOUNT_REF))
        }

    /** A wiped account is gone from memory at once, for every instance, and the other account stays. */
    @Test
    fun wipeRemovesTheAccountFromMemoryAndDisk() {
        newProcess()
        val app = coldAppState()
        val other = ChatUpgradeResources(context)
        listOf("acct-a", "acct-b").forEach { account ->
            other.remember(account, listOf("aa")) { true }
            other.replaceUnmatchedHashes(account, setOf("c:orphan")) { true }
        }

        assertTrue(app.conversationAlertPreferences.clearAccount("acct-a"))

        listOf(app.conversationAlertPreferences.resources, other, afterRestart()).forEach { resources ->
            assertTrue(resources.entries("acct-a").isEmpty())
            assertTrue(resources.unmatchedHashes("acct-a").isEmpty())
            assertEquals(mapOf("aa" to "aa"), resources.entries("acct-b"))
            assertEquals(setOf("c:orphan"), resources.unmatchedHashes("acct-b"))
        }
    }

    /** A write that never reached the disk is not served from memory, whether it added or removed entries. */
    @Test
    fun failedWriteLeavesTheStoredInventoryReadable() {
        newProcess()
        val disk = ProcessContext(context)
        val resources = ChatUpgradeResources(disk)
        resources.remember("acct-a", listOf("aa")) { true }

        disk.failNextCommit = true
        assertThrows(IllegalStateException::class.java) { resources.remember("acct-a", listOf("bb")) { true } }
        assertEquals(mapOf("aa" to "aa"), resources.entries("acct-a"))
        assertEquals(mapOf("aa" to "aa"), ChatUpgradeResources(context).entries("acct-a"))

        disk.failNextCommit = true
        assertEquals(false, resources.remove { true })
        assertEquals(mapOf("aa" to "aa"), resources.entries("acct-a"))
        assertEquals(mapOf("aa" to "aa"), afterRestart().entries("acct-a"))
    }

    private fun newProcess() = CountingKeyProvider().also(ChatUpgradeResources::installKeyProvider)

    /** Reads the stored file with nothing cached. */
    private fun afterRestart(): ChatUpgradeResources {
        newProcess()
        return ChatUpgradeResources(context)
    }

    private fun coldAppState() =
        WhiteNoiseAppState(
            context = ProcessContext(context),
            draftStore = DraftStore(InMemoryDraftPersistence()),
            accountIdHexResolver = { null },
            accounts = emptyList(),
            activeAccountRef = null,
        )

    /** Pins one chat of [account] to the launcher the way the app does. */
    private fun pin(account: String) {
        val manager = context.getSystemService(ShortcutManager::class.java)
        shadowOf(manager).setIsRequestPinShortcutSupported(true)
        val capability = checkNotNull(PinnedConversationTokens.create(context).issue(account, PINNED))
        val shortcut =
            ShortcutInfoCompat
                .Builder(context, capability.shortcutId)
                .setShortLabel("Pinned")
                .setIntent(PinnedConversationNavigation.intent(context, capability))
                .build()
        assertTrue(ShortcutManagerCompat.requestPinShortcut(context, shortcut, null))
        assertEquals(listOf(PINNED), context.pinnedGroupIds()[account])
    }

    /** A chat channel no account can explain, so every account records its hash as unmatched. */
    private fun createOrphanChannel() {
        val parent = NotificationChannelSpec.GROUP_MESSAGES.id
        val shortcut = checkNotNull(conversationShortcutId("acct-gone", "dd44"))
        val id = ConversationNotificationChannels.conversationChannelId(parent, shortcut)
        val channel = NotificationChannel(id, "Orphan", NotificationManager.IMPORTANCE_DEFAULT)
        channel.setConversationId(parent, shortcut)
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    /**
     * Its own application context, so app state reuses nothing from an earlier "process".
     * Like Android, a failed commit reports false but has already changed the preferences in memory.
     */
    private class ProcessContext(
        base: Context,
    ) : ContextWrapper(base) {
        var failNextCommit = false

        private fun takeFailure() = failNextCommit.also { failNextCommit = false }

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            val backing = super.getSharedPreferences(name, mode)
            return object : SharedPreferences by backing {
                override fun edit(): SharedPreferences.Editor {
                    val editor = backing.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun commit(): Boolean = editor.commit() && !takeFailure()
                    }
                }
            }
        }
    }

    private companion object {
        val KEY = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val PINNED = "ab".repeat(16)
    }
}
