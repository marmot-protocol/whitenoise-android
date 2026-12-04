package dev.ipf.whitenoise.android.state

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.toBitmap
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.notifications.ConversationCardBarrier
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardTestHook
import dev.ipf.whitenoise.android.notifications.publishedShortcutIcon
import dev.ipf.whitenoise.android.ui.chats.AvatarScreenshotFixtures
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystem
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

/** API 30 platform-template baseline for the exact first card posted by the typed-update path. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "en-rUS-w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotificationFirstPostRemoteViewsScreenshotTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val originalTimeZone = TimeZone.getDefault()
    private lateinit var activityController: ActivityController<Activity>

    /** Clears process-global notification state before rendering the first card. */
    @Before
    fun setUp() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        check(SystemClock.setCurrentTimeMillis(System.currentTimeMillis()))
        activityController = Robolectric.buildActivity(Activity::class.java).setup()
        ConversationCardPostSynchronizer.testHook = null
        notificationManager().cancelAll()
        AvatarImageLoader.clear()
    }

    /** Releases the typed fixture and platform card after every capture attempt. */
    @After
    fun tearDown() {
        ConversationCardPostSynchronizer.testHook = null
        notificationManager().cancelAll()
        AvatarImageLoader.clear()
        if (::activityController.isInitialized) activityController.pause().stop().destroy()
        TimeZone.setDefault(originalTimeZone)
    }

    /** Captures resolved sender and strong-Markdown text from the sole API 30 platform write. */
    @Test
    fun resolvedFirstPostRendersInThePlatformNotificationTemplate() = captureFirstPost(cachedAvatar = false)

    /** Pins the ready-local image on first publication, alongside the stable monogram baseline. */
    @Test
    fun cachedAvatarRendersOnTheFirstPlatformCard() = captureFirstPost(cachedAvatar = true)

    /** Covers a ready group image, published in the shortcut before the post and never drawn beside the message. */
    @Test
    fun cachedGroupAvatarRendersOnTheFirstPlatformCard() = captureFirstPost(cachedAvatar = true, isDm = false)

    /** A stored DM still uses the existing single-peer template when the notification reports a group. */
    @Test
    fun longFirstMessageRendersInTheConversationTemplate() {
        captureFirstPost(cachedAvatar = true, longBody = true, reportedAsGroup = true)
    }

    /** A long first group message keeps the full width, with the member's picture on its row and no trailing one. */
    @Test
    fun longFirstGroupMessageRendersInTheConversationTemplate() =
        captureFirstPost(
            cachedAvatar = true,
            isDm = false,
            longBody = true,
        )

    /** #3635, #4719: the member's picture keeps its row and no group picture trails the text in the dark theme. */
    @Test
    @Config(qualifiers = "en-rUS-w360dp-h800dp-night-xhdpi")
    fun groupPicturesKeepTheirSlotsInTheDarkTheme() =
        captureFirstPost(
            cachedAvatar = true,
            isDm = false,
            snapshotPath = GROUP_DARK_SNAPSHOT_PATH,
        )

    /**
     * #3635, #4719: the member's picture keeps its row and no group picture trails the text at a 200% font.
     * Robolectric lays these platform templates out left to right even under an RTL configuration, so right to left
     * stays a manual check (NTF-042).
     */
    @Test
    fun groupPicturesKeepTheirSlotsAtALargeFont() {
        RuntimeEnvironment.setFontScale(2.0f)
        restartActivity()
        captureFirstPost(cachedAvatar = true, isDm = false, snapshotPath = GROUP_LARGE_SNAPSHOT_PATH)
    }

    /** Exercises the same typed first-post path for ready-image and intentional-monogram rendering. */
    private fun captureFirstPost(
        cachedAvatar: Boolean,
        isDm: Boolean = true,
        longBody: Boolean = false,
        snapshotPath: String = snapshotPath(cachedAvatar, isDm, longBody),
        reportedAsGroup: Boolean = false,
    ) = runBlocking {
        val writes = AtomicInteger(0)
        val events = CopyOnWriteArrayList<NotificationFirstPostTimingEvent>()
        ConversationCardPostSynchronizer.testHook = writeCounter(writes)
        val preview =
            if (longBody) {
                "Resolved first draw " + "Long message text. ".repeat(30).trim()
            } else {
                "**Resolved first draw**"
            }
        val fixture =
            NotificationBootstrapTestFixture(
                context = context,
                previewText = preview,
                isDm = isDm && !reportedAsGroup,
                chatListRows =
                    if (reportedAsGroup) {
                        val row = notificationChatListRow()
                        listOf(row.copy(groupIdHex = "group-a", conversationKind = ChatConversationKindFfi.DIRECT))
                    } else {
                        emptyList()
                    },
                accounts = listOf(AccountSummaryFfi("account-a", "self", true, false, false, true, false)),
                notificationUsersHaveDisplayNames = false,
                localDisplayName = null,
                senderPictureUrl = AVATAR_URL.takeIf { cachedAvatar },
                delayFirstNotificationDispatchAfterRuntimeStart = true,
                notificationFirstPostTimingObserver = events::add,
                // Render with one controlled Android looper, not a race against an IO worker.
                notificationDispatcher = Dispatchers.Main.immediate,
            )
        fixture.appState.applyAccountSwitchProfileSeed(
            AccountSwitchProfileSeed(
                accountIdHex = fixture.update.sender.accountIdHex,
                profile = null,
                displayName = "Alice",
                avatarUrl = null,
            ),
        )
        var chats: ChatsController? = null
        try {
            val notification =
                awaitResolvedFirstNotification(fixture, writes, events) {
                    if (cachedAvatar) {
                        AvatarImageLoader.putCached(AVATAR_URL, AvatarScreenshotFixtures.distinctAvatarBitmap())
                    }
                    if (!isDm) {
                        chats = attachReadyGroup(fixture)
                    }
                }
            assertFirstPostTemplate(notification, preview, isDm).captureRoboImage(snapshotPath)
        } finally {
            fixture.appState.attachChatsController(null)
            chats?.onCleared()
            fixture.close()
        }
    }

    /** The baseline a light, left-to-right capture of this card shape is compared with. */
    private fun snapshotPath(
        cachedAvatar: Boolean,
        isDm: Boolean,
        longBody: Boolean,
    ): String =
        when {
            longBody && !isDm -> LONG_GROUP_SNAPSHOT_PATH
            longBody -> LONG_DM_SNAPSHOT_PATH
            !isDm -> GROUP_AVATAR_SNAPSHOT_PATH
            cachedAvatar -> AVATAR_SNAPSHOT_PATH
            else -> SNAPSHOT_PATH
        }

    /** Rebuilds the rendering activity so it takes a configuration the test changed, such as its font scale. */
    private fun restartActivity() {
        activityController.pause().stop().destroy()
        activityController = Robolectric.buildActivity(Activity::class.java).setup()
    }

    /**
     * Checks the resolved payload and visible sender/body before capturing the platform template. A group card leaves
     * the group's picture to its conversation shortcut (#4719) and shows the member's picture on the member's row
     * (#3635). This plain template has no conversation circle, so the capture pins that no picture trails the text.
     */
    private fun assertFirstPostTemplate(
        notification: Notification,
        preview: String,
        isDm: Boolean,
    ): View {
        val style = checkNotNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification))
        assertEquals(!isDm, style.isGroupConversation)
        if (!isDm) {
            assertNull("a group card carries no second picture", notification.getLargeIcon())
            val shortcut = publishedShortcutIcon(context, checkNotNull(notification.shortcutId))
            assertEquals("the group's own picture, in its shortcut", Color.BLUE, pixel(shortcut))
            val member = style.messages.last().person
            assertEquals("the member's own picture on their row", Color.RED, pixel(member?.icon?.toIcon(context)))
        } else {
            assertEquals(null, style.conversationTitle)
        }
        val body = notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertEquals(preview.replace("**", ""), body)
        assertFalse(body.contains("**"))

        val card = renderPlatformTemplate(notification)
        val visibleText = card.descendantText()
        assertTrue(visibleText.any { "Alice" in it })
        assertTrue(visibleText.any { "Resolved first draw" in it })
        assertFalse(visibleText.any(YEAR_OFFSET::containsMatchIn))
        return card
    }

    /** The top-left pixel of [icon], or 0 when there is none. */
    private fun pixel(icon: Icon?): Int = icon?.loadDrawable(context)?.toBitmap()?.getPixel(0, 0) ?: 0

    /**
     * Supplies a real owner-bound group projection with its decoded avatar already cached. The group's picture differs
     * from its member's, so neither can stand in for the other unnoticed.
     */
    private fun attachReadyGroup(fixture: NotificationBootstrapTestFixture): ChatsController =
        ChatsController(
            fixture.appState,
            fixture.update.accountRef,
            memberSnapshotLoader = { _, _ -> emptyList() },
        ).also { chats ->
            AvatarImageLoader.putCached(GROUP_PICTURE_URL, AvatarScreenshotFixtures.distinctAvatarBitmap(Color.BLUE))
            chats.setChatListVisible(false)
            chats.applyChatListRow(
                notificationChatListRow().copy(groupIdHex = "group-a", avatarUrl = GROUP_PICTURE_URL),
            )
            chats.setChatListVisible(true)
            fixture.appState.attachChatsController(chats)
        }

    /** Drives the typed path to one resolved platform write under a controlled rendering clock. */
    private suspend fun awaitResolvedFirstNotification(
        fixture: NotificationBootstrapTestFixture,
        writes: AtomicInteger,
        events: List<NotificationFirstPostTimingEvent>,
        beforeDispatch: () -> Unit = {},
    ): Notification {
        fixture.bootstrap()
        // Keep one-time parser/FFI class loading outside this rendering setup.
        fixture.appState.parseMarkdownOrEmpty("**parser warm-up**")
        beforeDispatch()
        fixture.releaseNotificationDispatch()
        // Rendering resolves before the deadline by construction. Deadline and IO fallback
        // behaviour are covered by NotificationFirstPostContentCoordinatorTest and
        // NotificationFirstPostIntegrationTest. After resolution, advance time for the platform pacer.
        withTimeout(WRITE_AWAIT_TIMEOUT_MS) {
            while (events.none { it.stage == NotificationFirstPostTimingStage.ContentComplete }) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(1L)
            }
        }
        fixture.awaitNotificationPosted()
        withTimeout(WRITE_AWAIT_TIMEOUT_MS) {
            while (writes.get() < 1) delay(1L)
        }
        delay(100L)

        val content = events.single { it.stage == NotificationFirstPostTimingStage.ContentComplete }
        val resolutionTrace =
            "timing=$events, timelineReads=${fixture.notificationTimelineCalls.get()}, " +
                "markdownReads=${fixture.markdownParseCalls.get()}"
        assertEquals(resolutionTrace, "resolved_before_deadline", content.outcome)
        assertTrue(content.stageElapsedMillis in 0L..FIRST_POST_CONTENT_DEADLINE_MS)
        assertEquals(1, writes.get())

        return activeNotification().also(::assertAlignedHeaderClock)
    }

    /** Checks the real post timestamp before aligning the paused framework clock for rendering. */
    private fun assertAlignedHeaderClock(notification: Notification) {
        val hostWallTimeMs = System.currentTimeMillis()
        assertTrue(
            "notification.when=${notification.`when`}, hostWall=$hostWallTimeMs",
            abs(notification.`when` - hostWallTimeMs) < ONE_MINUTE_MS,
        )
        // Only framework code sees Robolectric's paused wall clock. Align it
        // after the first-write assertions, without rewriting the actual post.
        check(SystemClock.setCurrentTimeMillis(hostWallTimeMs))
        assertEquals(hostWallTimeMs, ShadowSystem.currentTimeMillis())
    }

    /** Counts only completed platform writes for the issue fixture's conversation card. */
    private fun writeCounter(writes: AtomicInteger): ConversationCardTestHook =
        object : ConversationCardTestHook {
            override fun onBarrier(
                op: ConversationCardOp,
                barrier: ConversationCardBarrier,
                notificationTag: String,
                notificationId: Int,
            ) {
                if (op == ConversationCardOp.SHOW_NOTIFY && barrier == ConversationCardBarrier.AFTER_WRITE) {
                    writes.incrementAndGet()
                }
            }
        }

    /**
     * Recovers and lays out Android's real API 30 notification RemoteViews on a light shade surface, or a dark one in
     * the dark theme.
     */
    private fun renderPlatformTemplate(notification: Notification): View {
        val activity = activityController.get()
        val nightMode = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val night = nightMode == Configuration.UI_MODE_NIGHT_YES
        val parent = FrameLayout(activity).apply { setBackgroundColor(if (night) DARK_SHADE else Color.WHITE) }
        activity.setContentView(parent)
        val remoteViews = Notification.Builder.recoverBuilder(activity, notification).createContentView()
        val card = remoteViews.apply(activity, parent)
        parent.addView(
            card,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        val density = context.resources.displayMetrics.density
        parent.measure(
            View.MeasureSpec.makeMeasureSpec((360f * density).roundToInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((240f * density).roundToInt(), View.MeasureSpec.AT_MOST),
        )
        parent.layout(0, 0, parent.measuredWidth, parent.measuredHeight)
        return card
    }

    /** Collects rendered platform TextViews without relying on private framework resource ids. */
    private fun View.descendantText(): List<String> =
        buildList {
            if (this@descendantText.visibility != View.VISIBLE) return@buildList
            if (this@descendantText is TextView) add(this@descendantText.text.toString())
            if (this@descendantText is ViewGroup) {
                repeat(this@descendantText.childCount) { index ->
                    addAll(this@descendantText.getChildAt(index).descendantText())
                }
            }
        }

    /** Returns the sole active card for the deterministic issue fixture. */
    private fun activeNotification(): Notification =
        notificationManager()
            .activeNotifications
            .single { it.tag == "account-a|group-a" }
            .notification

    /** Retrieves the process-local platform manager used by Robolectric. */
    private fun notificationManager(): NotificationManager = context.getSystemService(NotificationManager::class.java)

    private companion object {
        /**
         * How long the wait for the first write may take before it is called a failure.
         *
         * The loop spins until the write lands, so this is a deadline for giving up rather than a
         * claim about how fast rendering should be. Five seconds of wall clock was enough on a
         * developer machine and not on a loaded CI runner, where this timed out on unrelated pull
         * requests and on master. Matches the fixture's own await deadline.
         */
        const val WRITE_AWAIT_TIMEOUT_MS = 60_000L
        const val LONG_DM_SNAPSHOT_PATH = "src/test/snapshots/notification_first_post_long_dm_api30.png"
        const val LONG_GROUP_SNAPSHOT_PATH = "src/test/snapshots/notification_first_post_long_group_api30.png"
        const val SNAPSHOT_PATH = "src/test/snapshots/notification_first_post_remote_views_api30.png"
        const val AVATAR_SNAPSHOT_PATH = "src/test/snapshots/notification_first_post_cached_avatar_api30.png"
        const val GROUP_AVATAR_SNAPSHOT_PATH = "src/test/snapshots/notification_first_post_group_avatar_api30.png"
        const val GROUP_DARK_SNAPSHOT_PATH = "src/test/snapshots/notification_first_post_group_dark_api30.png"
        const val GROUP_LARGE_SNAPSHOT_PATH = "src/test/snapshots/notification_first_post_group_large_font_api30.png"
        val DARK_SHADE = Color.rgb(32, 33, 36)
        const val AVATAR_URL = "https://profiles.example/first-card.png"
        const val GROUP_PICTURE_URL = "https://profiles.example/first-card-group.png"
        const val FIRST_POST_CONTENT_DEADLINE_MS = 100L
        const val ONE_MINUTE_MS = 60_000L
        val YEAR_OFFSET = Regex("\\b\\d+y\\b")
    }
}
