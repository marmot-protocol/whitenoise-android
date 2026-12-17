package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.NotificationTrafficClassFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows

internal const val DEFAULT_NOTIFICATION_SENDER_ID = NotificationFixtureDefaults.SENDER_ACCOUNT_ID_HEX

/** Shared presenter fixture for the conversation-card integration tests. */
abstract class LocalNotificationPresenterConversationHarness {
    internal val context: Context
        get() = RuntimeEnvironment.getApplication()

    internal val manager: NotificationManager
        get() = context.getSystemService(NotificationManager::class.java)

    internal var publishedShortcut: ShortcutInfoCompat? = null
    internal var publishedShortcutCount = 0
    internal lateinit var presenter: LocalNotificationPresenter

    @Before
    open fun setUp() {
        ConversationCardPostedRegistry.resetForTests()
        manager.cancelAll()
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
        setVibrationPattern(ConversationVibrationPattern.SYSTEM_DEFAULT)
        publishedShortcut = null
        publishedShortcutCount = 0
        presenter =
            LocalNotificationPresenter(
                context = context,
                groupReconciliation = {},
                shortcutPublisher = { shortcut ->
                    publishedShortcut = shortcut
                    publishedShortcutCount += 1
                    ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)
                },
            )
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        presenter.ensureChannels()
    }

    @After
    open fun tearDown() {
        ConversationCardPostSynchronizer.testHook = null
        manager.cancelAll()
    }

    /** Builds a presenter whose poster, clock and enrichment launcher are the probe's. */
    internal fun probedPresenter(probe: PostProbe): LocalNotificationPresenter =
        LocalNotificationPresenter(
            context = context,
            groupReconciliation = {},
            shortcutPublisher = {},
            nowMillis = probe.nowMillis,
            notificationPoster = probe.notificationPoster,
            enrichmentLauncher = probe.enrichmentLauncher,
        )

    /** Builds an unpaced presenter with a private contact-avatar override and captured shortcut output. */
    internal fun avatarOverridePresenter(override: (String, String) -> Pair<Boolean, Bitmap?>) =
        LocalNotificationPresenter(
            context = context,
            postPacer = unpacedPostPacer(),
            groupReconciliation = {},
            contactAvatarOverride = override,
            shortcutPublisher = { publishedShortcut = it },
        )

    /** Builds an unpaced presenter that records every post and controls cached/resolved avatar enrichment. */
    internal fun recordingPresenter(
        onPost: (String, Int, Notification) -> Unit,
        cachedAvatar: (String?) -> Bitmap? = { null },
        resolveAvatar: suspend (String?) -> Bitmap? = { null },
        launchEnrichment: (suspend () -> Unit) -> Unit = {},
    ): LocalNotificationPresenter =
        LocalNotificationPresenter(
            context = context,
            postPacer = unpacedPostPacer(),
            groupReconciliation = {},
            shortcutPublisher = { shortcut ->
                publishedShortcut = shortcut
                publishedShortcutCount += 1
            },
            notificationPoster = { notificationManager, tag, id, notification ->
                onPost(tag, id, notification)
                notificationManager.notify(tag, id, notification)
            },
            cachedAvatarBitmap = cachedAvatar,
            avatarBitmapResolver = resolveAvatar,
            enrichmentLauncher = launchEnrichment,
        )

    /** Builds a presenter with a custom platform poster and disabled group reconciliation. */
    internal fun presenterWithPoster(poster: (NotificationManagerCompat, String, Int, Notification) -> Unit) =
        LocalNotificationPresenter(
            context = context,
            groupReconciliation = {},
            notificationPoster = poster,
        )

    internal fun activeNotification(): Notification = manager.activeNotifications.single().notification

    internal fun solidBitmap(
        color: Int,
        sizePx: Int = 32,
    ): Bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    internal fun setVibrationPattern(
        pattern: ConversationVibrationPattern,
        accountRef: String = NotificationFixtureDefaults.ACCOUNT_REF,
        groupIdHex: String = NotificationFixtureDefaults.GROUP_ID_HEX,
    ) {
        ConversationVibrationPreferences(context).setPattern(accountRef, groupIdHex, pattern)
    }

    internal fun groupConversationChannelId(
        shortcutId: String,
        pattern: ConversationVibrationPattern = ConversationVibrationPattern.SYSTEM_DEFAULT,
    ): String =
        ConversationNotificationChannels.conversationChannelId(
            NotificationChannelSpec.GROUP_MESSAGES.id,
            shortcutId,
            pattern,
        )

    /** The lock-screen version carries only the app name and the hidden-content line, never the message. */
    internal fun assertGenericPublicVersion(
        notification: Notification,
        privateBody: String,
    ) {
        val public = checkNotNull(notification.publicVersion)
        assertEquals(Notification.VISIBILITY_PUBLIC, public.visibility)
        assertEquals(context.getString(R.string.app_name), public.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals(
            context.getString(R.string.notification_hidden_content),
            public.extras.getCharSequence(Notification.EXTRA_TEXT),
        )
        assertNull(public.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
        assertFalse(public.extras.keySet().any { public.extras.getCharSequence(it)?.contains(privateBody) == true })
    }

    /**
     * A hidden or redacted long message is a generic conversation card with no text block and no body. Hidden
     * previews keep an opaque conversation shortcut, while app lock carries no shortcut at all.
     */
    internal fun assertGenericConversation(
        notification: Notification,
        privateBody: String,
        expectsShortcut: Boolean,
    ) {
        assertNull(notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
        assertEquals(
            listOf(context.getString(R.string.notification_hidden_content)),
            notification.messagingTexts(),
        )
        val extras = notification.extras
        assertEquals(context.getString(R.string.app_name), extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals(
            context.getString(R.string.notification_hidden_content),
            extras.getCharSequence(Notification.EXTRA_TEXT),
        )
        if (expectsShortcut) {
            assertTrue(isConversationShortcutId(checkNotNull(notification.shortcutId)))
        } else {
            assertNull(notification.shortcutId)
        }
        assertFalse(extras.keySet().any { extras.getCharSequence(it)?.contains(privateBody) == true })
        assertGenericPublicVersion(notification, privateBody)
    }

    /** Builds a MessagingStyle card carrying [lines], an optional sender key, and an optional message id extra. */
    internal fun carriedMessagingNotification(
        vararg lines: Pair<String, Long>,
        messageIdHex: String? = null,
        senderKey: String? = null,
    ): Notification {
        val style = NotificationCompat.MessagingStyle(Person.Builder().setName("Me").build())
        val alice =
            Person
                .Builder()
                .setName("Alice")
                .apply { senderKey?.let(::setKey) }
                .build()
        lines.forEach { (text, timestampMs) -> style.addMessage(text, timestampMs, alice) }
        return NotificationCompat
            .Builder(context, NotificationChannelSpec.GROUP_MESSAGES.id)
            .setSmallIcon(R.drawable.ic_stat_whitenoise)
            .setStyle(style)
            .apply {
                messageIdHex?.let {
                    addExtras(
                        Bundle().apply {
                            putString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX, it)
                        },
                    )
                }
            }.build()
    }

    /** Posts a carried conversation card for the default account/group and returns its dismissal key. */
    internal fun seedCarriedCard(
        vararg lines: Pair<String, Long>,
        messageIdHex: String? = null,
        senderKey: String? = null,
    ): NotificationDismissalKey {
        val conversation =
            LocalNotificationFormatter.conversationDismissalKey(
                NotificationFixtureDefaults.ACCOUNT_REF,
                NotificationFixtureDefaults.GROUP_ID_HEX,
            )
        manager.notify(
            conversation.tag,
            conversation.id,
            carriedMessagingNotification(*lines, messageIdHex = messageIdHex, senderKey = senderKey),
        )
        return conversation
    }

    internal fun chatListItem(
        groupId: String,
        name: String,
    ): ChatListItem =
        ChatListItem(
            group =
                AppGroupRecordFfi(
                    selfMembership = SelfMembershipFfi.MEMBER,
                    groupIdHex = groupId,
                    protocolProfile = dev.ipf.marmotkit.AppProtocolProfileFfi.LEGACY,
                    profilePresent = false,
                    endpoint = "endpoint-$groupId",
                    name = name,
                    description = "",
                    admins = emptyList(),
                    relays = emptyList(),
                    nostrGroupIdHex = "nostr-$groupId",
                    avatarUrl = null,
                    avatarDim = null,
                    avatarThumbhash = null,
                    imageHashHex = null,
                    encryptedMedia = encryptedMedia(),
                    archived = false,
                    pendingConfirmation = false,
                    unrecoverable = false,
                    welcomerAccountIdHex = null,
                    viaWelcomeMessageIdHex = null,
                    disappearingMessageSecs = 0uL,
                    leaveRequestPending = false,
                    leaveRequestedAtMs = null,
                    leaveBlocked = false,
                    disbanding = false,
                    disbanded = false,
                    reinitialized = false,
                    successorGroupIdHex = null,
                    successorStatus = null,
                    disbandRequest = null,
                ),
            latest = null,
            otherMemberAccount = null,
            memberCount = 1,
            memberSnapshot = null,
        )

    internal fun encryptedMedia() =
        AppGroupEncryptedMediaComponentFfi(
            componentId = 0x8008u,
            component = "marmot.group.encrypted-media.v1",
            required = true,
            version = dev.ipf.marmotkit.EncryptedMediaVersionFfi.V1,
            mediaFormat = "encrypted-media-v1",
            allowedLocatorKinds = listOf("blossom-v1"),
            defaultBlobEndpoints =
                listOf(
                    AppBlobEndpointFfi(
                        locatorKind = "blossom-v1",
                        baseUrl = "https://blossom.primal.net",
                    ),
                ),
        )

    /** Builds the shared group message update, keeping the keys these scenarios have always used. */
    internal fun update(
        isMention: Boolean,
        timestampMs: Long = 1234,
        messageIdHex: String = "message",
        reactionEmoji: String? = null,
        trafficClass: NotificationTrafficClassFfi = NotificationTrafficClassFfi.STANDARD,
        accountRef: String = "account-a",
        trigger: NotificationTriggerFfi = NotificationTriggerFfi.NEW_MESSAGE,
    ) = notificationUpdate(
        trigger = trigger,
        trafficClass = trafficClass,
        accountRef = accountRef,
        isMention = isMention,
        messageIdHex = messageIdHex,
        notificationKey = "key",
        conversationKey = "conversation",
        reactionEmoji = reactionEmoji,
        timestampMs = timestampMs,
    )
}

internal fun Notification.messagingStyle(): NotificationCompat.MessagingStyle =
    checkNotNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(this))

internal fun Notification.messagingTexts() = messagingStyle().messages.map { it.text?.toString().orEmpty() }
