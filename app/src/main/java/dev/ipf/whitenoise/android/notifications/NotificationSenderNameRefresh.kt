package dev.ipf.whitenoise.android.notifications

import android.app.NotificationManager
import android.content.Context
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup.dismissalTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * Owns the silent sweep that follows one account-scoped contact nickname change: it relabels that contact's existing
 * custom channel and rewrites the sender lines of the account's live cards. Each card is re-read under its normal
 * write lock, so a dismissed or replaced card is never resurrected, and no card alerts again.
 */
internal class NotificationSenderNameRefresh(
    private val context: Context,
    private val publisher: NotificationCardPublisher,
    private val cardContent: NotificationCardContent,
    private val profileOverrides: () -> ProfileNotificationOverridePreferences,
    private val profileChannels: () -> ProfileNotificationChannels,
    private val activeNotificationsProvider: (NotificationManager) -> Array<StatusBarNotification>,
) {
    /**
     * Renames [senderAccountIdHex] to [senderName] on [accountRef]'s live cards while [isRefreshCurrent] holds, and
     * returns how many cards were rewritten. Blank input, or a tray the platform refuses to list, rewrites nothing.
     */
    suspend fun refresh(
        accountRef: String,
        senderAccountIdHex: String,
        senderName: String,
        isRefreshCurrent: () -> Boolean,
    ): Int =
        withContext(Dispatchers.Default) {
            if (accountRef.isBlank() || senderAccountIdHex.isBlank() || senderName.isBlank()) return@withContext 0
            if (profileOverrides().hasChoice(accountRef, senderAccountIdHex)) {
                profileChannels().refreshExisting(
                    accountRef,
                    senderAccountIdHex,
                    senderName,
                    isRefreshCurrent,
                )
            }
            val manager = context.getSystemService(NotificationManager::class.java) ?: return@withContext 0
            val active =
                try {
                    activeNotificationsProvider(manager)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Throwable) {
                    return@withContext 0
                }
            var refreshed = 0
            active
                .filter { LocalNotificationFormatter.deterministicTagBelongsToAccount(it.tag, accountRef) }
                .forEach { snapshot ->
                    ConversationCardPostSynchronizer.withLock(
                        snapshot.tag.orEmpty(),
                        snapshot.id,
                        ConversationCardOp.REFRESH_CONTACT_NAME,
                    ) {
                        if (!isRefreshCurrent()) return@withLock
                        val live = publisher.activeNotification(manager, snapshot.tag, snapshot.id) ?: return@withLock
                        val renamed =
                            cardContent.renamedSenderNotification(
                                live.notification,
                                senderAccountIdHex,
                                senderName,
                            ) ?: return@withLock
                        if (
                            publisher.postNotificationSafely(
                                NotificationManagerCompat.from(context),
                                live.tag.orEmpty(),
                                live.id,
                                NotificationCompat
                                    .Builder(context, renamed)
                                    .addExtras(
                                        contactPictureAccountExtras(accountRef),
                                    ).build(),
                                recordedAtMs = dismissalTime(live),
                                mustBeLive = true,
                            ) == NotificationCardWriteResult.WRITTEN
                        ) {
                            refreshed += 1
                        }
                    }
                }
            refreshed
        }
}
