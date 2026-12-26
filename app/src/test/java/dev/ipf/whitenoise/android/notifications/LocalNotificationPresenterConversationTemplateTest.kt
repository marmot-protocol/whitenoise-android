package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.ColorUtils
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
/** Conversation template, history, enrichment and rename behaviour for conversation cards. */
@Suppress("LargeClass") // Conversation-channel integration scenarios share one expensive presenter fixture.
class LocalNotificationPresenterConversationTemplateTest : LocalNotificationPresenterConversationHarness() {
    @Test
    fun freshMessageUsesPresentationTimeNotStaleFfiTimestamp() {
        val staleFfiTimestampMs = 1_000L
        val beforePostMs = System.currentTimeMillis()
        val posted = showCard(timestampMs = staleFfiTimestampMs)
        val afterPostMs = System.currentTimeMillis()

        assertTrue(posted)
        val notification = activeNotification()
        assertTrue(
            "Notification.when must not use the stale FFI timestamp",
            notification.`when` != staleFfiTimestampMs,
        )
        assertTrue(
            "Notification.when must be sampled at post time",
            notification.`when` in beforePostMs..afterPostMs,
        )
        val newestMessage = notification.messagingStyle().messages.last()
        assertEquals(
            "New MessagingStyle line must use the same presentation time as Notification.when",
            notification.`when`,
            newestMessage.timestamp,
        )
    }

    @Test
    fun longFirstMessageKeepsConversationStyleTextAndActions() {
        val body = "A long message sentence. ".repeat(12).trim()
        assertTrue(showCard(previewText = body))

        val notification = activeNotification()
        assertNull(notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
        assertEquals(listOf(body), notification.messagingTexts())
        assertEquals(2, notification.actions.size)
        assertEquals(
            context.getString(R.string.reply),
            notification.actions
                .first()
                .title
                .toString(),
        )
        assertEquals(conversationShortcutId("account-a", "group-a"), notification.shortcutId)
    }

    @Test
    fun secondMessageKeepsLongFirstMessageInMessagingHistory() {
        val first = "A long message sentence. ".repeat(12).trim()
        showCard(messageIdHex = "first", previewText = first)
        showCard(messageIdHex = "second", previewText = "second")

        assertEquals(listOf(first, "second"), activeNotification().messagingTexts())
    }

    /** A pre-upgrade expandable-text card contributes its message when the next native conversation arrives. */
    @Test
    fun legacyExpandedFirstMessageIsRetainedAfterUpgrade() {
        val first = "Legacy long message. ".repeat(20).trim()
        showCard(messageIdHex = "first", previewText = first)
        val active = manager.activeNotifications.single()
        val sender =
            active.notification
                .messagingStyle()
                .messages
                .single()
                .person
        // Preserve the posted card's routing, payload revision and preview stamp, replacing only its old style.
        val extras =
            Bundle(active.notification.extras).apply {
                remove(Notification.EXTRA_MESSAGES)
                remove(Notification.EXTRA_MESSAGING_PERSON)
                putCharSequence("dev.ipf.whitenoise.extra.EXPANDED_SINGLE_MESSAGE_BODY", first)
                putLong("dev.ipf.whitenoise.extra.EXPANDED_SINGLE_MESSAGE_TIMESTAMP", active.notification.`when`)
                putBundle("dev.ipf.whitenoise.extra.EXPANDED_SINGLE_MESSAGE_SENDER", checkNotNull(sender).toBundle())
            }
        val legacy =
            NotificationCompat
                .Builder(context, active.notification)
                .setExtras(extras)
                .setStyle(NotificationCompat.BigTextStyle().bigText(first))
                .build()
        assertNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(legacy))
        manager.notify(active.tag, active.id, legacy)

        showCard(messageIdHex = "second", previewText = "second")
        assertEquals(listOf(first, "second"), activeNotification().messagingTexts())
    }

    /**
     * Mark read carries the same open envelope as the in-app commands, keeps its semantic action and background
     * delivery, and leaves the card's small app icon alone (#3566).
     */
    @Test
    fun markReadActionUsesTheOpenEnvelopeAndKeepsItsSemantics() {
        showCard(previewText = "hello")

        val notification = activeNotification()
        val markReadTitle = context.getString(R.string.chat_row_action_mark_read)
        val markRead =
            (0 until NotificationCompat.getActionCount(notification))
                .map { NotificationCompat.getAction(notification, it)!! }
                .single { it.title.toString() == markReadTitle }
        assertEquals(R.drawable.ic_mark_read, markRead.iconCompat?.resId)
        assertNotEquals(R.drawable.ic_check, markRead.iconCompat?.resId)
        assertEquals(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ, markRead.semanticAction)
        assertFalse(markRead.showsUserInterface)
        assertEquals(R.drawable.ic_stat_whitenoise, notification.smallIcon.resId)
    }

    /** A long newest message behind history keeps the conversation template, every earlier line and its actions. */
    @Test
    fun longNewestMessageAfterHistoryKeepsConversationStyleHistoryActionsAndPublicVersion() {
        val newest = LongBodies.plain(160 * 3)
        showCard(messageIdHex = "first", previewText = "earlier")
        showCard(messageIdHex = "second", previewText = newest)

        val notification = activeNotification()
        val style = notification.messagingStyle()
        assertNull(notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
        assertEquals(listOf("earlier", newest), style.messages.map { it.text.toString() })
        assertEquals(newest, notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals("General", style.conversationTitle)
        assertEquals(
            listOf(context.getString(R.string.reply), context.getString(R.string.chat_row_action_mark_read)),
            notification.actions.map { it.title.toString() },
        )
        val shortcutId = checkNotNull(conversationShortcutId("account-a", "group-a"))
        assertEquals(shortcutId, notification.shortcutId)
        assertEquals(groupConversationChannelId(shortcutId), notification.channelId)
        assertGenericPublicVersion(notification, newest)
    }

    /** The 1,000 code point bound still cuts a long newest message that follows carried history. */
    @Test
    fun longNewestMessageAfterHistoryStaysWithinTheSafetyBound() {
        showCard(messageIdHex = "first", previewText = "earlier")
        showCard(messageIdHex = "second", previewText = LongBodies.pastSafetyBound())

        val messageTexts = activeNotification().messagingTexts()
        assertEquals("earlier", messageTexts.first())
        assertEquals(MAX_NOTIFICATION_MESSAGE_BODY_CODE_POINTS, LongBodies.codePoints(messageTexts.last()))
    }

    /** Short and long first messages keep one native conversation template across the former threshold. */
    @Test
    @Config(sdk = [30, 36])
    fun shortAndLongFirstMessagesKeepTheConversationTemplate() {
        val threshold = 160
        val cases =
            listOf(
                threshold - 1 to PostedStyle.MESSAGING,
                threshold to PostedStyle.MESSAGING,
                threshold + 1 to PostedStyle.MESSAGING,
                600 to PostedStyle.MESSAGING,
                MAX_NOTIFICATION_MESSAGE_BODY_CODE_POINTS to PostedStyle.MESSAGING,
            )
        cases.forEach { (codePoints, expectedStyle) ->
            manager.cancelAll()
            val probe = PostProbe()
            val body = LongBodies.plain(codePoints)
            val probed = probedPresenter(probe)

            runBlocking {
                probed.show(update(isMention = false), previewTextOverride = body, shortNpub = { "npub1test" })
            }

            assertEquals("style for $codePoints code points", expectedStyle, probe.posts.single().style)
            val notification = activeNotification()
            assertNull(notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
            assertEquals(listOf(body), notification.messagingTexts())
            assertEquals(2, notification.actions.size)
            assertEquals(conversationShortcutId("account-a", "group-a"), notification.shortcutId)
        }
    }

    /** RTL and joined emoji retain their exact text in the same conversation template. */
    @Test
    fun rtlAndZwjBodiesKeepConversationStyleAndTheirTextIntact() {
        listOf(LongBodies::rtl, LongBodies::zwj).forEach { body ->
            manager.cancelAll()
            val text = body(160)
            val probe = PostProbe()
            val probed = probedPresenter(probe)

            runBlocking {
                probed.show(update(isMention = false), previewTextOverride = text, shortNpub = { "npub1test" })
            }

            assertEquals(PostedStyle.MESSAGING, probe.posts.single().style)
            assertEquals(listOf(text), activeNotification().messagingTexts())
        }
    }

    /** With previews hidden a long first message stays a generic conversation, so Android still classifies it. */
    @Test
    fun longFirstMessageWithPreviewsHiddenStaysAGenericConversationNotATextBlock() {
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .putBoolean(NotificationPreviewPreferences.KEY, false)
            .commit()
        val body = LongBodies.plain(160 * 2)

        assertTrue(showCard(previewText = body))
        assertGenericConversation(activeNotification(), body, expectsShortcut = true)
    }

    /** App lock redacts a long first message into the same generic conversation, never the text block. */
    @Test
    fun longFirstMessageUnderAppLockStaysAGenericConversationNotATextBlock() {
        val body = LongBodies.plain(160 * 2)

        assertTrue(showCard(previewText = body, redactContent = true))
        assertGenericConversation(activeNotification(), body, expectsShortcut = false)
    }

    /** Keeps same-message text correction on the original alert channel, grouping and card generation. */
    @Test
    fun silentEnrichmentReplacesCurrentMessageWithoutDuplicatingHistory() {
        val incoming = update(isMention = false, messageIdHex = "same-message")
        lateinit var initial: Notification

        runBlocking {
            presenter.show(incoming, shortNpub = { "npub1test" })
            initial = activeNotification()
            presenter.show(
                incoming,
                senderNameOverride = "Alice Enriched",
                previewTextOverride = "enriched preview",
                silentUpdate = true,
                replaceCurrentMessage = true,
                shortNpub = { "npub1test" },
            )
        }

        val notification = activeNotification()
        assertEquals(listOf("enriched preview"), notification.messagingTexts())
        assertTrue(notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(initial.group, notification.group)
        assertEquals(initial.groupAlertBehavior, notification.groupAlertBehavior)
        assertEquals(initial.sortKey, notification.sortKey)
        assertEquals(initial.channelId, notification.channelId)
        assertEquals(
            initial.extras.getString(UserEventNotificationGroup.EXTRA_GENERATION),
            notification.extras.getString(UserEventNotificationGroup.EXTRA_GENERATION),
        )
        assertTrue(presenter.isNotificationUpdateCurrentForEnrichment(incoming))
    }

    @Test
    fun staleOrDismissedUpdateCannotBeginEnrichment() {
        val older = update(isMention = false, messageIdHex = "older")
        val newer = update(isMention = false, messageIdHex = "newer")

        runBlocking {
            presenter.show(older, shortNpub = { "npub1test" })
            presenter.show(newer, shortNpub = { "npub1test" })
        }

        assertFalse(presenter.isNotificationUpdateCurrentForEnrichment(older))
        assertTrue(presenter.isNotificationUpdateCurrentForEnrichment(newer))
        manager.cancelAll()
        assertFalse(presenter.isNotificationUpdateCurrentForEnrichment(newer))
    }

    @Test
    fun plainReactionStoresItsGenerationForEnrichment() {
        val reaction = update(isMention = false, messageIdHex = "reaction-current", reactionEmoji = "👍")

        runBlocking { presenter.show(reaction, shortNpub = { "npub1test" }) }

        assertEquals(
            "reaction-current",
            activeNotification().extras.getString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX),
        )
        assertTrue(presenter.isNotificationUpdateCurrentForEnrichment(reaction))
    }

    @Test
    fun reusedPresenterRestampsPublicVersionOnEachPost() {
        var clockMs = 1_000_000L
        val clockPresenter =
            LocalNotificationPresenter(
                context = context,
                groupReconciliation = {},
                shortcutPublisher = { shortcut ->
                    publishedShortcut = shortcut
                    ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)
                },
                nowMillis = { clockMs },
            )

        val firstPresentationMs = clockMs
        assertTrue(
            runBlocking {
                clockPresenter.show(
                    update(isMention = false),
                    previewTextOverride = "first",
                    shortNpub = { "npub1test" },
                )
            },
        )

        clockMs = 5_000_000L
        val secondPresentationMs = clockMs
        assertTrue(
            runBlocking {
                clockPresenter.show(
                    update(isMention = false, messageIdHex = "message-2"),
                    previewTextOverride = "second",
                    shortNpub = { "npub1test" },
                )
            },
        )

        val notification = activeNotification()
        assertEquals(secondPresentationMs, notification.`when`)
        val publicVersion = checkNotNull(notification.publicVersion)
        assertEquals(
            "publicVersion.when must match the second post's presentation time",
            secondPresentationMs,
            publicVersion.`when`,
        )
        assertNotEquals(
            "publicVersion.when must not retain the first post's cached timestamp",
            firstPresentationMs,
            publicVersion.`when`,
        )
    }

    @Test
    fun bundledHistoryPreservesCarriedMessageTimestamps() {
        val carriedTimestampMs = 2_000_000L
        val staleFfiTimestampMs = 1_000L
        seedCarriedCard("older line" to carriedTimestampMs)
        val beforePostMs = System.currentTimeMillis()
        val posted = showCard(timestampMs = staleFfiTimestampMs, previewText = "new line")
        val afterPostMs = System.currentTimeMillis()

        assertTrue(posted)
        val notification = activeNotification()
        val messages = notification.messagingStyle().messages
        assertEquals(2, messages.size)
        assertEquals(carriedTimestampMs, messages.first().timestamp)
        assertTrue(messages.last().timestamp in beforePostMs..afterPostMs)
        assertEquals(notification.`when`, messages.last().timestamp)
    }

    /** A rejected rich post drops carried history and retries once with a clean, stamped entry. */
    @Test
    fun failedMessagingPostDropsCarriedHistoryAndRetriesOnce() {
        seedCarriedCard("poisoned history" to 2_000_000L)
        var postAttempts = 0
        val recoveringPresenter =
            presenterWithPoster { notificationManager, tag, id, notification ->
                postAttempts += 1
                if (postAttempts == 1) simulatedBinderRejection()
                notificationManager.notify(tag, id, notification)
            }

        val posted =
            runBlocking {
                recoveringPresenter.show(
                    update(isMention = false),
                    previewTextOverride = "safe new line",
                    shortNpub = { "npub1test" },
                )
            }

        assertTrue(posted)
        assertEquals(2, postAttempts)
        val messages = activeNotification().messagingStyle().messages
        assertEquals(listOf("safe new line"), messages.map { it.text.toString() })
        assertEquals(
            "the clean retry still stamps its entry, so a deletion can retract it",
            listOf("message"),
            messages.map { it.extras.getString(LocalNotificationFormatter.EXTRA_ENTRY_MESSAGE_ID_HEX) },
        )
    }

    /** A clean retry that drops an unstamped legacy entry survives a sweep crossing its post. */
    @Test
    fun cleanRetrySurvivesSweepWhenRejectedPrimaryHadLegacyEntry() {
        val hexGroupId = "0123456789abcdef"
        val conversation =
            LocalNotificationFormatter.conversationDismissalKey(NotificationFixtureDefaults.ACCOUNT_REF, hexGroupId)
        manager.notify(
            conversation.tag,
            conversation.id,
            carriedMessagingNotification("legacy line without id" to 2_000_000L),
        )
        var postAttempts = 0
        val recoveringPresenter =
            presenterWithPoster { notificationManager, tag, id, notification ->
                postAttempts += 1
                if (postAttempts == 1) simulatedBinderRejection()
                notificationManager.notify(tag, id, notification)
            }
        val message = update(isMention = false).copy(groupIdHex = hexGroupId)
        var sweepCaptured = false
        ConversationCardPostSynchronizer.testHook =
            object : ConversationCardTestHook {
                override fun onBarrier(
                    op: ConversationCardOp,
                    barrier: ConversationCardBarrier,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    val afterWrite =
                        op == ConversationCardOp.SHOW_NOTIFY && barrier == ConversationCardBarrier.AFTER_WRITE
                    if (afterWrite && !sweepCaptured) {
                        sweepCaptured = true
                        recoveringPresenter.retirement.captureConversationDismissal(
                            message.accountRef,
                            message.groupIdHex,
                            endsWaits = false,
                        )
                    }
                }
            }
        val posted =
            try {
                runBlocking {
                    recoveringPresenter.show(
                        message,
                        previewTextOverride = "safe new line",
                        shortNpub = { "npub1test" },
                    )
                }
            } finally {
                ConversationCardPostSynchronizer.testHook = null
            }

        assertTrue("sweep must cross the clean retry write", sweepCaptured)
        assertTrue("clean retry with stamped entry must survive the sweep", posted)
        assertEquals(2, postAttempts)
        assertEquals(listOf("safe new line"), activeNotification().messagingStyle().messages.map { it.text.toString() })
    }

    /**
     * A same-message silent rewrite whose rich post fails restores a clean card even though its own
     * recovery cancellation already removed the card it was rewriting (#3712).
     */
    @Test
    fun failedSilentRewriteRestoresACleanCardAfterItsOwnCancellation() {
        seedCarriedCard("older line" to 2_000_000L)
        var failNextPost = false
        var postAttempts = 0
        val recoveringPresenter =
            presenterWithPoster { notificationManager, tag, id, notification ->
                postAttempts += 1
                if (failNextPost) {
                    failNextPost = false
                    simulatedBinderRejection()
                }
                notificationManager.notify(tag, id, notification)
            }
        val message = update(isMention = false)
        assertTrue(
            runBlocking {
                recoveringPresenter.show(message, previewTextOverride = "first line", shortNpub = { "npub1test" })
            },
        )

        failNextPost = true
        postAttempts = 0
        val rewritten =
            runBlocking {
                recoveringPresenter.show(
                    message,
                    previewTextOverride = "edited line",
                    shortNpub = { "npub1test" },
                    silentUpdate = true,
                )
            }

        assertTrue(rewritten)
        assertEquals("the clean retry ran after the failed rich rewrite", 2, postAttempts)
        assertEquals(listOf("edited line"), activeNotification().messagingTexts())
    }

    @Test
    fun failedPlainPostIsContainedAndReportedAsNotPosted() {
        var postAttempts = 0
        val failingPresenter =
            presenterWithPoster { _, _, _, _ ->
                postAttempts += 1
                simulatedBinderRejection()
            }

        val posted =
            runBlocking {
                failingPresenter.show(
                    update(isMention = false, reactionEmoji = "thumbs-up"),
                    shortNpub = { "npub1test" },
                )
            }

        assertEquals(1, postAttempts)
        assertFalse(posted)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    /** Nickname refresh rewrites every matching sender while preserving message payload metadata. */
    @Test
    fun nicknameRefreshRenamesEveryMatchingSenderWithoutDroppingMessageMetadata() {
        val conversation = LocalNotificationFormatter.conversationDismissalKey("account-a", "group-a")
        val alice =
            Person
                .Builder()
                .setName("Alice")
                .setKey(DEFAULT_NOTIFICATION_SENDER_ID)
                .setUri("nostr:$DEFAULT_NOTIFICATION_SENDER_ID")
                .build()
        val bob =
            Person
                .Builder()
                .setName("Bob")
                .setKey("bob-id")
                .build()
        val attachment = Uri.parse("content://whitenoise/image-a")
        val style = NotificationCompat.MessagingStyle(Person.Builder().setName("Me").build())
        style.addMessage(
            NotificationCompat.MessagingStyle
                .Message("photo", 1_000L, alice)
                .setData("image/png", attachment),
        )
        style.addMessage("again", 2_000L, alice)
        style.addMessage("other", 3_000L, bob)
        manager.notify(
            conversation.tag,
            conversation.id,
            NotificationCompat
                .Builder(context, NotificationChannelSpec.GROUP_MESSAGES.id)
                .setSmallIcon(R.drawable.ic_stat_whitenoise)
                .setStyle(style)
                .build(),
        )
        val originalGroup = activeNotification().group

        assertEquals(
            1,
            runBlocking {
                presenter.refreshContactSenderName("account-a", DEFAULT_NOTIFICATION_SENDER_ID, "Ally")
            },
        )

        val refreshedNotification = activeNotification()
        assertEquals(originalGroup, refreshedNotification.group)
        val messages = refreshedNotification.messagingStyle().messages
        assertEquals(listOf("Ally", "Ally", "Bob"), messages.map { it.person?.name.toString() })
        assertEquals(listOf(1_000L, 2_000L, 3_000L), messages.map { it.timestamp })
        assertEquals("image/png", messages.first().dataMimeType)
        assertEquals(attachment, messages.first().dataUri)
        assertEquals("nostr:$DEFAULT_NOTIFICATION_SENDER_ID", messages.first().person?.uri)
    }

    /** Nickname refresh updates a long first message before the same card accumulates history. */
    @Test
    fun nicknameRefreshUpdatesLongFirstMessageBeforeItBecomesHistory() {
        val longBody = "A detailed notification message. ".repeat(20)
        runBlocking {
            presenter.show(
                update(isMention = false, messageIdHex = "long-message"),
                senderNameOverride = "Alice",
                previewTextOverride = longBody,
                shortNpub = { "npub1test" },
            )
            assertEquals(
                1,
                presenter.refreshContactSenderName("account-a", DEFAULT_NOTIFICATION_SENDER_ID, "Ally"),
            )
            val renamed = activeNotification().messagingStyle()
            assertEquals("General", renamed.conversationTitle.toString())
            assertEquals(
                "Ally",
                renamed.messages
                    .single()
                    .person
                    ?.name
                    .toString(),
            )
            assertEquals(
                longBody.trim(),
                renamed.messages
                    .single()
                    .text
                    .toString(),
            )
            presenter.show(
                update(isMention = false, messageIdHex = "next-message"),
                senderNameOverride = "Ally",
                previewTextOverride = "next",
                shortNpub = { "npub1test" },
            )
        }

        val messages = activeNotification().messagingStyle().messages
        assertEquals(listOf("Ally", "Ally"), messages.map { it.person?.name.toString() })
        assertEquals(listOf(longBody.trim(), "next"), messages.map { it.text.toString() })
    }

    @Test
    fun monogramBackgroundMaintainsReadableContrastWithWhiteInitials() {
        val brightestHueSeed = "gk" // Java hash 3300 -> hue 60 (yellow).

        assertTrue(
            ColorUtils.calculateContrast(
                Color.WHITE,
                notificationMonogramBackgroundColor(brightestHueSeed),
            ) >= 4.5,
        )
    }

    private fun showCard(
        previewText: String? = "hi",
        messageIdHex: String = "message",
        timestampMs: Long = 1234,
        redactContent: Boolean = false,
    ): Boolean =
        runBlocking {
            presenter.show(
                update(isMention = false, messageIdHex = messageIdHex, timestampMs = timestampMs),
                previewTextOverride = previewText,
                redactContent = redactContent,
                shortNpub = { "npub1test" },
            )
        }
}

/** What `NotificationManager.notify` throws when the system server rejects a post. */
@Suppress("TooGenericExceptionThrown") // Android rethrows Binder failures as a plain RuntimeException.
private fun simulatedBinderRejection(): Nothing = throw RuntimeException("simulated Binder rejection")
