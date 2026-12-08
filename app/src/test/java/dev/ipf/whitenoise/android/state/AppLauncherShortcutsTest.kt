package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.notifications.InFlightConversationShortcuts
import dev.ipf.whitenoise.android.notifications.PinnedConversationShortcuts
import dev.ipf.whitenoise.android.notifications.PinnedConversationTokens
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.notifications.setPinnedConversationTestKey
import dev.ipf.whitenoise.android.share.UNCHANGED_INPUT_WINDOW_MILLIS
import dev.ipf.whitenoise.android.share.chat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowShortcutManager
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration
import java.util.Collections
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec

/**
 * Launcher publications [AppLauncherShortcuts] queues are bound to the account, runtime and publication token
 * captured at the request, and a newer request replaces one still queued. Android's shortcut service is real.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en", shadows = [CountingShortcutManager::class])
class AppLauncherShortcutsTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val host = RecordingHost()
    private lateinit var shortcuts: AppLauncherShortcuts
    private var pinnedId: String? = null

    /** Installs a deterministic launcher-credential key, since Robolectric has no Android Keystore. */
    @Before
    fun setUp() {
        setPinnedConversationTestKey(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))
        val preferences = context.getSharedPreferences("app-launcher-shortcuts-test", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        val pictures = ContactPictureStore(preferences, File(context.noBackupFilesDir, "app-launcher-shortcuts-test"))
        shortcuts = AppLauncherShortcuts(context, pictures, host)
    }

    /** Clears the platform inventory and credential key so no state leaks into another test class. */
    @After
    fun tearDown() {
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
        InFlightConversationShortcuts.clearForTests()
        setPinnedConversationTestKey(null)
    }

    /** Direct Share queued for one account is dropped when the user switches away before it runs. */
    @Test
    fun shareShortcutsQueuedBeforeAnAccountSwitchAreNotPublished() =
        runTest {
            host.mutationsScope = this
            shortcuts.publishShareShortcuts(listOf(chat(GROUP, pending = false)))
            host.activeAccountRef = OTHER_ACCOUNT
            shortcuts.shareShortcutPublishJob?.join()
            assertEquals(emptyList<String>(), dynamicShortcutIds())

            host.activeAccountRef = ACCOUNT
            shortcuts.publishShareShortcuts(listOf(chat(GROUP, pending = false)))
            shortcuts.shareShortcutPublishJob?.join()
            assertEquals(1, dynamicShortcutIds().size)
        }

    /** A publication queued before the native runtime was replaced is dropped with that runtime. */
    @Test
    fun shareShortcutsQueuedBeforeARuntimeReplacementAreNotPublished() =
        runTest {
            host.mutationsScope = this
            shortcuts.publishShareShortcuts(listOf(chat(GROUP, pending = false)))
            host.runtimeGeneration++
            shortcuts.shareShortcutPublishJob?.join()
            assertEquals(emptyList<String>(), dynamicShortcutIds())
        }

    /** A conversation removed after the request was queued cannot be recreated as a share target when it runs. */
    @Test
    fun shareShortcutsQueuedBeforeARemovalAreNotPublished() =
        runTest {
            host.mutationsScope = this
            shortcuts.publishShareShortcuts(listOf(chat(GROUP, pending = false)))
            PinnedConversationTokens.create(context).revokeGroup(ACCOUNT, GROUP)
            shortcuts.shareShortcutPublishJob?.join()
            assertEquals(emptyList<String>(), dynamicShortcutIds())
        }

    /** A newer Direct Share request replaces a queued older one, so the older list never reaches the launcher. */
    @Test
    fun newerShareRequestReplacesAQueuedOlderOne() =
        runTest {
            host.mutationsScope = this
            shortcuts.publishShareShortcuts(listOf(chat(OLDER_GROUP, pending = false)))
            val older = checkNotNull(shortcuts.shareShortcutPublishJob)
            shortcuts.publishShareShortcuts(listOf(chat(GROUP, pending = false)))
            older.join()
            shortcuts.shareShortcutPublishJob?.join()

            assertFalse(OLDER_GROUP in host.pictureRequests)
            assertTrue(GROUP in host.pictureRequests)
            assertEquals(listOf(conversationShortcutId(ACCOUNT, GROUP)), dynamicShortcutIds())
        }

    /**
     * A shortcut Android drops after a publication is restored by the recheck pass once the unchanged-input window
     * lapses, even when no newer chat-list change ever asks for another publication.
     */
    @Test
    fun recheckPassRestoresAShortcutAndroidDroppedWhileIdle() =
        runTest {
            host.mutationsScope = this
            shortcuts.publishShareShortcuts(listOf(chat(GROUP, pending = false)))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (dynamicShortcutIds().isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(5)
                testScheduler.runCurrent()
            }
            assertEquals("the first pass published", 1, dynamicShortcutIds().size)

            ShortcutManagerCompat.removeAllDynamicShortcuts(context)
            ShadowSystemClock.advanceBy(Duration.ofMillis(UNCHANGED_INPUT_WINDOW_MILLIS + 1_000))
            shortcuts.shareShortcutPublishJob?.join()

            assertEquals(listOf(conversationShortcutId(ACCOUNT, GROUP)), dynamicShortcutIds())
        }

    /** A pinned-label refresh queued for one account leaves its pins alone after the user switches away. */
    @Test
    fun pinnedRefreshQueuedBeforeAnAccountSwitchLeavesTheLabel() =
        runTest {
            host.mutationsScope = this
            pin("Old title")

            shortcuts.refreshPinnedShortcuts(listOf(chat(GROUP, pending = false, name = "Stale title")))
            host.activeAccountRef = OTHER_ACCOUNT
            shortcuts.pinnedShortcutRefreshJob?.join()
            assertEquals(listOf("Old title"), pinnedLabels())

            host.activeAccountRef = ACCOUNT
            shortcuts.refreshPinnedShortcuts(listOf(chat(GROUP, pending = false, name = "New title")))
            shortcuts.pinnedShortcutRefreshJob?.join()
            assertEquals(listOf("New title"), pinnedLabels())
        }

    /** A pinned-label refresh queued before the native runtime was replaced leaves its pins alone. */
    @Test
    fun pinnedRefreshQueuedBeforeARuntimeReplacementLeavesTheLabel() =
        runTest {
            host.mutationsScope = this
            pin("Old title")

            shortcuts.refreshPinnedShortcuts(listOf(chat(GROUP, pending = false, name = "Stale title")))
            host.runtimeGeneration++
            shortcuts.pinnedShortcutRefreshJob?.join()
            assertEquals(listOf("Old title"), pinnedLabels())
        }

    /**
     * A pinned-label refresh queued before another conversation's removal is dropped with its stale snapshot, while
     * the surviving pin's own credential stays valid.
     */
    @Test
    fun pinnedRefreshQueuedBeforeARemovalLeavesTheLabel() =
        runTest {
            host.mutationsScope = this
            pin("Old title")

            shortcuts.refreshPinnedShortcuts(listOf(chat(GROUP, pending = false, name = "Stale title")))
            PinnedConversationTokens.create(context).revokeGroup(ACCOUNT, OLDER_GROUP)
            shortcuts.pinnedShortcutRefreshJob?.join()
            assertEquals(listOf("Old title"), pinnedLabels())
        }

    /** A newer pinned refresh replaces a queued older one, so the older titles are never prepared or written. */
    @Test
    fun newerPinnedRefreshReplacesAQueuedOlderOne() =
        runTest {
            host.mutationsScope = this
            pin("Old title")

            shortcuts.refreshPinnedShortcuts(listOf(chat(GROUP, pending = false, name = "First")))
            val older = checkNotNull(shortcuts.pinnedShortcutRefreshJob)
            shortcuts.refreshPinnedShortcuts(listOf(chat(GROUP, pending = false, name = "Second")))
            older.join()
            shortcuts.pinnedShortcutRefreshJob?.join()

            assertFalse("First" in host.titleRequests)
            assertEquals(listOf("Second"), pinnedLabels())
        }

    /**
     * #4847: a pinned chat outside the eight Direct Share targets is relabelled by its own refresh while the
     * unchanged Direct Share set is not replaced again.
     */
    @Test
    fun pinOutsideTheShareTargetsIsRefreshedWhileDirectShareIsUnchanged() =
        runTest {
            host.mutationsScope = this
            pin("Old title")
            publishAndJoin(recentChats() + chat(GROUP, pending = false, name = "First"))
            val dynamicSetWrites = CountingShortcutManager.dynamicSetWrites

            publishAndJoin(recentChats() + chat(GROUP, pending = false, name = "Second"))

            assertEquals("Direct Share set replaced", dynamicSetWrites, CountingShortcutManager.dynamicSetWrites)
            assertEquals(listOf("Second"), pinnedLabels())
        }

    /** #4847: a pin whose presentation has not changed since this process last wrote it is not written again. */
    @Test
    fun unchangedPinIsNotRewritten() =
        runTest {
            host.mutationsScope = this
            pin("Old title")
            val chats = recentChats() + chat(GROUP, pending = false, name = "First")
            publishAndJoin(chats)
            val updates = CountingShortcutManager.updates

            publishAndJoin(chats)

            assertEquals("pin rewritten", updates, CountingShortcutManager.updates)
            assertEquals(listOf("First"), pinnedLabels())
        }

    /** Publishes Direct Share and pin presentation for [chats] and waits for both to finish. */
    private suspend fun publishAndJoin(chats: List<ChatListItem>) {
        shortcuts.publishShareShortcuts(chats)
        shortcuts.shareShortcutPublishJob?.join()
    }

    /** Eight recent chats that fill every Direct Share slot ahead of [GROUP]. */
    private fun recentChats() = (1..8).map { chat("%032x".format(it), pending = false) }

    /** Pins [GROUP] for [ACCOUNT] through the production request path, which Robolectric's launcher approves. */
    private fun pin(title: String) {
        val capability = checkNotNull(PinnedConversationTokens.create(context).issue(ACCOUNT, GROUP))
        pinnedId = capability.shortcutId
        PinnedConversationShortcuts(context).request(capability, title, null) { true }
        assertEquals(listOf(title), pinnedLabels())
    }

    /** IDs of the dynamic shortcuts Android currently holds. */
    private fun dynamicShortcutIds() = ShortcutManagerCompat.getDynamicShortcuts(context).map { it.id }

    /**
     * Long labels of the launcher's copies of the pinned conversation. Robolectric files an updated pin under its
     * dynamic shortcuts, so both inventories are read.
     */
    private fun pinnedLabels() =
        ShortcutManagerCompat
            .getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED or ShortcutManagerCompat.FLAG_MATCH_DYNAMIC)
            .filter { it.id == pinnedId }
            .map { it.longLabel.toString() }

    /** One signed-in account whose state the test moves, recording the per-chat work each publication asks for. */
    private class RecordingHost : AppLauncherShortcutHost {
        override var activeAccountRef: String? = ACCOUNT
        override var runtimeGeneration = 1
        override lateinit var mutationsScope: CoroutineScope
        override val accounts = listOf(AccountSummaryFfi(ACCOUNT, ACCOUNT_ID, true, false, false, true, false))
        override val appLockScreenVisible = false
        override val appLockEvaluationPending = false
        val pictureRequests: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val titleRequests: MutableList<String> = Collections.synchronizedList(mutableListOf())

        /** No account is mid-clear in these cases. */
        override fun isContactRefBeingCleared(accountRef: String) = false

        /** No public avatar is cached in these cases. */
        override fun profileAvatarUrl(accountIdHex: String): String? = null

        /** Records each chat whose private picture a Direct Share publication resolved; none is overridden. */
        override fun contactPictureOverride(
            account: String,
            item: ChatListItem,
        ): Pair<Boolean, Bitmap?> {
            pictureRequests += item.group.groupIdHex
            return false to null
        }

        /** Uses the group name as the title and records each title a publication prepared. */
        override fun displayTitle(
            item: ChatListItem,
            copy: GroupTitleCopy,
        ): String = item.group.name.also { titleRequests += it }

        /** Approval refreshes are outside these cases. */
        override suspend fun preloadChatListItem(
            account: String,
            groupIdHex: String,
        ): ChatListItem = error("not used by these cases")
    }

    private companion object {
        const val ACCOUNT = "alice"
        const val OTHER_ACCOUNT = "bob"
        val ACCOUNT_ID = "a".repeat(64)
        val GROUP = "ab".repeat(16)
        val OLDER_GROUP = "cd".repeat(16)
    }
}

/**
 * Robolectric's shortcut service, counting the dynamic-set replacements and in-place updates it receives. Android keeps
 * a pin pinned when the app updates it, while Robolectric files the update without the pinned flag, so this shadow
 * restores it and a second refresh still sees the pin.
 */
@Implements(ShortcutManager::class)
class CountingShortcutManager : ShadowShortcutManager() {
    /** Counts one replacement of the dynamic set, then applies it. */
    @Implementation
    override fun setDynamicShortcuts(shortcutInfoList: List<ShortcutInfo>): Boolean {
        dynamicSetWrites++
        return super.setDynamicShortcuts(shortcutInfoList)
    }

    /** Counts one in-place update, then applies it, keeping an updated pin pinned as Android does. */
    @Implementation
    override fun updateShortcuts(shortcutInfoList: List<ShortcutInfo>): Boolean {
        updates++
        val pinned = getPinnedShortcuts().map { it.id }.toSet()
        shortcutInfoList.filter { it.id in pinned }.forEach { addFlags.invoke(it, FLAG_PINNED) }
        return super.updateShortcuts(shortcutInfoList)
    }

    companion object {
        /** `ShortcutInfo.FLAG_PINNED`, hidden from the SDK stubs. */
        private const val FLAG_PINNED = 2

        /** `ShortcutInfo.addFlags`, hidden from the SDK stubs but present at runtime. */
        private val addFlags = ShortcutInfo::class.java.getMethod("addFlags", Int::class.javaPrimitiveType)

        @Volatile
        var dynamicSetWrites = 0

        @Volatile
        var updates = 0
    }
}
