package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.notifications.ConversationNotificationChannels
import dev.ipf.whitenoise.android.notifications.ConversationNotificationRoutingPreferences
import dev.ipf.whitenoise.android.notifications.ConversationNotificationScope
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.NotificationChannels
import dev.ipf.whitenoise.android.notifications.OverridableConversationNotificationCategory
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.notifications.notificationPermissionGranted
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val ROUTING_STORE = "whitenoise.conversation_notification_routing"
private const val NOTIFICATION_TIMEOUT_MILLIS = 15_000L
private const val POLL_MILLIS = 50L

/** Sends one real native message and checks the first Android post after a verified channel transfer. */
internal suspend fun verifyFirstNotificationAfterChatUpgrade(
    app: WhiteNoiseAppState,
    head: String,
    send: suspend () -> Unit,
) {
    val context = app.appContext
    enableUpgradeTestNotifications(context)

    val marmot = checkNotNull(app.marmotOrNull())
    val account = checkNotNull(app.activeAccountRef)
    val update = captureUpgradeNotification(marmot, account, head, send)
    val old = UUID.randomUUID().toString().replace("-", "")
    val from = checkNotNull(conversationShortcutId(account, old))
    val to = checkNotNull(conversationShortcutId(account, head))
    val parent = ConversationNotificationChannels.primaryMessageParent(update.isDm).id
    val before = ConversationNotificationChannels.conversationChannelId(parent, from)
    val after = ConversationNotificationChannels.conversationChannelId(parent, to)
    val routingFile = "upgrade-routing-$old"
    val preferences = FailingRoutingPreferences(context.getSharedPreferences(routingFile, Context.MODE_PRIVATE))
    val background = upgradeNotificationReceiver(app, marmot, update, old, preferences)
    val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
    val card = LocalNotificationFormatter.conversationDismissalKey(account, head)
    try {
        NotificationChannels.ensureChannels(context)
        manager.createNotificationChannel(
            NotificationChannel(before, "Quiet upgrade fixture", NotificationManager.IMPORTANCE_LOW).apply {
                setConversationId(parent, from)
                setSound(null, null)
            },
        )
        background.conversationAlertPreferences.resources.remember(account, listOf(old)) { true }
        val routing = ConversationNotificationRoutingPreferences(context, preferences)
        assertTrue(
            routing.set(
                from,
                OverridableConversationNotificationCategory.REACTIONS,
                ConversationNotificationScope.CUSTOM_FOR_THIS_CHAT,
            ),
        )
        preferences.failCommits.set(true)
        background.processNotificationUpdateForTest(update)
        assertTrue("the verified transfer attempted the failed Android routing commit", preferences.failures.get() > 0)
        assertNull(
            "the first receipt must leave the successor channel uncreated",
            manager.getNotificationChannel(after),
        )
        preferences.failCommits.set(false)
        val postedChannel = awaitUpgradeNotificationChannel(manager, card.tag, card.id)
        val channel = checkNotNull(manager.getNotificationChannel(after))
        assertEquals(after, postedChannel)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertNull(channel.sound)
    } finally {
        withContext(NonCancellable) {
            preferences.failCommits.set(false)
            background.notificationScope.cancel()
            background.mutationsScope.cancel()
            manager.cancel(card.tag, card.id)
            app.removePinnedConversationShortcuts(account, head)
            app.removePinnedConversationShortcuts(account, old)
            context.deleteSharedPreferences(routingFile)
        }
    }
}

/** Grants the disposable test app permission before the real Android post is attempted. */
private fun enableUpgradeTestNotifications(context: Context) {
    if (!notificationPermissionGranted(context)) {
        InstrumentationRegistry
            .getInstrumentation()
            .uiAutomation
            .grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
    }
}

/** Waits for the first Android notification actually posted for the migrated conversation. */
private suspend fun awaitUpgradeNotificationChannel(
    manager: NotificationManager,
    tag: String?,
    id: Int,
): String =
    withTimeout(NOTIFICATION_TIMEOUT_MILLIS) {
        var channel: String? = null
        while (channel == null) {
            channel =
                manager.activeNotifications
                    .firstOrNull { it.tag == tag && it.id == id }
                    ?.notification
                    ?.channelId
            if (channel == null) delay(POLL_MILLIS)
        }
        channel
    }

/** Uses MDK's typed receipt for a genuinely unread message, with no background listener posting it first. */
private suspend fun captureUpgradeNotification(
    marmot: MarmotInterface,
    account: String,
    head: String,
    send: suspend () -> Unit,
): NotificationUpdateFfi {
    val subscription = subscribeToNotifications(marmot)
    try {
        send()
        return withTimeout(NOTIFICATION_TIMEOUT_MILLIS) {
            while (true) {
                val update = checkNotNull(subscription.next())
                val incoming = update.accountRef == account && update.groupIdHex == head
                if (incoming && update.trigger == NotificationTriggerFfi.NEW_MESSAGE && !update.isFromSelf) {
                    return@withTimeout update
                }
            }
            error("unreachable")
        }
    } finally {
        subscription.close()
    }
}

/** Replaces only the authenticated predecessor lookup, which the release bindings cannot create by forcing ReInit. */
private fun upgradeNotificationReceiver(
    app: WhiteNoiseAppState,
    marmot: MarmotInterface,
    update: NotificationUpdateFfi,
    old: String,
    routingPreferences: SharedPreferences,
): WhiteNoiseAppState {
    val account = update.accountRef
    val runtime =
        object : MarmotInterface by marmot {
            /** Stitches this fixture predecessor to the authenticated live conversation. */
            override suspend fun presentedChatListRow(
                accountRef: String,
                groupIdHex: String,
            ): PresentedChatRowFfi? =
                marmot.presentedChatListRow(
                    accountRef,
                    if (accountRef == account && groupIdHex == old) update.groupIdHex else groupIdHex,
                )
        }
    val context =
        object : ContextWrapper(app.appContext) {
            override fun getApplicationContext(): Context = this

            /** Restricts failure injection to the fixture's routing file. */
            override fun getSharedPreferences(
                name: String,
                mode: Int,
            ): SharedPreferences {
                if (name == ROUTING_STORE) return routingPreferences
                return super.getSharedPreferences(name, mode)
            }
        }
    return WhiteNoiseAppState(
        context = context,
        draftStore = app.draftStore,
        accountIdHexResolver = { label -> app.accounts.singleOrNull { it.label == label }?.accountIdHex },
        accounts = app.accounts,
        activeAccountRef = account,
        initialMarmotRuntime = AppMarmotRuntime("notification-upgrade-device-fixture", runtime),
    )
}

/** Fails only routing commits while the first receipt is processing, leaving the rest of Android real. */
private class FailingRoutingPreferences(
    private val preferences: SharedPreferences,
) : SharedPreferences by preferences {
    val failCommits = AtomicBoolean()
    val failures = AtomicInteger()

    override fun edit(): SharedPreferences.Editor {
        val editor = preferences.edit()
        return object : SharedPreferences.Editor by editor {
            override fun putStringSet(
                key: String?,
                values: MutableSet<String>?,
            ): SharedPreferences.Editor = apply { editor.putStringSet(key, values) }

            override fun commit(): Boolean =
                if (failCommits.get()) {
                    failures.incrementAndGet()
                    false
                } else {
                    editor.commit()
                }
        }
    }
}
