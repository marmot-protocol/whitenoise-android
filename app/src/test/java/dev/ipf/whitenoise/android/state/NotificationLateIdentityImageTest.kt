package dev.ipf.whitenoise.android.state

import android.app.Application
import android.app.Notification
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.Looper
import androidx.core.graphics.drawable.toBitmap
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.EXTRA_CONTENT_REDACTED
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import dev.ipf.whitenoise.android.notifications.NotificationPreviewPreferences
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.notifications.setAppLockScreenVisibleForTest
import dev.ipf.whitenoise.android.notifications.setEnabled
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val ACCOUNT_REF = "account-a"
private const val GROUP_ID = "group-a"

/** #3311: a cold sender picture later rewrites the same live card once, silently, unless dismissed or locked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [FirstPostRecordingNotificationManager::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotificationLateIdentityImageTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val cardKey = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT_REF, GROUP_ID)
    private val posts get() = FirstPostRecordingNotificationManager.posts

    @Before
    fun setUp() {
        context.grantPostNotificationsPermission()
        context.notifManager().cancel(cardKey.tag, cardKey.id)
        posts.clear()
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
    }

    @After
    fun tearDown() {
        ConversationCardPostSynchronizer.testHook = null
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
        context.notifManager().cancel(cardKey.tag, cardKey.id)
        runBlocking { NotificationPreviewPreferences.setEnabled(context, true) }
    }

    @Test
    fun latePictureSilentlyRewritesTheSameLiveCard() =
        runBlocking {
            withColdPicture { _, release ->
                val before = posts.size
                val first = posts.last()
                assertNotEquals("the first card shows the lettered circle", Color.MAGENTA, identityPixel(first))
                release()
                awaitMainLooper(FIXTURE_WAIT_MS) { posts.size >= before + 1 }
                settle()
                assertEquals("one rewrite, no more", before + 1, posts.size)
                val rewritten = posts.last()
                assertTrue("no second alert", rewritten.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
                assertEquals(Color.MAGENTA, identityPixel(rewritten))
                assertEquals(Color.MAGENTA, senderPixel(rewritten))
                assertEquals(first.`when`, rewritten.`when`)
                assertEquals(first.messagingTexts(), rewritten.messagingTexts())
                assertEquals(Color.MAGENTA, identityPixel(checkNotNull(liveCard())))
                assertEquals(Color.MAGENTA, shortcutIconPixel())
            }
        }

    @Test
    fun dismissedCardIsNotRewrittenByALatePicture() =
        runBlocking {
            withColdPicture { fixture, release ->
                val before = posts.size
                fixture.appState.dismissConversationNotifications(ACCOUNT_REF, GROUP_ID)
                release()
                awaitPictureThenSettle()
                assertEquals(before, posts.size)
                assertNull(liveCard())
            }
        }

    @Test
    fun readCardIsNotRewrittenByALatePicture() =
        runBlocking {
            withColdPicture(messageIdHex = MESSAGE_ID_HEX) { fixture, release ->
                val before = posts.size
                assertTrue(fixture.appState.markNotificationMessageRead(ACCOUNT_REF, GROUP_ID, MESSAGE_ID_HEX))
                LocalNotificationPresenter(context).dismissActionNotificationAndOlderSiblings(
                    notificationTag = cardKey.tag,
                    notificationId = cardKey.id,
                    actedMessageIdHex = MESSAGE_ID_HEX,
                    accountRef = ACCOUNT_REF,
                    groupIdHex = GROUP_ID,
                    sinceMs = System.currentTimeMillis(),
                )
                release()
                awaitPictureThenSettle()
                assertEquals(before, posts.size)
                assertNull(liveCard())
            }
        }

    @Test
    fun accountSwitchAtTheWriteStopsTheRewrite() {
        assertRewriteStoppedAtLock { fixture -> onMain { fixture.appState.clearCrossAccountCachesForTest() } }
    }

    @Test
    fun appLockAtTheWriteStopsTheRewrite() {
        assertRewriteStoppedAtLock { fixture -> fixture.appState.setAppLockScreenVisibleForTest(true) }
    }

    @Test
    fun appLockWhileThePictureLoadsStopsTheRewrite() =
        runBlocking {
            withColdPicture { fixture, release ->
                val before = posts.size
                fixture.appState.setAppLockScreenVisibleForTest(true)
                release()
                awaitPictureThenSettle()
                fixture.appState.setAppLockScreenVisibleForTest(false)
                settle()
                assertEquals(before, posts.size)
                assertTrue("no write carried the picture", posts.none(::showsLatePicture))
            }
        }

    @Test
    fun hiddenPreviewCardIsNeverGivenAPicture() =
        runBlocking {
            assertTrue(NotificationPreviewPreferences.setEnabled(context, false))
            val release = CountDownLatch(1)
            val fixture = coldPictureFixture(release)
            try {
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
                assertTrue(NotificationPreviewPreferences.setEnabled(context, true))
                release.countDown()
                settle()
                val card = checkNotNull(liveCard())
                assertTrue(card.extras.getBoolean(NotificationPreviewPreferences.EXTRA_HIDDEN))
                assertTrue("the hidden card is redacted", card.extras.getBoolean(EXTRA_CONTENT_REDACTED))
                assertNull(card.getLargeIcon())
                assertTrue("no write carried the picture", posts.none(::showsLatePicture))
            } finally {
                release.countDown()
                fixture.close()
            }
        }

    private fun assertRewriteStoppedAtLock(atLock: (NotificationBootstrapTestFixture) -> Unit) =
        runBlocking {
            withColdPicture { fixture, release ->
                val rewriteDone = atTheRewriteLock { atLock(fixture) }
                val before = posts.size
                release()
                awaitMainLooperLatch(rewriteDone, FIXTURE_WAIT_MS)
                settle()
                assertEquals(before, posts.size)
                assertNotEquals(Color.MAGENTA, identityPixel(checkNotNull(liveCard())))
            }
        }

    private suspend fun withColdPicture(
        messageIdHex: String = "message-a",
        block: suspend (NotificationBootstrapTestFixture, () -> Unit) -> Unit,
    ) {
        val release = CountDownLatch(1)
        val fetchStarted = CountDownLatch(1)
        val fixture = coldPictureFixture(release, fetchStarted, messageIdHex)
        try {
            fixture.bootstrap()
            fixture.awaitNotificationPosted()
            awaitMainLooperLatch(fetchStarted, FIXTURE_WAIT_MS)
            block(fixture) { release.countDown() }
        } finally {
            release.countDown()
            fixture.close()
        }
    }

    private fun coldPictureFixture(
        release: CountDownLatch,
        fetchStarted: CountDownLatch = CountDownLatch(1),
        messageIdHex: String = "message-a",
    ): NotificationBootstrapTestFixture {
        val png = solidColorPng(Color.MAGENTA)
        return NotificationBootstrapTestFixture(
            context = context,
            isDm = true,
            senderPictureUrl = AVATAR_URL,
            messageIdHex = messageIdHex,
            profileImageDownload = { _, _ ->
                fetchStarted.countDown()
                release.await(FIXTURE_WAIT_SECONDS, TimeUnit.SECONDS)
                png
            },
        )
    }

    private fun atTheRewriteLock(action: () -> Unit): CountDownLatch {
        val reached = CountDownLatch(1)
        val done = CountDownLatch(1)
        ConversationCardPostSynchronizer.testHook =
            conversationCardHook(
                onAwaitingLock = { op, _, _ ->
                    if (op == ConversationCardOp.SHOW_ENRICH && reached.count > 0L) {
                        action()
                        reached.countDown()
                    }
                },
                onLockReleased = { op, _, _ ->
                    if (op == ConversationCardOp.SHOW_ENRICH && reached.count == 0L) done.countDown()
                },
            )
        return done
    }

    private fun onMain(action: () -> Unit) {
        val done = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            action()
            done.countDown()
        }
        check(done.await(FIXTURE_WAIT_SECONDS, TimeUnit.SECONDS)) { "main looper did not run the action" }
    }

    private suspend fun awaitPictureThenSettle() {
        awaitMainLooper(FIXTURE_WAIT_MS) { AvatarImageLoader.peekBitmap(AVATAR_URL) != null }
        settle()
    }

    private suspend fun settle() {
        val until = System.currentTimeMillis() + SETTLE_MS
        while (System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
            delay(1L)
        }
    }

    private fun liveCard(): Notification? = context.notifManager().activeCardFor(cardKey.tag, cardKey.id)

    private fun iconPixel(icon: Icon): Int = checkNotNull(icon.loadDrawable(context)).toBitmap().getPixel(0, 0)

    private fun identityPixel(card: Notification): Int {
        val icon = checkNotNull(card.getLargeIcon()) { "no identity picture" }
        return iconPixel(icon)
    }

    private fun showsLatePicture(card: Notification): Boolean = card.getLargeIcon()?.let(::iconPixel) == Color.MAGENTA

    private fun senderPixel(card: Notification): Int {
        val icon =
            checkNotNull(
                card
                    .messagingStyle()
                    .messages
                    .last()
                    .person
                    ?.icon,
            ) { "no sender picture" }
        return checkNotNull(icon.loadDrawable(context)).toBitmap().getPixel(0, 0)
    }

    private fun shortcutIconPixel(): Int {
        val id = checkNotNull(conversationShortcutId(ACCOUNT_REF, GROUP_ID))
        val shortcut = context.getSystemService(ShortcutManager::class.java).dynamicShortcuts.single { it.id == id }
        return iconPixel(ShortcutInfo::class.java.getMethod("getIcon").invoke(shortcut) as Icon)
    }

    private companion object {
        const val AVATAR_URL = "https://profiles.example/alice.png"
        val MESSAGE_ID_HEX = "ab".repeat(32)
        const val FIXTURE_WAIT_SECONDS = 10L
        const val FIXTURE_WAIT_MS = 30_000L
        const val SETTLE_MS = 500L
    }
}
