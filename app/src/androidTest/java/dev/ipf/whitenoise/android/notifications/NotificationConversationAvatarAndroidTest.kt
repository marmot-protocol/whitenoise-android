package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.regex.Pattern
import kotlin.math.abs

/**
 * #3311 on real SystemUI: posts distinct direct-chat and group cards through the production presenter, opens the
 * shade, and reads the pixels SystemUI actually drew in each card's identity slot. Builder extras and Person icons
 * alone cannot prove what the visible circle shows, so this inspects the rendered conversation icon, the long-message
 * card's picture and the small app icon, and saves shade screenshots for before/after review.
 *
 * Opt in with `-e allowShadeProbe true` on an emulator or a disposable, unlocked device with its screen on. It posts
 * synthetic cards for a fixture account only and removes just those cards, their shortcuts and their conversation
 * channels afterwards.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.S)
class NotificationConversationAvatarAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val manager = context.getSystemService(NotificationManager::class.java)

    /** Checks the opt-in and device state, then grants posting so the presenter writes real cards. */
    @Before
    fun prepareDevice() {
        assumeTrue(
            "Shade probing requires -e $ARG_ALLOW_SHADE_PROBE true",
            InstrumentationRegistry.getArguments().getString(ARG_ALLOW_SHADE_PROBE) == "true",
        )
        assertTrue("screen must be on", context.getSystemService(PowerManager::class.java).isInteractive)
        assertFalse("device must be unlocked", context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        // Startup account inventory removes conversation channels that belong to no saved account.
        val appState = (context.applicationContext as WhiteNoiseApplication).appState
        runBlocking { appState.bootstrap() }
        assertTrue("startup account and notification channel reconciliation finished", appState.bootstrapCompleted)
        removeFixtureCards()
        device.pressHome()
    }

    /** Leaves no synthetic card, fixture shortcut, fixture channel or open shade behind, and touches nothing else. */
    @After
    fun cleanUp() {
        removeFixtureCards()
        device.pressHome()
    }

    /**
     * Cancels only this fixture's cards, removes only its own conversation shortcuts, and deletes the per-conversation
     * channels posting created for them ("Ruby Identity", "Blue Identity Group" and "Magenta Identity").
     */
    private fun removeFixtureCards() {
        val ids = names.keys.mapNotNull { conversationShortcutId(NotificationFixtureDefaults.ACCOUNT_REF, it) }.toSet()
        manager.activeNotifications
            .filter { it.notification.shortcutId in ids }
            .forEach { manager.cancel(it.tag, it.id) }
        ShortcutManagerCompat.removeDynamicShortcuts(context, ids.toList())
        manager.notificationChannels
            .filter { it.conversationId in ids }
            .forEach { manager.deleteNotificationChannel(it.id) }
    }

    /** #5553: even after SystemUI finishes handling Mark read, the other chat stays visible in the shade. */
    @Test
    fun markReadKeepsTheNextConversationInTheShade() {
        postGroupBesideADirectChat(presenter(), GROUP, "unread")
        openExpandedBundle(GROUP_NAME)
        expandCard(GROUP_NAME)
        val label = context.getString(R.string.chat_row_action_mark_read)
        val markRead = By.text(Pattern.compile(Pattern.quote(label), Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE))
        val action = checkNotNull(actionRow(GROUP_NAME)?.findObject(markRead)) { "Mark read must be visible" }
        assertNotNull("the other chat starts in the shade", row(DM_NAME))

        action.click()
        device.waitForIdle()
        Thread.sleep(SETTLE_MS)

        assertNotNull("the other chat stays in the shade after Mark read", row(DM_NAME))
    }

    /** Checks the system template itself after a blocked Mark read update has had time to settle. */
    @Test
    fun markReadUnlockInstructionRemainsOnTheConversationCard() {
        val body = "Original unread message"
        postGroupBesideADirectChat(presenter(), GROUP, body)
        val otherChatKey =
            LocalNotificationFormatter.conversationDismissalKey(NotificationFixtureDefaults.ACCOUNT_REF, DM_GROUP)
        assertTrue("the other chat is active before the notice", isCardActive(otherChatKey))
        val shortcut = conversationShortcutId(NotificationFixtureDefaults.ACCOUNT_REF, GROUP)
        val live = manager.activeNotifications.single { it.notification.shortcutId == shortcut }
        val action =
            NotificationAction(
                NotificationActionKind.MARK_READ,
                NotificationTarget(
                    NotificationFixtureDefaults.ACCOUNT_REF,
                    GROUP,
                    conversationCardMessageIdHex(live.notification),
                    NotificationTargetKind.MESSAGE,
                ),
                live.tag,
                live.id,
            )
        assertTrue(postMarkReadNotice(context, action, NotificationMarkReadNotice.APP_LOCK))

        val instruction = context.getString(R.string.notification_mark_read_app_unlock_short)
        val notice = By.textContains(instruction)
        openExpandedBundle(GROUP_NAME)
        val collapsed = checkNotNull(row(GROUP_NAME))
        assertNotNull("the collapsed conversation shows the instruction", collapsed.findObject(notice))

        expandCard(GROUP_NAME)
        val expanded = checkNotNull(row(GROUP_NAME))
        assertNotNull("the expanded conversation shows the instruction", expanded.findObject(notice))
        assertNotNull("the original unread message remains visible", expanded.findObject(By.textContains(body)))
        assertNotNull("Mark read can still be retried", actionRow(GROUP_NAME))
        capture("mark_read_unlock_instruction")

        device.pressHome()
        assertTrue("the shade closes", device.wait(Until.gone(By.text(GROUP_NAME)), WAIT_MS))
        assertTrue("the shade reopens", device.openNotification())
        assertTrue(device.wait(Until.hasObject(By.text(GROUP_NAME)), WAIT_MS))
        if (row(GROUP_NAME)?.findObject(notice) == null) expandBundle()
        assertNotNull("the same conversation still shows the instruction", row(GROUP_NAME)?.findObject(notice))
        assertTrue("the other chat is still active after reopening the shade", isCardActive(otherChatKey))
        assertNotNull("the other chat stays visible", row(DM_NAME))
    }

    /** Checks whether Android still holds the exact conversation card, regardless of shade layout. */
    private fun isCardActive(key: NotificationDismissalKey): Boolean {
        val cards = manager.activeNotifications
        return cards.any { it.tag == key.tag && it.id == key.id }
    }

    /**
     * Brand-new conversations: the very first card of a direct chat shows the peer in its circle and a group's shows
     * the group, in the heads-up, collapsed and expanded states, and a long first message keeps its picture. The
     * heads-up circle must be found, so a banner that never appeared fails instead of being skipped.
     */
    @Test
    fun brandNewConversationsFirstCardsDrawTheConversationIdentity() {
        val presenter = LocalNotificationPresenter(context).also { it.ensureChannels() }
        // Each fixture conversation is new, so these are the first cards they ever post, one write each.
        post(presenter, DM_GROUP, isDm = true, picture = solid(Color.RED), sender = solid(Color.RED), body = "first")
        val headsUp = capture("first_card_heads_up")
        // Sample the banner now, while the live hierarchy still describes it: once other cards post or the shade
        // opens, the same view ids resolve to other bounds and would sample the wrong part of this screenshot.
        val headsUpCircle = colorOf(headsUp, DM_NAME, "conversation_icon")
        post(presenter, GROUP, isDm = false, picture = solid(Color.BLUE), sender = solid(Color.GREEN), body = "first")
        post(presenter, LONG_GROUP, isDm = true, picture = solid(Color.MAGENTA), sender = null, body = LONG_BODY)

        device.openNotification()
        device.wait(Until.hasObject(By.text(DM_NAME)), WAIT_MS)
        // SystemUI first bundles the app's cards into one-line rows, where each conversation keeps its circle.
        val bundled = capture("first_card_bundled")
        assertColor("bundled direct-chat circle", Color.RED, colorOf(bundled, DM_NAME, "conversation_icon"))
        assertColor("bundled group circle", Color.BLUE, colorOf(bundled, GROUP_NAME, "conversation_icon"))
        expandBundle()
        val collapsed = capture("first_card_collapsed")
        assertColor("first direct-chat circle", Color.RED, colorOf(collapsed, DM_NAME, "conversation_icon"))
        assertColor("first group circle", Color.BLUE, colorOf(collapsed, GROUP_NAME, "conversation_icon"))
        assertColor("first long-message circle", Color.MAGENTA, colorOf(collapsed, LONG_NAME, "conversation_icon"))
        // assertColor fails when the circle was never resolved, so a missing heads-up cannot pass silently.
        assertColor("first heads-up circle", Color.RED, headsUpCircle)

        expandCard(DM_NAME)
        val expanded = capture("first_card_expanded")
        assertColor("expanded first direct-chat circle", Color.RED, colorOf(expanded, DM_NAME, "conversation_icon"))
        val appIcon = colorOf(expanded, LONG_NAME, "icon")
        assertNotNull("the long-message card draws its small app icon", appIcon)
        assertFalse("the small app icon is not the identity", close(Color.MAGENTA, checkNotNull(appIcon)))
    }

    /** A second message in the same conversation keeps the same picture in its circle. */
    @Test
    fun laterMessagesKeepTheConversationIdentity() {
        val presenter = LocalNotificationPresenter(context).also { it.ensureChannels() }
        post(presenter, DM_GROUP, isDm = true, picture = solid(Color.RED), sender = solid(Color.RED), body = "first")
        post(presenter, DM_GROUP, isDm = true, picture = solid(Color.RED), sender = solid(Color.RED), body = "second")

        device.openNotification()
        device.wait(Until.hasObject(By.text(DM_NAME)), WAIT_MS)
        val shade = capture("second_card_collapsed")
        assertColor("second direct-chat circle", Color.RED, colorOf(shade, DM_NAME, "conversation_icon"))
    }

    /**
     * #4719: a group card draws its group picture once, in the leading conversation circle. No second copy sits on
     * the trailing edge of the collapsed or the expanded card, where it would take width from the message.
     */
    @Test
    fun groupCardDrawsItsPictureOnlyInTheLeadingCircle() {
        postGroupBesideADirectChat(presenter(), GROUP, LONG_BODY)
        openExpandedBundle(GROUP_NAME)
        val collapsed = capture("group_card_collapsed")
        record("group collapsed", GROUP_NAME)
        assertColor("collapsed group circle", Color.BLUE, colorOf(collapsed, GROUP_NAME, "conversation_icon"))
        assertFalse("the collapsed card draws no trailing picture", drawsTrailingPicture(collapsed, GROUP_NAME))

        expandCard(GROUP_NAME)
        val expanded = capture("group_card_expanded")
        record("group expanded", GROUP_NAME)
        assertColor("expanded group circle", Color.BLUE, colorOf(expanded, GROUP_NAME, "conversation_icon"))
        assertFalse("the expanded card draws no trailing picture", drawsTrailingPicture(expanded, GROUP_NAME))
    }

    /**
     * #4719: when Android refuses the conversation shortcut, the group card falls back to the plain message template.
     * It still posts, and no group picture takes width from the message on its trailing edge.
     */
    @Test
    fun groupCardWithoutAShortcutDrawsNoTrailingPicture() {
        postGroupBesideADirectChat(presenter(refuseShortcuts = true), PLAIN_GROUP, LONG_BODY)
        openExpandedBundle(PLAIN_NAME)
        val collapsed = capture("group_card_no_shortcut_collapsed")
        record("no-shortcut collapsed", PLAIN_NAME)
        assertNull("a card without a shortcut is not a conversation", rowView(PLAIN_NAME, "conversation_icon"))
        assertFalse("the collapsed card draws no trailing picture", drawsTrailingPicture(collapsed, PLAIN_NAME))

        expandCard(PLAIN_NAME)
        val expanded = capture("group_card_no_shortcut_expanded")
        record("no-shortcut expanded", PLAIN_NAME)
        assertFalse("the expanded card draws no trailing picture", drawsTrailingPicture(expanded, PLAIN_NAME))
        assertNotNull("Reply stays on the expanded card", actionRow(PLAIN_NAME))
    }

    /**
     * #4720: with a long older message carried under a long newer one, the expanded card gives the newest message at
     * least as much height as the older one, and keeps Reply on the card.
     */
    @Test
    fun newestLongMessageKeepsTheMostRoomInAnExpandedStack() {
        assertNewestMessageKeepsTheMostRoom(presenter(), GROUP, "stacked_long")
    }

    /** #4720: the same stack keeps the newest message foremost when the card has no conversation shortcut. */
    @Test
    fun newestLongMessageKeepsTheMostRoomWithoutAShortcut() {
        assertNewestMessageKeepsTheMostRoom(presenter(refuseShortcuts = true), PLAIN_GROUP, "stacked_long_no_shortcut")
    }

    /** Posts a long older and a long newer group message, expands the card and compares the room each one drew. */
    private fun assertNewestMessageKeepsTheMostRoom(
        presenter: LocalNotificationPresenter,
        groupIdHex: String,
        captureName: String,
    ) {
        val title = names.getValue(groupIdHex)
        postGroupBesideADirectChat(presenter, groupIdHex, OLDER_BODY, NEWER_BODY)
        openExpandedBundle(title)
        capture("${captureName}_collapsed")
        record("$captureName collapsed", title)
        expandCard(title)
        capture("${captureName}_expanded")
        record("$captureName expanded", title)

        val lines = checkNotNull(row(title)).findObjects(By.res("android", "message_text"))
        val newest = lines.singleOrNull { it.text == NEWER_BODY }
        assertNotNull("the newest message is on the expanded card", newest)
        val older = lines.firstOrNull { it.text == OLDER_BODY }?.visibleBounds?.height() ?: 0
        val newestHeight = checkNotNull(newest).visibleBounds.height()
        assertTrue("newest message drew $newestHeight px under an older $older px", newestHeight >= older)
        assertNotNull("Reply stays on the expanded card", actionRow(title))
    }

    /**
     * The expanded card's action row. A tall card, as at a large font, leaves it below the screen, so the shade is
     * scrolled once to bring it up.
     */
    private fun actionRow(title: String): UiObject2? {
        val visible = rowView(title, "actions")
        if (visible != null) return visible
        val x = device.displayWidth / 2
        device.swipe(x, device.displayHeight * 3 / 4, x, device.displayHeight * 3 / 8, SWIPE_STEPS)
        device.waitForIdle()
        return rowView(title, "actions")
    }

    /** A production presenter, optionally with Android refusing every conversation shortcut it publishes. */
    private fun presenter(refuseShortcuts: Boolean = false): LocalNotificationPresenter {
        val presenter =
            if (refuseShortcuts) {
                LocalNotificationPresenter(context, shortcutPublisher = { error("shortcut refused") })
            } else {
                LocalNotificationPresenter(context)
            }
        return presenter.also { it.ensureChannels() }
    }

    /**
     * Posts a direct chat, so the app's cards bundle, then one message per body in the group [groupIdHex], which has a
     * blue group picture and a green member.
     */
    private fun postGroupBesideADirectChat(
        presenter: LocalNotificationPresenter,
        groupIdHex: String,
        vararg bodies: String,
    ) {
        post(presenter, DM_GROUP, isDm = true, picture = solid(Color.RED), sender = solid(Color.RED), body = "first")
        val group = solid(Color.BLUE)
        val member = solid(Color.GREEN)
        bodies.forEach { post(presenter, groupIdHex, isDm = false, picture = group, sender = member, body = it) }
    }

    /** Opens the shade and expands the app's bundle so the card titled [title] draws as its own collapsed card. */
    private fun openExpandedBundle(title: String) {
        device.openNotification()
        device.wait(Until.hasObject(By.text(title)), WAIT_MS)
        expandBundle()
    }

    /**
     * True when the blue group picture was drawn in the trailing half of the card titled [title]. SystemUI leaves the
     * trailing image view out of the accessibility tree, so this reads the pixels.
     */
    private fun drawsTrailingPicture(
        shot: Bitmap,
        title: String,
    ): Boolean {
        val bounds = checkNotNull(row(title)) { "$title is not on screen" }.visibleBounds
        var blue = 0
        for (x in bounds.centerX() until bounds.right.coerceAtMost(shot.width)) {
            for (y in bounds.top until bounds.bottom.coerceAtMost(shot.height)) {
                if (close(Color.BLUE, shot.getPixel(x, y))) blue++
            }
        }
        return blue >= MIN_PICTURE_PIXELS
    }

    /**
     * Expands the app's bundle, which SystemUI shows as one-line rows, so each conversation draws its own collapsed
     * card. Fails when the bundle cannot be expanded, rather than sampling the one-line rows again.
     */
    private fun expandBundle() {
        val expand = device.wait(Until.findObject(By.res("android", "expand_button")), WAIT_MS)
        assertNotNull("the app's bundled cards can be expanded", expand)
        checkNotNull(expand).click()
        device.waitForIdle()
        Thread.sleep(SETTLE_MS)
    }

    /** Expands the card titled [title] with its own expand button, which a swipe on the title can miss as a tap. */
    private fun expandCard(title: String) {
        val button = cardView(title, "expand_button")
        assertNotNull("the $title card can be expanded", button)
        checkNotNull(button).click()
        device.waitForIdle()
        Thread.sleep(SETTLE_MS)
    }

    /** Posts one message through the production presenter with ready pictures, as the first post supplies them. */
    @Suppress("LongParameterList") // Mirrors the presenter's picture inputs for one synthetic conversation.
    private fun post(
        presenter: LocalNotificationPresenter,
        groupIdHex: String,
        isDm: Boolean,
        picture: Bitmap?,
        sender: Bitmap?,
        body: String,
    ) {
        val name = names.getValue(groupIdHex)
        val update =
            notificationUpdate(
                groupIdHex = groupIdHex,
                isDm = isDm,
                groupName = name.takeUnless { isDm },
                messageIdHex = "$groupIdHex-${body.hashCode()}",
                sender = notificationUser(displayName = if (isDm) name else "Green Sender"),
                previewText = body,
            )
        val posted =
            runBlocking {
                presenter.show(
                    update,
                    conversationTitleOverride = name,
                    conversationAvatarBitmap = picture,
                    senderAvatarBitmap = sender,
                    shortNpub = { "npub" },
                )
            }
        assertTrue("$name must post", posted)
        device.waitForIdle()
        Thread.sleep(SETTLE_MS)
    }

    /** Saves the current screen for review and returns its pixels. */
    private fun capture(name: String): Bitmap {
        val shot = checkNotNull(instrumentation.uiAutomation.takeScreenshot()) { "screenshot unavailable" }
        val directory = File(context.getExternalFilesDir(null), "notification-identity").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, it) }
        return shot
    }

    /** The average color SystemUI drew in the named view of the card titled [title], or null when absent. */
    private fun colorOf(
        shot: Bitmap,
        title: String,
        viewId: String,
    ): Int? = cardView(title, viewId)?.let { averageColor(shot, it.visibleBounds) }

    /** The nearest view named [viewId] in the card titled [title], searching outward from its title, or null. */
    private fun cardView(
        title: String,
        viewId: String,
    ): UiObject2? {
        var node: UiObject2? = device.findObject(By.text(title))
        var view: UiObject2? = null
        var depth = 0
        while (node != null && view == null && depth < MAX_ROW_DEPTH) {
            view = node.findObject(By.res("android", viewId))
            node = node.parent
            depth++
        }
        return view
    }

    /** The notification row SystemUI drew for the card titled [title], or null when it is not on screen. */
    private fun row(title: String): UiObject2? {
        var node: UiObject2? = device.findObject(By.text(title))
        while (node != null && node.resourceName?.endsWith(ROW_ID) != true) {
            node = node.parent
        }
        return node
    }

    /** The platform view named [viewId] inside the card titled [title] only, never a neighbouring card's. */
    private fun rowView(
        title: String,
        viewId: String,
    ): UiObject2? = row(title)?.findObject(By.res("android", viewId))

    /** Logs where SystemUI drew the card's pictures, text and actions, as layout evidence beside the screenshots. */
    private fun record(
        state: String,
        title: String,
    ) {
        val card = row(title)
        val views = listOf("conversation_icon", "icon", "left_icon", "right_icon", "title", "actions")
        val drawn = views.joinToString { id -> "$id=${card?.findObject(By.res("android", id))?.visibleBounds}" }
        Log.i(PROBE_TAG, "$state row=${card?.visibleBounds} $drawn")
        card?.findObjects(By.res("android", "message_text"))?.forEach { line ->
            Log.i(PROBE_TAG, "$state message ${line.visibleBounds} chars=${line.text?.length} ${line.text?.take(24)}")
        }
    }

    /** Averages the central quarter of [bounds], away from the circle's anti-aliased edge. */
    private fun averageColor(
        shot: Bitmap,
        bounds: Rect,
    ): Int {
        val inset = Rect(bounds).apply { inset(width() / 4, height() / 4) }
        var red = 0L
        var green = 0L
        var blue = 0L
        var count = 0L
        for (x in inset.left until inset.right.coerceAtMost(shot.width)) {
            for (y in inset.top until inset.bottom.coerceAtMost(shot.height)) {
                val pixel = shot.getPixel(x, y)
                red += Color.red(pixel)
                green += Color.green(pixel)
                blue += Color.blue(pixel)
                count++
            }
        }
        check(count > 0) { "empty identity bounds $bounds" }
        return Color.rgb((red / count).toInt(), (green / count).toInt(), (blue / count).toInt())
    }

    /** Fails with the drawn color when the identity slot is missing or shows another picture. */
    private fun assertColor(
        what: String,
        expected: Int,
        actual: Int?,
    ) {
        assertNotNull("$what was not drawn", actual)
        assertTrue("$what drew #${Integer.toHexString(checkNotNull(actual))}", close(expected, actual))
    }

    /** Within a small tolerance per channel for SystemUI scaling and color filtering. */
    private fun close(
        expected: Int,
        actual: Int,
    ): Boolean =
        abs(Color.red(expected) - Color.red(actual)) <= TOLERANCE &&
            abs(Color.green(expected) - Color.green(actual)) <= TOLERANCE &&
            abs(Color.blue(expected) - Color.blue(actual)) <= TOLERANCE

    /** A single-color picture whose rendered pixels identify which image SystemUI drew. */
    private fun solid(color: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(PICTURE_PX, PICTURE_PX, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return bitmap
    }

    private companion object {
        const val ARG_ALLOW_SHADE_PROBE = "allowShadeProbe"
        const val DM_GROUP = "identity-dm"
        const val GROUP = "identity-group"
        const val LONG_GROUP = "identity-long"
        const val DM_NAME = "Ruby Identity"
        const val GROUP_NAME = "Blue Identity Group"
        const val LONG_NAME = "Magenta Identity"

        // Android keeps a published conversation shortcut cached, so the refused-shortcut cards use a conversation
        // that never had one.
        const val PLAIN_GROUP = "identity-plain-group"
        const val PLAIN_NAME = "Plain Identity Group"
        val names =
            mapOf(DM_GROUP to DM_NAME, GROUP to GROUP_NAME, LONG_GROUP to LONG_NAME, PLAIN_GROUP to PLAIN_NAME)
        val LONG_BODY = "A long message that crosses the expanded text threshold. ".repeat(6).trim()
        val OLDER_BODY = "Older unread context that came first in this conversation. ".repeat(8).trim()
        val NEWER_BODY = "Newest unread message that the reader needs to see now. ".repeat(8).trim()
        const val ROW_ID = ":id/expandableNotificationRow"
        const val PROBE_TAG = "WNShadeProbe"
        const val MIN_PICTURE_PIXELS = 400
        const val SWIPE_STEPS = 40
        const val WAIT_MS = 5_000L
        const val SETTLE_MS = 1_500L
        const val MAX_ROW_DEPTH = 10
        const val TOLERANCE = 48
        const val PICTURE_PX = 96
        const val PNG_QUALITY = 100
    }
}
