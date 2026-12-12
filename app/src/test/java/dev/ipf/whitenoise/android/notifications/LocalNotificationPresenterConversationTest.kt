package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.graphics.Bitmap
import android.graphics.Color
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.graphics.drawable.toBitmap
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.share.ShareShortcutPublisher
import dev.ipf.whitenoise.android.share.ShareShortcutTarget
import dev.ipf.whitenoise.android.share.buildShareShortcut
import dev.ipf.whitenoise.android.ui.RecentEmojiPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
/** Shortcuts, avatars and channel routing for conversation cards. */
@Suppress("LargeClass") // Conversation-channel integration scenarios share one expensive presenter fixture.
class LocalNotificationPresenterConversationTest : LocalNotificationPresenterConversationHarness() {
    /** Ordinary public publication records its contact before a first private Save refreshes an old cached entry. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstPrivatePictureRefreshesAnOrdinaryPublishedShortcut() =
        runBlocking {
            presenter = avatarOverridePresenter { _, _ -> false to null }
            presenter.show(update(false).copy(isDm = true), previewTextOverride = "Original", shortNpub = { "Maya" })
            val posted = checkNotNull(manager.activeNotifications.firstOrNull()).notification
            assertEquals(
                conversationShortcutAccountScope("account-a"),
                posted.extras.getString("dev.ipf.whitenoise.android.notify.contact_picture_account_scope"),
            )
            assertFalse(posted.extras.containsKey("dev.ipf.whitenoise.android.notify.contact_picture_account"))
            var cached = checkNotNull(publishedShortcut)
            val platform =
                object : ContactPictureShortcutPlatform(context) {
                    /** Serves the cached conversation shortcut. */
                    override fun read() = listOf(cached)

                    /** Stores the single rewritten shortcut. */
                    override fun update(shortcuts: List<ShortcutInfoCompat>) {
                        cached = shortcuts.single()
                    }
                }
            val red = solidBitmap(Color.RED)
            refreshContactPictureShortcuts(
                context,
                "account-a",
                DEFAULT_NOTIFICATION_SENDER_ID,
                { red },
                { true },
                platform,
            )
            assertEquals(Color.RED, checkNotNull(cached.icon?.loadDrawable(context)).toBitmap().getPixel(0, 0))
        }

    /** The final card/shortcut write uses current private pixels, and a silent clear replaces captured history. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun privateContactPixelsWinAndClearSilentlyRefreshesExistingCards() =
        runBlocking {
            var pixels: Bitmap? = solidBitmap(Color.RED)
            val public = solidBitmap(Color.BLUE)
            presenter =
                avatarOverridePresenter { account, contact ->
                    assertEquals(conversationShortcutAccountScope("account-a"), account)
                    assertEquals(DEFAULT_NOTIFICATION_SENDER_ID, contact)
                    true to pixels
                }
            presenter.show(
                update(false).copy(isDm = true),
                previewTextOverride = "First",
                senderAvatarBitmap = public,
                conversationAvatarBitmap = public,
                shortNpub = { "Maya" },
            )
            presenter.show(
                update(false, timestampMs = 2345, messageIdHex = "second").copy(isDm = true),
                previewTextOverride = "Second",
                senderAvatarBitmap = public,
                conversationAvatarBitmap = public,
                shortNpub = { "Maya" },
            )

            /** Reads the top-left pixel of the sender Person icon on the live card. */
            fun senderPixels(): Int {
                val card =
                    manager.activeNotifications
                        .single { (it.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0 }
                        .notification
                return checkNotNull(
                    card
                        .messagingStyle()
                        .messages
                        .last()
                        .person
                        ?.icon
                        ?.loadDrawable(context),
                ).toBitmap().getPixel(0, 0)
            }
            assertEquals(Color.RED, senderPixels())
            assertEquals(
                Color.RED,
                checkNotNull(publishedShortcut?.icon?.loadDrawable(context)).toBitmap().getPixel(0, 0),
            )
            pixels = public
            presenter.refreshContactSenderName("account-a", DEFAULT_NOTIFICATION_SENDER_ID, "Maya")
            assertEquals(Color.BLUE, senderPixels())
        }

    /** A private member picture never replaces the group's own shortcut image. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun privateContactDoesNotReplaceTheGroupShortcutImage() =
        runBlocking {
            val private = solidBitmap(Color.RED)
            val group = solidBitmap(Color.GREEN)
            presenter = avatarOverridePresenter { _, _ -> true to private }
            presenter.show(
                update(false),
                previewTextOverride = "Group message",
                conversationAvatarBitmap = group,
                shortNpub = { "Maya" },
            )
            val icon = checkNotNull(publishedShortcut?.icon?.loadDrawable(context)).toBitmap()
            assertEquals(Color.GREEN, icon.getPixel(0, 0))
        }

    @Test
    fun conversationShortcutRepublishPreservesDirectShareCategory() {
        val shareShortcut = buildShareShortcut(context, ShareShortcutTarget("account-a", "group-a", "General"))!!
        ShortcutManagerCompat.pushDynamicShortcut(context, shareShortcut)
        showCard(directShareEligible = true)
        assertFalse(checkNotNull(publishedShortcut).categories?.contains(CONVERSATION_SHARE_TARGET_CATEGORY) == true)
        assertTrue(
            ShortcutManagerCompat
                .getDynamicShortcuts(context)
                .any { it.id == shareShortcut.id && CONVERSATION_SHARE_TARGET_CATEGORY in it.categories.orEmpty() },
        )
    }

    @Test
    fun backgroundAccountShortcutOmitsDirectShareCategory() {
        showCard(directShareEligible = false)
        val shortcut = checkNotNull(publishedShortcut)
        assertTrue(conversationShortcutIsRich(shortcut))
        assertFalse(shortcut.categories?.contains(CONVERSATION_SHARE_TARGET_CATEGORY) == true)
        assertEquals(
            conversationShortcutAccountScope("account-a"),
            shortcut.extras?.getString(CONVERSATION_SHORTCUT_ACCOUNT_SCOPE_EXTRA),
        )
    }

    @Test
    fun becomingActiveRepublishesShortcutWithDirectShareCategory() {
        showCard(directShareEligible = false)
        showCard(directShareEligible = true)

        assertEquals(2, publishedShortcutCount)
        assertFalse(
            checkNotNull(publishedShortcut).categories?.contains(CONVERSATION_SHARE_TARGET_CATEGORY) == true,
        )
    }

    @Test
    fun redactedPublicVersionCarriesGenericBodyText() {
        showCard(directShareEligible = false)

        // The public variant replaces the card when the OS hides sensitive
        // content. Without a body line it renders as an icon+header shell
        // that reads as a broken notification. The private card's
        // collapsed text is already guaranteed by MessagingStyle extras.
        val publicVersion = checkNotNull(activeNotification().publicVersion)
        assertEquals(
            context.getString(R.string.notification_hidden_content),
            publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
        )
    }

    @Test
    fun clearingAccountShortcutsInvalidatesSnapshotForIdenticalRepublish() {
        showCard(directShareEligible = true)
        presenter.hideConversationShortcutsFromDirectShare()
        showCard(directShareEligible = true)

        assertEquals(2, publishedShortcutCount)
    }

    @Test
    fun shareShortcutPublisherPreservesRichNotificationShortcut() {
        showCard(directShareEligible = true)
        val rich = checkNotNull(publishedShortcut)
        var synced = emptyList<ShortcutInfoCompat>()
        val publisher =
            ShareShortcutPublisher(
                context = context,
                maxShortcutCount = { 4 },
                setDynamicShortcuts = { shortcuts -> true.also { synced = shortcuts } },
                existingShortcuts = { listOf(rich) },
                dynamicShortcuts = { listOf(rich) },
                cardShortcutIds = { setOf(rich.id) },
            )
        publisher.publish("account-a", listOf(chatListItem("group-a", "General"))) { it.group.name }
        val shareTarget = synced.single { it.id == directShareConversationShortcutId("account-a", "group-a") }
        val retainedRich = synced.single { it.id == rich.id }
        assertNotSame(rich, retainedRich)
        assertEquals(0, shareTarget.rank)
        assertTrue(CONVERSATION_SHARE_TARGET_CATEGORY in shareTarget.categories.orEmpty())
        assertEquals(rich.locusId, retainedRich.locusId)
        assertEquals(rich.intent, retainedRich.intent)
        assertTrue(conversationShortcutIsRich(retainedRich))
        assertFalse(CONVERSATION_SHARE_TARGET_CATEGORY in retainedRich.categories.orEmpty())
    }

    @Test
    fun groupMessagePostsOnTheGroupConversationChannelWithTheConversationShortcut() {
        assertTrue(showCard())
        val shortcutId = conversationShortcutId("account-a", "group-a")
        val notification = activeNotification()
        assertEquals(groupConversationChannelId(shortcutId!!), notification.channelId)
        assertEquals(shortcutId, notification.shortcutId)
        val shortcut = checkNotNull(publishedShortcut)
        assertEquals(shortcutId, shortcut.id)
        assertNotNull(shortcut.icon)
        assertEquals(IconCompat.TYPE_BITMAP, shortcut.icon!!.type)
        assertEquals(
            "message",
            notification.extras.getString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX),
        )
    }

    /** Preserves the initial card's grouping while suppressing repeat alerts during cold-avatar enrichment. */
    @Test
    @Config(sdk = [30, 36])
    fun coldAvatarsPostUsefulCardBeforeSilentSameKeyEnrichment() {
        assertColdAvatarEnrichment(isMention = false)
    }

    /** A mention card keeps its channel and does not alert again when avatar enrichment replaces it. */
    @Test
    @Config(sdk = [30, 36])
    fun coldMentionAvatarEnrichmentReusesCardWithoutSecondAlert() {
        assertColdAvatarEnrichment(isMention = true)
    }

    /** Verifies the first post and the silent same-key replacement for each message class. */
    private fun assertColdAvatarEnrichment(isMention: Boolean) {
        val posts = mutableListOf<Triple<String, Int, Notification>>()
        var pendingEnrichment: (suspend () -> Unit)? = null
        var shortcutWasPublishedBeforeFirstPost = false
        val resolvedAvatar = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val twoStagePresenter =
            recordingPresenter(
                onPost = { tag, id, notification ->
                    if (posts.isEmpty()) shortcutWasPublishedBeforeFirstPost = publishedShortcut != null
                    posts += Triple(tag, id, notification)
                },
                resolveAvatar = { resolvedAvatar },
                launchEnrichment = { pendingEnrichment = it },
            )

        assertTrue(
            runBlocking {
                twoStagePresenter.show(
                    update(isMention = isMention),
                    previewTextOverride = "hi",
                    conversationAvatarUrl = "https://example.com/group.png",
                    senderAvatarUrl = "https://example.com/alice.png",
                    shortNpub = { "npub1test" },
                )
            },
        )

        assertUsefulInitialPost(posts)
        // #3311: the identity shortcut, here the monogram, exists before the first post so its card is a conversation.
        assertTrue(shortcutWasPublishedBeforeFirstPost)
        assertEquals(1, publishedShortcutCount)

        runBlocking { checkNotNull(pendingEnrichment).invoke() }

        assertEquals(2, posts.size)
        assertEquals(posts[0].first, posts[1].first)
        assertEquals(posts[0].second, posts[1].second)
        assertEquals(posts[0].third.channelId, posts[1].third.channelId)
        assertEquals(posts[0].third.group, posts[1].third.group)
        assertEquals(posts[0].third.groupAlertBehavior, posts[1].third.groupAlertBehavior)
        assertTrue(posts[1].third.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(0, posts[1].third.defaults)
        assertNull(posts[1].third.sound)
        assertNotNull(publishedShortcut)
        assertEquals("the late picture republishes the shortcut once", 2, publishedShortcutCount)
        val messages = posts[1].third.messagingStyle().messages
        assertEquals(listOf("hi"), messages.map { it.text.toString() })
        assertNotNull(messages.single().person?.icon)
    }

    private fun assertUsefulInitialPost(posts: List<Triple<String, Int, Notification>>) {
        assertEquals(1, posts.size)
        val notification = posts.single().third
        assertEquals("hi", notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals(0, notification.flags and Notification.FLAG_ONLY_ALERT_ONCE)
        assertNotNull(
            notification
                .messagingStyle()
                .messages
                .single()
                .person
                ?.icon,
        )
    }

    /**
     * Publishes the cached group image in the identity shortcut before the first payload, which carries no second
     * copy of it (#4719), in one alerting post and no hidden second write (#2531, #3311).
     */
    @Test
    fun cachedAvatarsKeepTheAlertToOnePost() {
        val posts = mutableListOf<Notification>()
        val cachedAvatar = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val cachedPresenter =
            recordingPresenter(
                onPost = { _, _, notification ->
                    assertNull("The group card leaves its image to the shortcut", notification.getLargeIcon())
                    assertEquals(
                        "The identity shortcut must exist before the first post",
                        IconCompat.TYPE_BITMAP,
                        publishedShortcut?.icon?.type,
                    )
                    posts += notification
                },
                cachedAvatar = { cachedAvatar },
                resolveAvatar = { error("cached avatars must not be fetched") },
                launchEnrichment = { error("cached avatars must not launch detached work") },
            )

        assertTrue(
            runBlocking {
                cachedPresenter.show(
                    update(isMention = false),
                    conversationAvatarUrl = "https://example.com/group.png",
                    senderAvatarUrl = "https://example.com/alice.png",
                    shortNpub = { "npub1test" },
                )
            },
        )

        assertEquals(1, posts.size)
        assertEquals("an unchanged snapshot is not published again after the post", 1, publishedShortcutCount)
        assertNotNull(
            posts
                .single()
                .messagingStyle()
                .messages
                .single()
                .person
                ?.icon,
        )
    }

    /** Bitmap-only changes invalidate shortcut metadata while identical cached pixels reuse it. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun carriedAvatarChangeRepublishesShortcutButUnchangedImageDoesNot() {
        val first = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val second = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        runBlocking {
            for (bitmap in listOf(first, first, second)) {
                presenter.show(
                    update(isMention = false),
                    conversationAvatarBitmap = bitmap,
                    senderAvatarBitmap = bitmap,
                    shortNpub = { "npub1test" },
                )
            }
        }
        assertEquals("New carried pixels must invalidate shortcut deduplication", 2, publishedShortcutCount)
    }

    /** Carries proven avatar bitmaps across cache eviction with one write callback. */
    @Test
    fun carriedReadyAvatarsSurviveCacheEvictionWithoutAHiddenSecondWrite() {
        val posts = mutableListOf<Notification>()
        var successfulWriteCallbacks = 0
        val readyAvatar = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val presenterWithCarriedAvatars =
            recordingPresenter(
                onPost = { _, _, notification -> posts += notification },
                resolveAvatar = { error("a carried bitmap must not be re-fetched") },
                launchEnrichment = { error("a carried bitmap must not launch detached work") },
            )

        assertTrue(
            runBlocking {
                presenterWithCarriedAvatars.show(
                    update(isMention = false),
                    conversationAvatarUrl = "https://example.com/group.png",
                    conversationAvatarBitmap = readyAvatar,
                    senderAvatarUrl = "https://example.com/alice.png",
                    senderAvatarBitmap = readyAvatar,
                    silentUpdate = true,
                    replaceCurrentMessage = true,
                    onNotificationWritten = { successfulWriteCallbacks += 1 },
                    shortNpub = { "npub1test" },
                )
            },
        )

        assertEquals(1, posts.size)
        assertEquals(1, successfulWriteCallbacks)
        assertNotNull(publishedShortcut)
        assertNotNull(
            posts
                .single()
                .messagingStyle()
                .messages
                .single()
                .person
                ?.icon,
        )
    }

    /** A group picture that lands for an older message cannot overwrite the card a newer message already owns. */
    @Test
    fun olderAvatarEnrichmentCannotOverwriteANewerMessageGeneration() {
        val posts = mutableListOf<Notification>()
        val pendingEnrichments = mutableListOf<suspend () -> Unit>()
        val twoStagePresenter =
            recordingPresenter(
                onPost = { _, _, notification -> posts += notification },
                resolveAvatar = { Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888) },
                launchEnrichment = { pendingEnrichments += it },
            )

        runBlocking {
            twoStagePresenter.show(
                update(isMention = false, messageIdHex = "first"),
                previewTextOverride = "first",
                conversationAvatarUrl = "https://example.com/first.png",
                shortNpub = { "npub1test" },
            )
            twoStagePresenter.show(
                update(isMention = false, messageIdHex = "second"),
                previewTextOverride = "second",
                conversationAvatarUrl = "https://example.com/second.png",
                shortNpub = { "npub1test" },
            )
        }
        assertEquals(2, pendingEnrichments.size)

        runBlocking {
            pendingEnrichments[1].invoke()
            pendingEnrichments[0].invoke()
        }

        assertEquals(3, posts.size)
        val active = activeNotification()
        assertEquals(
            "second",
            active.extras.getString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX),
        )
        assertEquals(listOf("first", "second"), active.messagingTexts())
    }

    /** Dismissing a group card while its picture loads keeps the late enrichment from posting it again. */
    @Test
    fun dismissalWhileAvatarLoadsPreventsCardResurrection() {
        val posts = mutableListOf<Notification>()
        var pendingEnrichment: (suspend () -> Unit)? = null
        val twoStagePresenter =
            recordingPresenter(
                onPost = { _, _, notification -> posts += notification },
                resolveAvatar = { Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888) },
                launchEnrichment = { pendingEnrichment = it },
            )
        runBlocking {
            twoStagePresenter.show(
                update(isMention = false),
                conversationAvatarUrl = "https://example.com/general.png",
                shortNpub = { "npub1test" },
            )
            twoStagePresenter.dismissConversationMessages("account-a", "group-a")
            checkNotNull(pendingEnrichment).invoke()
        }

        assertEquals(1, posts.size)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    /** A resolved inviter refreshes the live invite in place without alerting again, and the card never names them. */
    @Test
    fun activeInviteIdentityRefreshUpdatesInPlaceWithoutAlertingAgain() {
        val invite = update(isMention = false, trigger = NotificationTriggerFfi.GROUP_INVITE)

        runBlocking {
            presenter.show(
                invite,
                senderNameOverride = "npub1alice",
                recipientAccountSubtext = "Work",
                shortNpub = { "npub1alice" },
            )
        }
        assertTrue(presenter.isGroupInviteNotificationActive(invite))
        val initial = activeNotification()
        assertEquals("Work", initial.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        assertNull(initial.getLargeIcon())

        runBlocking {
            presenter.show(
                invite,
                senderNameOverride = "Alice",
                recipientAccountSubtext = "Work",
                silentUpdate = true,
                shortNpub = { "npub1alice" },
            )
        }

        val active = manager.activeNotifications.single()
        assertEquals(invite.notificationKey, active.tag)
        assertEquals("Work", active.notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        assertNull(active.notification.getLargeIcon())
        assertTrue(active.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertFalse(
            active.notification.extras
                .getCharSequence(Notification.EXTRA_TEXT)
                .toString()
                .contains("Alice"),
        )
    }

    @Test
    fun futurePrimaryMessagesUseTheSelectedVersionedVibrationChannel() {
        // The presenter already exists: changing the preference must reroute it
        // without requiring a process restart.
        setVibrationPattern(ConversationVibrationPattern.DOUBLE)
        showCard()

        val shortcutId = conversationShortcutId("account-a", "group-a")!!
        assertEquals(
            groupConversationChannelId(shortcutId, ConversationVibrationPattern.DOUBLE),
            activeNotification().channelId,
        )
    }

    @Test
    fun changingPatternReroutesAnExistingConversationCardToTheActiveChannel() {
        assertTrue(showCard(messageIdHex = "first", previewText = "first"))
        setVibrationPattern(ConversationVibrationPattern.DOUBLE)
        assertTrue(showCard(messageIdHex = "second", previewText = "second"))

        val shortcutId = conversationShortcutId("account-a", "group-a")!!
        val active = activeNotification()
        assertEquals(
            groupConversationChannelId(shortcutId, ConversationVibrationPattern.DOUBLE),
            active.channelId,
        )
        assertEquals(listOf("first", "second"), active.messagingTexts())
    }

    @Test
    fun inheritedMentionUsesTheGlobalChannelRegardlessOfPrimaryVibration() {
        setVibrationPattern(ConversationVibrationPattern.LONG)
        showCard(isMention = true)

        assertEquals(NotificationChannelSpec.MENTIONS.id, activeNotification().channelId)
    }

    @Test
    fun systemDefaultRoutesBackToTheLegacyConversationChannel() {
        setVibrationPattern(ConversationVibrationPattern.DOUBLE)
        setVibrationPattern(ConversationVibrationPattern.SYSTEM_DEFAULT)
        showCard()

        val shortcutId = conversationShortcutId("account-a", "group-a")!!
        assertEquals(groupConversationChannelId(shortcutId), activeNotification().channelId)
    }

    @Test
    fun processRestartKeepsPostingThroughThePersistedSelection() {
        setVibrationPattern(ConversationVibrationPattern.LONG)
        val restartedPresenter =
            LocalNotificationPresenter(
                context,
                groupReconciliation = {},
                postPacer = unpacedPostPacer(),
            )

        runBlocking {
            restartedPresenter.show(
                update(isMention = false),
                previewTextOverride = "hi",
                shortNpub = { "npub1test" },
            )
        }

        val shortcutId = conversationShortcutId("account-a", "group-a")!!
        assertEquals(
            groupConversationChannelId(shortcutId, ConversationVibrationPattern.LONG),
            activeNotification().channelId,
        )
    }

    @Test
    fun accountSwitchDoesNotReuseAnotherAccountsSelectionForTheSameGroup() {
        setVibrationPattern(ConversationVibrationPattern.DOUBLE)
        showCard(accountRef = "account-b")

        val shortcutId = conversationShortcutId("account-b", "group-a")!!
        assertEquals(groupConversationChannelId(shortcutId), activeNotification().channelId)
    }

    @Test
    fun groupMessageOffersReplyAndMarkReadWithAllSixConfiguredReactionChoices() {
        val choices = listOf("🥳", "🔥", "😂", "👍", "😮", "😢")
        RecentEmojiPreferences.saveQuickReactions(context, choices)
        try {
            showCard()

            val actions = activeNotification().actions
            assertEquals(
                listOf(
                    context.getString(R.string.reply),
                    context.getString(R.string.chat_row_action_mark_read),
                ),
                actions.map { it.title.toString() },
            )
            val reply = actions.single { it.title.toString() == context.getString(R.string.reply) }
            assertEquals(
                choices,
                reply.remoteInputs
                    .single()
                    .choices
                    ?.map(CharSequence::toString),
            )
        } finally {
            RecentEmojiPreferences.resetQuickReactions(context)
        }
    }

    @Test
    fun inheritedMentionPostsOnTheGlobalChannelAndKeepsItsConversationShortcut() {
        showCard(isMention = true)

        val shortcutId = conversationShortcutId("account-a", "group-a")
        val notification = activeNotification()
        assertEquals(NotificationChannelSpec.MENTIONS.id, notification.channelId)
        assertEquals(shortcutId, notification.shortcutId)
    }

    @Test
    fun inheritedReactionPostsOnTheGlobalReactionChannel() {
        runBlocking {
            presenter.show(update(isMention = false, reactionEmoji = "👍"), shortNpub = { "npub1test" })
        }

        assertEquals(NotificationChannelSpec.REACTIONS.id, activeNotification().channelId)
    }

    @Test
    fun explicitReactionOverridePostsOnTheCustomConversationChannel() {
        val shortcutId = conversationShortcutId("account-a", "group-a")!!
        ConversationNotificationRouting(context)
            .setScope(
                conversation =
                    NotificationConversationDescriptor(
                        shortcutId = shortcutId,
                        isDm = false,
                        title = "General",
                        primaryVibrationPattern = ConversationVibrationPattern.SYSTEM_DEFAULT,
                    ),
                category = OverridableConversationNotificationCategory.REACTIONS,
                scope = ConversationNotificationScope.CUSTOM_FOR_THIS_CHAT,
            ).getOrThrow()

        runBlocking {
            presenter.show(update(isMention = false, reactionEmoji = "👍"), shortNpub = { "npub1test" })
        }

        assertEquals(
            ConversationNotificationChannels.conversationChannelId(NotificationChannelSpec.REACTIONS.id, shortcutId),
            activeNotification().channelId,
        )
    }

    @Test
    fun deletedConversationChannelIsRecreatedWithoutAProcessRestart() {
        showCard(previewText = "first")
        val shortcutId = conversationShortcutId("account-a", "group-a")!!
        val channelId = groupConversationChannelId(shortcutId)
        assertNotNull(manager.getNotificationChannel(channelId))

        manager.deleteNotificationChannel(channelId)
        assertNull(manager.getNotificationChannel(channelId))
        manager.cancelAll()

        assertTrue(showCard(previewText = "second"))
        assertNotNull(manager.getNotificationChannel(channelId))
        assertEquals(channelId, activeNotification().channelId)
    }

    @Test
    fun directSenderPersonUsesTheResolvedAvatarBitmap() {
        val content =
            LocalNotificationFormatter.content(
                update = update(isMention = false).copy(isDm = true),
                context = context,
                shortNpub = { "npub1test" },
            )!!
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)

        assertNotNull(notificationSenderPerson(content, bitmap).icon)
        assertNull(notificationSenderPerson(content, null).icon)
    }

    @Test
    fun conversationShortcutUsesPlainBitmapWithoutAdaptiveSafeZoneCrop() {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)

        val icon = notificationConversationIcon(title = "Alice", seed = "conversation-a", avatarBitmap = bitmap)

        assertEquals(IconCompat.TYPE_BITMAP, icon.type)
    }

    @Test
    fun avatarlessConversationGetsDeterministicDistinctMonogramBitmap() {
        assertEquals("AB", notificationAvatarInitials(" Alice   Baker "))
        assertEquals("AB", notificationAvatarInitials("Alice\u00a0Baker"))
        assertEquals("A", notificationAvatarInitials("Alice"))
        assertEquals("?", notificationAvatarInitials(" \u202e "))
        val colourA = notificationMonogramBackgroundColor("conversation-a")
        assertEquals(colourA, notificationMonogramBackgroundColor("conversation-a"))
        assertNotEquals(colourA, notificationMonogramBackgroundColor("conversation-b"))

        val bitmap = notificationMonogramBitmap(title = "Alice Baker", seed = "conversation-a", sizePx = 32)
        val icon = notificationConversationIcon(title = "Alice Baker", seed = "conversation-a", avatarBitmap = null)

        assertEquals(32, bitmap.width)
        assertEquals(32, bitmap.height)
        assertEquals(IconCompat.TYPE_BITMAP, icon.type)
    }

    private fun showCard(
        isMention: Boolean = false,
        previewText: String? = "hi",
        directShareEligible: Boolean = false,
        messageIdHex: String = "message",
        accountRef: String = "account-a",
    ): Boolean =
        runBlocking {
            presenter.show(
                update(isMention = isMention, messageIdHex = messageIdHex, accountRef = accountRef),
                previewTextOverride = previewText,
                directShareEligible = directShareEligible,
                shortNpub = { "npub1test" },
            )
        }
}
