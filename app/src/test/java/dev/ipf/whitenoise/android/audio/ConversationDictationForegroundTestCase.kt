package dev.ipf.whitenoise.android.audio

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationForegroundService.Companion.EXTRA_ACTION_GENERATION
import dev.ipf.whitenoise.android.audio.ConversationDictationForegroundService.Companion.EXTRA_SESSION_TOKEN
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog

/** Shared deterministic foreground seams; each case restores them after execution. */
internal abstract class ConversationDictationForegroundTestCase {
    @Before
    fun modelAndroidForegroundIdentityReplacement() {
        NotificationStreamForegroundService.foregroundPublisher = modelForegroundIdReplacement(defaultPublisher)
    }

    protected class RejectingForegroundStartContext(
        base: Context,
    ) : ContextWrapper(base) {
        /** Simulates Android rejecting a foreground-service launch before service creation. */
        override fun startForegroundService(service: Intent): ComponentName? = throw IllegalStateException("blocked")
    }

    /** Restores process-wide service seams so each Robolectric case starts isolated. */
    @After
    fun restoreResolver() {
        ConversationDictationForegroundService.hostResolver = defaultResolver
        ConversationDictationForegroundService.foregroundPromoter = defaultForegroundPromoter
        NotificationStreamForegroundService.foregroundPublisher = defaultPublisher
    }

    /** The note that a Send on the card sent nothing, or null while there is none. */
    protected fun notSentNotice(context: Context): Notification? =
        context
            .getSystemService(NotificationManager::class.java)
            .activeNotifications
            .firstOrNull { it.tag == DICTATION_NOT_SENT_NOTIFICATION_TAG }
            ?.notification

    protected fun assertCorrelatedServiceTrace() {
        val trace = ShadowLog.getLogsForTag("WNDictation").mapNotNull { DictationDiagnosticSchema.fields(it.msg) }
        assertTrue(trace.any { it["event"] == "foreground_service_on_start" && it["callback_session"] == 1L })
        assertTrue(trace.any { it["event"] == "foreground_service_promoted" && it["callback_session"] == 1L })
    }

    protected fun assertExplicitNotificationDestinations(
        service: NotificationStreamForegroundService,
        notification: Notification,
    ) {
        assertEquals(
            ComponentName(service, MainActivity::class.java),
            shadowOf(notification.contentIntent).savedIntent.component,
        )
        notificationActions.forEach { action ->
            assertEquals(
                ComponentName(service, NotificationStreamForegroundService::class.java),
                shadowOf(service.foreground.dictation.actionIntent(action, "test-token")).savedIntent.component,
            )
        }
    }

    /** Active dictation uses the microphone mark, never the message mark. */
    protected fun assertActiveDictationIcon(notification: Notification) {
        assertEquals(R.drawable.ic_stat_dictation, notification.smallIcon.resId)
        assertNotEquals(R.drawable.ic_stat_whitenoise, notification.smallIcon.resId)
    }

    /**
     * Verifies the published Android actions use the current session's service intents, and that Paste and
     * Send ask to unlock a locked device while Cancel does not.
     */
    protected fun assertNativeNotificationActions(
        service: NotificationStreamForegroundService,
        harness: DictationForegroundTestHost,
        notification: Notification,
        expectedCount: Int = 3,
    ) {
        assertNull(notification.contentView)
        assertNull(notification.bigContentView)
        assertNull(notification.headsUpContentView)
        val actions = notification.actions.orEmpty()
        val labels = listOf(R.string.cancel, R.string.paste, R.string.send)
        assertEquals(labels.take(expectedCount).map(service::getString), actions.map { it.title.toString() })
        assertEquals(
            listOf(false, true, true).take(expectedCount),
            actions.map { it.isAuthenticationRequired },
        )
        assertEquals(
            notificationActions.take(expectedCount).map { actionCommand(service, harness, it).data },
            actions.map { shadowOf(it.actionIntent).savedIntent.data },
        )
        actions.forEach { action ->
            val intent = shadowOf(action.actionIntent).savedIntent
            assertEquals(ComponentName(service, NotificationStreamForegroundService::class.java), intent.component)
            assertEquals(
                harness.conversationDictation.notificationSessionToken,
                intent.getStringExtra(EXTRA_SESSION_TOKEN),
            )
            assertEquals(
                harness.conversationDictation.notificationActionGeneration,
                intent.getLongExtra(EXTRA_ACTION_GENERATION, -1L),
            )
        }
    }

    protected fun actionCommand(
        service: NotificationStreamForegroundService,
        harness: DictationForegroundTestHost,
        action: String,
    ): Intent =
        shadowOf(
            service.foreground.dictation.actionIntent(
                action,
                requireNotNull(harness.conversationDictation.notificationSessionToken),
            ),
        ).savedIntent

    /** Installs a fresh process-owner harness into the service resolver seam. */
    protected fun installHost(): DictationForegroundTestHost =
        DictationForegroundTestHost().also { installed ->
            ConversationDictationForegroundService.hostResolver = { installed }
        }

    protected fun startIntent(
        service: Service,
        harness: DictationForegroundTestHost,
    ): Intent =
        Intent(service, service::class.java)
            .putExtra(
                ConversationDictationForegroundService.EXTRA_SESSION_TOKEN,
                requireNotNull(harness.conversationDictation.notificationSessionToken),
            )

    protected companion object {
        val notificationActions =
            listOf(
                ConversationDictationForegroundService.ACTION_CANCEL,
                ConversationDictationForegroundService.ACTION_PASTE,
                ConversationDictationForegroundService.ACTION_SEND,
            )
        val defaultResolver = ConversationDictationForegroundService.hostResolver
        val defaultForegroundPromoter = ConversationDictationForegroundService.foregroundPromoter
        val defaultPublisher = NotificationStreamForegroundService.foregroundPublisher
    }
}

/** Robolectric 4.17 omits Android's cancellation of the previous foreground ID when it changes. */
internal fun modelForegroundIdReplacement(
    publish: (NotificationStreamForegroundService, Notification, Int) -> Unit,
): (NotificationStreamForegroundService, Notification, Int) -> Unit =
    { service, notification, type ->
        val previous = shadowOf(service as Service).lastForegroundNotificationId
        publish(service, notification, type)
        val current = NotificationStreamForegroundService.foregroundNotificationId(notification)
        if (previous != 0 && previous != current) {
            service.getSystemService(NotificationManager::class.java).cancel(previous)
        }
    }
