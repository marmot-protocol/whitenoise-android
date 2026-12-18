package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Bundle
import android.text.Spanned
import android.text.style.ScaleXSpan
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import dev.ipf.marmotkit.NotificationTrafficClassFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalNotificationReactionChipsTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private val manager: NotificationManager
        get() = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() {
        manager.cancelAll()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() {
        manager.cancelAll()
    }

    @Test
    fun replyOffersSixReactionChoicesAndStillAllowsFreeFormInput() {
        val choices = listOf("🥳", "🔥", "😂", "👍", "😮", "😢")
        postConversationCard(presenter(choices))

        val remoteInput = checkNotNull(replyAction().remoteInputs).single()

        assertEquals(NotificationActions.KEY_TEXT_REPLY, remoteInput.resultKey)
        assertEquals(choices, remoteInput.choices?.map(CharSequence::toString))
        assertTrue(remoteInput.allowFreeFormInput)
        assertEquals(RemoteInput.EDIT_CHOICES_BEFORE_SENDING_DISABLED, remoteInput.editChoicesBeforeSending)
    }

    /** The card offers Reply then Mark as read, and Reply's mutable broadcast routes a chosen chip as a reaction. */
    @Test
    fun rowKeepsReplyAndMarkReadWhileReplyUsesAMutableBroadcast() {
        postConversationCard(presenter(defaultChoices()))

        assertEquals(
            listOf(
                context.getString(R.string.reply),
                context.getString(R.string.chat_row_action_mark_read),
            ),
            actions().map { it.title.toString() },
        )
        val reply = replyAction()
        val pendingIntent = shadowOf(reply.actionIntent)
        assertTrue(pendingIntent.isBroadcast)
        assertFalse(pendingIntent.isImmutable)
        assertFalse(reply.showsUserInterface)
        assertEquals(NotificationCompat.Action.SEMANTIC_ACTION_REPLY, reply.semanticAction)

        val selectedChoice = Intent(pendingIntent.savedIntent)
        RemoteInput.addResultsToIntent(
            checkNotNull(reply.remoteInputs),
            selectedChoice,
            Bundle().apply { putCharSequence(NotificationActions.KEY_TEXT_REPLY, defaultChoices().first()) },
        )
        RemoteInput.setResultsSource(selectedChoice, RemoteInput.SOURCE_CHOICE)
        val tokens = NotificationTapTokens.create(context)
        assertEquals(
            NotificationActionKind.REACT,
            NotificationActions.parse(selectedChoice, tokens::isValidAction)?.kind,
        )
    }

    /** A handled reaction for an older message never writes history onto a newer message's card. */
    @Test
    fun reactionHandledRepostCannotAnnotateANewerMessageGeneration() {
        val presenter = presenter(defaultChoices())
        postConversationCard(presenter, "message-a")
        postConversationCard(presenter, "message-b")

        assertFalse(
            presenter.markReactionHandledIfSameGeneration(
                notificationTag = manager.activeNotifications.single().tag,
                notificationId = manager.activeNotifications.single().id,
                reactedMessageIdHex = "message-a",
                reaction = "🔥",
            ),
        )

        val live = manager.activeNotifications.single().notification
        assertEquals(
            "message-b",
            live.extras.getString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX),
        )
        assertNull(live.extras.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY))
    }

    @Test
    fun artworkChoicesStayBoundToTheOriginalMessageAndExactReaction() {
        val choices = listOf(":marmot:", ":wn:", "👍", ":missing:")
        val presenter = presenter(choices)
        postConversationCard(presenter, "message-a")
        val initial = manager.activeNotifications.single()
        val target = NotificationActions.targetFromUpdate(update("message-a"), initial.tag, initial.id)
        val factory = NotificationInteractionFactory(context, NotificationTapTokens.create(context))
        val tap = factory.reactionPendingIntent(checkNotNull(target), ":wn:")
        assertTrue(shadowOf(tap).isImmutable)

        postConversationCard(presenter, "message-b")
        val tapped = shadowOf(tap).savedIntent
        val tokens = NotificationTapTokens.create(context)
        assertEquals("message-a", NotificationActions.parse(tapped, tokens::isValidAction)?.target?.messageIdHex)
        assertEquals(NotificationActionKind.REACT, NotificationActions.parse(tapped, tokens::isValidAction)?.kind)
        assertEquals(":wn:", notificationReactionChoice(tapped, choices))
        assertNull(notificationReactionChoice(tapped, choices - ":wn:"))
    }

    /** With a custom emoji, every reaction is a picture chip, custom emoji first, and Reply takes text only. */
    @Test
    fun customEmojiChoicesBecomePictureChipsAndReplyTakesTextOnly() {
        val choices = listOf("👍", ":marmot:", ":missing:", "❤️", ":wn:")
        postConversationCard(presenter(choices))
        val live = manager.activeNotifications.single().notification

        val typed = checkNotNull(replyAction().remoteInputs).single()
        assertTrue(typed.choices.isNullOrEmpty())
        assertTrue(typed.allowFreeFormInput)
        assertEquals(
            listOf(context.getString(R.string.reply), context.getString(R.string.chat_row_action_mark_read)),
            actions().filterNot { it.isContextual }.map { it.title.toString() },
        )
        // Android may show fewer chips than it is given, so custom emoji lead. One with no artwork is left out.
        val drawn = listOf(":marmot:", ":wn:", "👍", "❤️")
        val chips = live.actions.filter { it.isContextual }
        assertEquals(drawn.map { EmojiShortcodes.plainLabel(it, context.resources) }, chips.map { it.title.toString() })
        chips.forEach { chip ->
            val label = chip.title as Spanned
            assertEquals(Icon.TYPE_BITMAP, chip.getIcon().type)
            assertEquals(0f, label.getSpans(0, label.length, ScaleXSpan::class.java).single().scaleX)
            assertTrue(shadowOf(chip.actionIntent).isImmutable)
        }
        val taps = chips.map { shadowOf(it.actionIntent).savedIntent }
        val tokens = NotificationTapTokens.create(context)
        assertEquals(drawn, taps.map { notificationReactionChoice(it, choices) })
        assertEquals(
            setOf("message-a"),
            taps.map { NotificationActions.parse(it, tokens::isValidAction)?.target?.messageIdHex }.toSet(),
        )
    }

    /** When Android refuses the card with picture chips, the retry offers the same reactions as text on Reply. */
    @Test
    fun refusedPictureChipsRetryWithTextChoicesOnReply() {
        val choices = listOf(":marmot:", "👍")
        var rejectedPictureCard = false
        val presenter =
            LocalNotificationPresenter(
                context,
                groupReconciliation = {},
                quickReactionChoices = { choices },
                emojiArtworkTimeoutMs = PICTURE_FIXTURE_ARTWORK_TIMEOUT_MS,
                notificationPoster = { target, tag, id, card ->
                    if (card.actions.any { it.isContextual }) {
                        rejectedPictureCard = true
                        error("Fixture rejects contextual chips")
                    }
                    target.notify(tag, id, card)
                },
            ).also(LocalNotificationPresenter::ensureChannels)

        postConversationCard(presenter)
        assertTrue("The first post must attempt picture chips", rejectedPictureCard)
        assertEquals(
            choices,
            replyAction()
                .remoteInputs
                ?.single()
                ?.choices
                ?.map(CharSequence::toString),
        )
    }

    /** A card the decorated-layout build posted returns to the conversation template with its actions and messages. */
    @Test
    fun decoratedCardFromTheEarlierBuildReturnsToTheConversationTemplate() {
        postConversationCard(presenter(defaultChoices()))
        val posted = manager.activeNotifications.single().notification
        val decorated =
            Notification.Builder
                .recoverBuilder(context, posted.clone())
                .setStyle(Notification.DecoratedCustomViewStyle())
                .setCustomBigContentView(RemoteViews(context.packageName, R.layout.notification_reaction_inline))
                .build()
        val template = decorated.extras.getString(Notification.EXTRA_TEMPLATE)
        decorated.extras.putAll(posted.extras)
        decorated.extras.putString(Notification.EXTRA_TEMPLATE, template)
        decorated.extras.putBundle(LEGACY_EXTRA_QUICK_REACTION_CHIPS, Bundle())
        decorated.extras.putString(LEGACY_EXTRA_QUICK_REACTION_TARGET, "message-a")

        val standard = withoutLegacyReactionRail(context, decorated)

        assertNull(standard.bigContentView)
        assertEquals(
            Notification.MessagingStyle::class.java.name,
            standard.extras.getString(Notification.EXTRA_TEMPLATE),
        )
        assertFalse(standard.extras.containsKey(LEGACY_EXTRA_QUICK_REACTION_CHIPS))
        assertFalse(standard.extras.containsKey(LEGACY_EXTRA_QUICK_REACTION_TARGET))
        assertEquals(posted.actions.map { it.title.toString() }, standard.actions.map { it.title.toString() })
        val style = checkNotNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(standard))
        assertEquals(listOf("message-a"), style.messages.map { it.text.toString() })
    }

    /** A card left by the earlier expanded-choice build loses that layout on its next write and keeps its thread. */
    @Test
    fun earlierExpandedChoiceCardReturnsToTheStandardCardOnItsNextWrite() {
        val presenter = presenter(defaultChoices())
        postConversationCard(presenter, "message-a")
        val posted = manager.activeNotifications.single()
        val legacy =
            NotificationCompat
                .Builder(context, posted.notification)
                .setCustomBigContentView(RemoteViews(context.packageName, R.layout.notification_reaction_inline))
                .addExtras(
                    Bundle().apply {
                        putBoolean(LEGACY_EXTRA_EXPANDED_REACTION_CHOICES, true)
                        putBundle(LEGACY_EXTRA_FIXED_REACTION_TARGET, Bundle().apply { putString("target", "a") })
                    },
                ).build()
        manager.notify(posted.tag, posted.id, legacy)
        assertNotNull(
            manager.activeNotifications
                .single()
                .notification.bigContentView,
        )

        assertTrue(presenter.markReactionHandledIfSameGeneration(posted.tag, posted.id, "message-a", ":marmot:"))

        val live = manager.activeNotifications.single().notification
        assertNull(live.bigContentView)
        assertFalse(live.extras.containsKey(LEGACY_EXTRA_EXPANDED_REACTION_CHOICES))
        assertFalse(live.extras.containsKey(LEGACY_EXTRA_FIXED_REACTION_TARGET))
        assertEquals(2, actions().count { !it.isContextual })
        val style = checkNotNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(live))
        assertEquals(
            "message-a",
            style.messages
                .last()
                .text
                .toString(),
        )
        assertEquals(
            listOf(":marmot:"),
            live.extras.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY)?.map(CharSequence::toString),
        )
    }

    private fun presenter(choices: List<String>) =
        LocalNotificationPresenter(
            context,
            groupReconciliation = {},
            quickReactionChoices = { choices },
            emojiArtworkTimeoutMs = PICTURE_FIXTURE_ARTWORK_TIMEOUT_MS,
        ).also(LocalNotificationPresenter::ensureChannels)

    private fun postConversationCard(
        presenter: LocalNotificationPresenter,
        messageIdHex: String = "message-a",
    ) {
        runBlocking {
            presenter.show(
                update(messageIdHex),
                previewTextOverride = messageIdHex,
                shortNpub = { "npub1test" },
            )
        }
        assertNotNull(manager.activeNotifications.singleOrNull())
    }

    private fun actions(): List<NotificationCompat.Action> {
        val notification = manager.activeNotifications.single().notification
        return (0 until NotificationCompat.getActionCount(notification)).map {
            checkNotNull(NotificationCompat.getAction(notification, it))
        }
    }

    private fun replyAction() = actions().single { it.title.toString() == context.getString(R.string.reply) }

    private fun defaultChoices() = listOf("❤️", "👍", "👎", "😂", "😮", "😢")

    /** Builds a new-message notification update for the given message id in the General group. */
    private fun update(messageIdHex: String) =
        NotificationUpdateFfi(
            notificationKey = "key-$messageIdHex",
            conversationKey = "conversation",
            trigger = NotificationTriggerFfi.NEW_MESSAGE,
            trafficClass = NotificationTrafficClassFfi.STANDARD,
            accountRef = "account-a",
            accountIdHex = "account-a",
            groupIdHex = "group-a",
            groupName = "General",
            isDm = false,
            isMention = false,
            messageIdHex = messageIdHex,
            sender = user(displayName = "Alice"),
            receiver = user(accountIdHex = "self", displayName = "Me"),
            previewText = messageIdHex,
            reactionEmoji = null,
            reactedToPreview = null,
            timestampMs = 1234,
            isFromSelf = false,
            sticker = null,
        )

    private fun user(
        accountIdHex: String = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
        displayName: String? = null,
    ) = NotificationUserFfi(
        accountIdHex = accountIdHex,
        displayName = displayName,
        pictureUrl = null,
    )
}

private const val PICTURE_FIXTURE_ARTWORK_TIMEOUT_MS = 5_000L
