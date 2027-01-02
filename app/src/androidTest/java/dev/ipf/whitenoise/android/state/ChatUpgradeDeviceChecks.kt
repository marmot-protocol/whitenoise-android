package dev.ipf.whitenoise.android.state

import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.audio.VoiceDraftRecovery
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.notifications.ConversationNotificationChannels
import dev.ipf.whitenoise.android.notifications.NotificationChannels
import dev.ipf.whitenoise.android.notifications.PinnedConversationNavigation
import dev.ipf.whitenoise.android.notifications.PinnedConversationTokens
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The release bindings do not let the host force ReInit. Supply only the verified old-id read.
 * Both the joined destination and the on-device stores are real, including Keystore and Android channels.
 */
internal suspend fun verifyChatUpgradeOnDevice(
    app: WhiteNoiseAppState,
    joined: AppGroupRecordFfi,
) {
    val account = checkNotNull(app.activeAccountRef)
    val old = UUID.randomUUID().toString().replace("-", "")
    val head = joined.groupIdHex
    val folders = app.chatFolderPreferences
    val folder = checkNotNull(folders.createFolder(account, "Upgrade fixture")).id
    val voice = app.voiceDraftEvictions.draftStore
    val key = VoiceNoteKey(account, old)
    val destination = VoiceNoteKey(account, head)
    val tokens = PinnedConversationTokens.create(app.appContext)
    val pin = checkNotNull(tokens.issue(account, old))
    val owner = checkNotNull(app.settingOwner(account))
    try {
        val audio = seedVoiceDraft(voice, key)
        folders.setChatInFolder(account, folder, old, true)
        app.saveSetting(TTS_AUTO_READ_SETTING, SettingScope.Chat(owner, old), true).getOrThrow()
        app.chatMutePreferences.setMode(account, old, ChatNotifyMode.MENTIONS_ONLY)
        seedChannel(app, account, old)
        resolveReplacement(app, account, old, joined)
        assertEquals(setOf(head), ChatFolderPreferences(app.appContext).membershipFor(account, folder))
        assertEquals(true, app.scopedSettings.explicit(TTS_AUTO_READ_SETTING, SettingScope.Chat(owner, head)))
        assertEquals(ChatNotifyMode.MENTIONS_ONLY, app.chatMutePreferences.mode(account, head))
        val restored = VoiceDraftStore(app.appContext.noBackupFilesDir.resolve("voice-drafts"))
        assertEquals(VoiceDraftRecovery.None, restored.recover(key))
        val draft = (restored.recover(destination) as VoiceDraftRecovery.Ready).draft
        assertArrayEquals(audio, VoiceDraftStore.readAudioBytes(draft.file))
        verifyChannel(app, account, head)
        val intent = PinnedConversationNavigation.intent(app.appContext, pin)
        val tap = PinnedConversationNavigation.target(app.appContext, intent, account, false)
        assertEquals(old, tap?.groupIdHex)
        assertTrue(tokens.isValid(pin))
    } finally {
        withContext(NonCancellable) {
            folders.deleteFolder(account, folder)
            app.saveSetting(TTS_AUTO_READ_SETTING, SettingScope.Chat(owner, old), null)
            app.saveSetting(TTS_AUTO_READ_SETTING, SettingScope.Chat(owner, head), null)
            app.chatMutePreferences.setMode(account, old, ChatNotifyMode.ALL)
            app.chatMutePreferences.setMode(account, head, ChatNotifyMode.ALL)
            voice.purge(key)
            voice.purge(destination)
            app.removePinnedConversationShortcuts(account, head)
            app.removePinnedConversationShortcuts(account, old)
        }
    }
    assertFalse(tokens.isValid(pin))
}

/** Prove a single authenticated push retries a failed Android channel transfer with no bound chat list. */
internal suspend fun verifyBackgroundChannelUpgrade(
    app: WhiteNoiseAppState,
    head: String,
) {
    val account = checkNotNull(app.activeAccountRef)
    val old = UUID.randomUUID().toString().replace("-", "")
    val firstTransfer = AtomicBoolean(true)
    val failChannelLookup = AtomicBoolean()
    val failedChannelLookups = AtomicInteger()
    val context =
        object : ContextWrapper(app.appContext) {
            override fun getApplicationContext(): Context = this

            /** Let the first transfer fail at the platform boundary before using the real Android service again. */
            override fun getSystemService(name: String): Any? {
                if (name == Context.NOTIFICATION_SERVICE && failChannelLookup.get()) {
                    failedChannelLookups.incrementAndGet()
                    return null
                }
                return super.getSystemService(name)
            }
        }
    val background =
        WhiteNoiseAppState(
            context = context,
            draftStore = app.draftStore,
            accountIdHexResolver = { label -> app.accounts.singleOrNull { it.label == label }?.accountIdHex },
            accounts = app.accounts,
            activeAccountRef = account,
        )
    try {
        seedChannel(app, account, old)
        try {
            background.prepareChatPreferences(account, head) { owner, id ->
                head.takeIf { owner == account && id == old }?.also {
                    failChannelLookup.set(firstTransfer.getAndSet(false))
                }
            }
            assertTrue("the first channel transfer must fail", failedChannelLookups.get() > 0)
        } finally {
            failChannelLookup.set(false)
        }
        withTimeout(10_000L) {
            val resources = background.conversationAlertPreferences.resources
            while (old in resources.pending(account)) delay(50L)
        }
        verifyChannel(app, account, head)
    } finally {
        withContext(NonCancellable) {
            app.removePinnedConversationShortcuts(account, head)
            app.removePinnedConversationShortcuts(account, old)
        }
    }
}

/** Replay the same authenticated answer, as a second full snapshot or a late notification would. */
private suspend fun resolveReplacement(
    app: WhiteNoiseAppState,
    owner: String,
    old: String,
    joined: AppGroupRecordFfi,
) = withContext(Dispatchers.Main) {
    val chats = ChatsController(app, owner) { _, _ -> emptyList() }
    try {
        repeat(2) {
            val result =
                chats.readChatUpgrade(old) { label, requested ->
                    assertEquals(owner, label)
                    assertEquals(old, requested)
                    joined
                }
            assertEquals(joined.groupIdHex, result?.groupIdHex)
        }
    } finally {
        chats.onCleared()
    }
}

/** Use a real AAC fixture and compare its post-scrub bytes across the authenticated directory change. */
private fun seedVoiceDraft(
    store: VoiceDraftStore,
    key: VoiceNoteKey,
): ByteArray {
    val file = File(store.recordingDirectory(key), "voice-fixture.m4a")
    val assets = InstrumentationRegistry.getInstrumentation().context.assets
    assets.open("native-av-corpus/tone-aac.m4a").use { file.writeBytes(it.readBytes()) }
    val draft = checkNotNull(store.commit(key, file, 1000L, null))
    return checkNotNull(VoiceDraftStore.readAudioBytes(draft.file))
}

/** Materialize a platform channel using the same owner and parent as a real notification. */
private fun seedChannel(
    app: WhiteNoiseAppState,
    account: String,
    id: String,
) {
    NotificationChannels.ensureChannels(app.appContext)
    val shortcut = checkNotNull(conversationShortcutId(account, id))
    val parent = ConversationNotificationChannels.primaryMessageParent(true).id
    val channels = ConversationNotificationChannels
    checkNotNull(
        channels.ensureConversationChannel(app.appContext, parent, shortcut, accountRef = account, groupIdHex = id),
    )
}

/** Read back the new child from the system service rather than an in-memory route. */
private fun verifyChannel(
    app: WhiteNoiseAppState,
    account: String,
    id: String,
) {
    val shortcut = checkNotNull(conversationShortcutId(account, id))
    val parent = ConversationNotificationChannels.primaryMessageParent(true).id
    val channelId = ConversationNotificationChannels.conversationChannelId(parent, shortcut)
    val manager = checkNotNull(app.appContext.getSystemService(NotificationManager::class.java))
    assertEquals(shortcut, manager.getNotificationChannel(channelId)?.conversationId)
}
