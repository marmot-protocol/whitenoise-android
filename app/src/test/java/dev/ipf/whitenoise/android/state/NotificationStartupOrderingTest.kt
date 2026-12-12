package dev.ipf.whitenoise.android.state

import android.app.Application
import android.app.Notification
import androidx.core.app.NotificationCompat
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.notifications.ConversationCardBarrier
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.setAppLockScreenVisibleForTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationStartupOrderingTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    @Test
    fun coldBootstrapAttachesReceiverBeforeFirstPostStartFfiWork() =
        runBlocking {
            NotificationBootstrapTestFixture(context).use { fixture ->
                fixture.bootstrap()
                fixture.awaitUpdateConsumed()
                assertTrue(fixture.receiverWasAttachedAtPostStartEmission)
                assertTrue(fixture.appState.phase is AppPhase.Onboarding)
            }
        }

    @Test
    fun coldGroupFirstPostUsesKnownLocalNameWithoutCanonicalNpubFfiWork() =
        runBlocking {
            context.grantPostNotificationsPermission()
            NotificationBootstrapTestFixture(context, notificationUsersHaveDisplayNames = false).use { fixture ->
                withFirstCardEnrichmentBlocked {
                    fixture.bootstrap()
                    fixture.awaitNotificationPosted()
                    val style = fixture.activeNotification().messagingStyle()
                    assertEquals("Alice", style.latestSenderName())
                    assertEquals("General", style.conversationTitle?.toString())
                }
                assertEquals(
                    "the first complete card must use cached or deterministic identity text",
                    0,
                    fixture.npubCalls.get(),
                )
            }
        }

    @Test
    fun fastLocalContentIsCompleteOnTheOnlyFirstDrawWrite() =
        runBlocking {
            context.grantPostNotificationsPermission()
            val accounts = listOf(stateBAccount("account-a", "self"), stateBAccount("account-b", "other-self"))
            NotificationBootstrapTestFixture(
                context = context,
                notificationUsersHaveDisplayNames = false,
                notificationReceiverHasDisplayName = true,
                previewText = "**ready on first draw**",
                accounts = accounts,
                groupMemberAccountRefs = setOf("account-b"),
            ).use { fixture ->
                withCardWriteCount { writes ->
                    fixture.bootstrap()
                    fixture.awaitNotificationPosted()
                    awaitWrites(writes, expected = 1)
                    delay(250L)
                    val notification = fixture.activeNotification()
                    val style = notification.messagingStyle()
                    assertEquals("Alice", style.latestSenderName())
                    assertEquals("General", style.conversationTitle?.toString())
                    assertEquals("ready on first draw", notification.messagingTexts().single())
                    assertEquals("Alice", notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString())
                    assertTrue(fixture.markdownParseCalls.get() >= 1)
                    assertEquals(1, writes.get())
                }
            }
        }

    @Test
    fun timedOutContentThatRendersLikeItsFallbackDoesNotRewriteTheCard() =
        runBlocking {
            withHeldDisplayName("already final", usersHaveDisplayNames = true) { fixture, release, writes ->
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
                awaitWrites(writes, expected = 1)
                assertEquals("already final", fixture.singleMessageText())
                assertEquals(1, writes.get())
                release.countDown()
                fixture.awaitSenderDisplayNameCalls(expected = 2)
                fixture.awaitNotificationEnrichmentAttempt()
                assertEquals("already final", fixture.singleMessageText())
                assertEquals(1, writes.get())
            }
        }

    @Test
    fun fastLocalMentionNeverStartsProfileHydrationBeforeTheFirstWrite() =
        runBlocking {
            context.grantPostNotificationsPermission()
            val mentionNpub = "npub1" + "z".repeat(58)
            val mentionHex = "f".repeat(64)
            withCardWriteCount { writes ->
                val refreshRequest = CompletableDeferred<String>()
                val writesAtRefresh = AtomicInteger(-1)
                NotificationBootstrapTestFixture(
                    context = context,
                    previewText = "hello mention",
                    accountIdHexResolver = { ref -> mentionHex.takeIf { ref == mentionNpub } },
                    markdownDocumentFactory = {
                        singleParagraphMarkdown(MarkdownInlineFfi.Text("hello "), npubMentionInline(mentionNpub))
                    },
                    onDisplayName = { _, id -> "Alice".takeUnless { id == mentionHex } },
                    profileRefreshRequest = { id ->
                        if (id == mentionHex) {
                            writesAtRefresh.set(writes.get())
                            refreshRequest.complete(id)
                        }
                    },
                ).use { fixture ->
                    fixture.bootstrap()
                    fixture.awaitNotificationPosted()
                    awaitWrites(writes, expected = 1)
                    withTimeoutOrNull(500L) { refreshRequest.await() }
                    assertTrue(writesAtRefresh.get() == -1 || writesAtRefresh.get() >= 1)
                    assertEquals(1, writes.get())
                }
            }
        }

    @Test
    fun timedOutLocalContentPostsFallbackThenOneSilentMatchingCorrection() =
        runBlocking {
            withHeldDisplayName("**resolved after fallback**", false) { fixture, release, writes ->
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
                val fallback = fixture.activeNotification()
                assertEquals(
                    "**resolved after fallback**",
                    fallback.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
                )
                assertEquals(0, fallback.flags and Notification.FLAG_ONLY_ALERT_ONCE)
                release.countDown()
                fixture.awaitNotificationBody("resolved after fallback")
                awaitWrites(writes, expected = 2)
                val corrected = fixture.activeNotification()
                assertTrue(corrected.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
                assertEquals(2, writes.get())
                assertEquals(listOf("resolved after fallback"), corrected.messagingTexts())
                assertEquals("Alice", corrected.messagingStyle().latestSenderName())
            }
        }

    @Test
    fun lifecycleEpochChangeAtTheFinalWriteBoundaryRejectsLateCorrection() =
        runBlocking {
            assertLateCorrectionRejected {
                it.appState.setAppInForeground(foreground = true, dismissRetainedVisibleConversation = false)
            }
        }

    @Test
    fun notificationPolicyChangeAtTheFinalWriteBoundaryRejectsLateCorrection() =
        runBlocking {
            assertLateCorrectionRejected {
                it.appState.setConversationNotifyForMode(it.update.groupIdHex, ChatNotifyMode.MENTIONS_ONLY)
            }
        }

    @Test
    fun appLockAtTheFinalWriteBoundaryRejectsUnredactedLateCorrection() =
        runBlocking { assertLateCorrectionRejected { it.appState.setAppLockScreenVisibleForTest(true) } }

    @Test
    fun accountTeardownAtTheFinalWriteBoundaryRejectsLateCorrection() =
        runBlocking {
            assertLateCorrectionRejected { it.appState.networkNotificationRecoverySuppressed = true }
        }

    @Test
    fun accountCacheLifetimeChangeAtTheFinalWriteBoundaryRejectsLateCorrection() =
        runBlocking { assertLateCorrectionRejected { it.appState.clearCrossAccountCachesForTest() } }

    @Test
    fun newerTypedUpdateRegisteredAtTheFinalWriteBoundaryRejectsOldCorrection() {
        runBlocking { assertNewerTypedUpdateRejectsOldCorrection(context) }
    }

    @Test
    fun contactNicknameFirstPostBypassesProfileBindingRead() =
        runBlocking {
            context.grantPostNotificationsPermission()
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    notificationUsersHaveDisplayNames = false,
                    localDisplayName = null,
                    delayFirstNotificationDispatchAfterRuntimeStart = true,
                    accounts = listOf(stateBAccount("account-a", "self")),
                )
            val senderIdHex = fixture.update.sender.accountIdHex
            try {
                fixture.bootstrap()
                fixture.appState.setContactNickname(senderIdHex, "Alice (work)")
                withFirstCardEnrichmentBlocked {
                    fixture.releaseNotificationDispatch()
                    fixture.awaitNotificationPosted()
                    assertEquals("Alice (work)", fixture.activeNotification().messagingStyle().latestSenderName())
                }
                assertEquals(0, fixture.senderDisplayNameCalls.get())
            } finally {
                fixture.appState.setContactNickname(senderIdHex, "")
                fixture.close()
            }
        }

    @Test
    fun warmDmFirstPostUsesKnownLocalNameAndDmTitle() =
        withWarmDelayedFirstPost(isDm = true, afterUnblock = { assertEquals(0, it.npubCalls.get()) }) { fixture ->
            val notification = fixture.activeNotification()
            val style = notification.messagingStyle()
            assertEquals("Alice", style.latestSenderName())
            assertEquals("Alice", notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            assertEquals(null, style.conversationTitle)
        }

    @Test
    fun trulyUnresolvedFirstPostUsesWarmShortNpubFallback() =
        withWarmDelayedFirstPost(localDisplayName = null) { fixture ->
            assertEquals(
                IdentityFormatter.short("npub1coldidentityfallback", prefix = 10, suffix = 8),
                fixture.activeNotification().messagingStyle().latestSenderName(),
            )
        }

    @Test
    fun coldBootstrapHasNoPostStartListenerDispatchGap() =
        runBlocking {
            NotificationBootstrapTestFixture(context, delayFirstNotificationDispatchAfterRuntimeStart = true).use {
                it.bootstrap()
                assertTrue(
                    "the first subscription attempt must begin without a post-start dispatcher hop",
                    it.receiverWasAttachedAtPostStartEmission,
                )
            }
        }

    @Test
    fun subscriptionFailureIsBoundedAndTheSameRuntimeCanRecover() =
        runBlocking {
            NotificationBootstrapTestFixture(
                context = context,
                initiallyFailSubscriptions = true,
                receiverTimeoutMillis = 25L,
            ).use { fixture ->
                fixture.bootstrap()
                fixture.assertOnboardingAfterSingleStart()
                assertTrue(fixture.subscriptionCalls.get() >= 1)
                fixture.allowSubscriptions(recoveryTimeoutMillis = 2_000L)
                fixture.ensureNotificationRuntimeStarted()
                fixture.assertOnboardingAfterSingleStart()
            }
        }

    @Test
    fun synchronousSubscriptionSetupCannotEscapeStartupTimeout() =
        runBlocking {
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    initiallyBlockSubscriptionsSynchronously = true,
                    receiverTimeoutMillis = 25L,
                )
            val bootstrap = async(start = CoroutineStart.UNDISPATCHED) { fixture.bootstrap() }
            try {
                val bounded =
                    withTimeoutOrNull(2_000L) {
                        bootstrap.join()
                        true
                    } ?: false
                assertTrue("bootstrap must remain bounded while native subscription setup blocks", bounded)
                fixture.assertOnboardingAfterSingleStart(expectedSubscriptions = 1)
                fixture.allowSubscriptions(recoveryTimeoutMillis = 2_000L)
                fixture.ensureNotificationRuntimeStarted()
                fixture.assertOnboardingAfterSingleStart(expectedSubscriptions = 1)
            } finally {
                fixture.allowSubscriptions()
                bootstrap.cancelAndJoin()
                fixture.close()
            }
        }

    @Test
    fun cancelledBootstrapLeavesTheSharedListenerAndRuntimeReusable() =
        runBlocking {
            NotificationBootstrapTestFixture(
                context = context,
                initiallyBlockSubscriptions = true,
                receiverTimeoutMillis = 60_000L,
            ).use { fixture ->
                val bootstrap = async(start = CoroutineStart.UNDISPATCHED) { fixture.bootstrap() }
                withTimeout(5_000L) { while (fixture.subscriptionCalls.get() == 0) yield() }
                bootstrap.cancelAndJoin()
                assertTrue(fixture.appState.phase is AppPhase.Bootstrapping)
                assertEquals(1, fixture.runtimeStartCalls.get())
                fixture.allowSubscriptions()
                fixture.bootstrap()
                fixture.assertOnboardingAfterSingleStart(expectedSubscriptions = 1)
            }
        }

    @Test
    fun repeatedStartupCallsReuseOneRuntimeAndReceiver() =
        runBlocking {
            NotificationBootstrapTestFixture(context).use { fixture ->
                fixture.bootstrap()
                fixture.bootstrap()
                fixture.ensureNotificationRuntimeStarted()
                fixture.assertOnboardingAfterSingleStart(expectedSubscriptions = 1)
            }
        }

    @Test
    fun backgroundRetryCannotReplaceAnActionableBootstrapFailureWithLoading() =
        withBlockedRuntimeStartFailure(receiverTimeoutMillis = 5_000L) { fixture ->
            val retry = async { runCatching { fixture.ensureNotificationRuntimeStarted() } }
            var reclaimedLoading = false
            while (!retry.isCompleted) {
                reclaimedLoading = reclaimedLoading || fixture.appState.phase is AppPhase.Bootstrapping
                yield()
            }
            retry.await()
            assertFalse("background recovery must preserve the actionable failure", reclaimedLoading)
            assertTrue(fixture.appState.phase is AppPhase.Failed)
            assertEquals(1, fixture.runtimeStartCalls.get())
            fixture.allowRuntimeStart()
            fixture.awaitOnboardingPhase()
            fixture.ensureNotificationRuntimeStarted()
            fixture.assertOnboardingAfterSingleStart()
        }

    @Test
    fun explicitRetryRestoresLoadingAndReusesTheInFlightBootstrapAttempt() =
        withBlockedRuntimeStartFailure { fixture ->
            val retry = async { fixture.retryBootstrap() }
            withTimeout(1_000L) { while (fixture.appState.phase !is AppPhase.Bootstrapping) yield() }
            assertEquals(1, fixture.runtimeStartCalls.get())
            fixture.allowRuntimeStart()
            retry.await()
            fixture.awaitOnboardingPhase()
            fixture.assertOnboardingAfterSingleStart()
        }

    private fun withWarmDelayedFirstPost(
        isDm: Boolean = false,
        localDisplayName: String? = "Alice",
        afterUnblock: (NotificationBootstrapTestFixture) -> Unit = {},
        block: suspend (NotificationBootstrapTestFixture) -> Unit,
    ) = runBlocking {
        context.grantPostNotificationsPermission()
        NotificationBootstrapTestFixture(
            context = context,
            notificationUsersHaveDisplayNames = false,
            localDisplayName = localDisplayName,
            delayFirstNotificationDispatchAfterRuntimeStart = true,
            isDm = isDm,
        ).use { fixture ->
            withFirstCardEnrichmentBlocked {
                fixture.bootstrap()
                fixture.warmNpubCache()
                fixture.releaseNotificationDispatch()
                fixture.awaitNotificationPosted()
                block(fixture)
            }
            afterUnblock(fixture)
        }
    }

    private fun withBlockedRuntimeStartFailure(
        receiverTimeoutMillis: Long = 100L,
        block: suspend kotlinx.coroutines.CoroutineScope.(NotificationBootstrapTestFixture) -> Unit,
    ) = runBlocking {
        NotificationBootstrapTestFixture(
            context = context,
            initiallyBlockRuntimeStartSynchronously = true,
            receiverTimeoutMillis = receiverTimeoutMillis,
            bootstrapActionableTimeoutMillis = 100L,
        ).use { fixture ->
            fixture.bootstrap()
            assertTrue(fixture.appState.phase is AppPhase.Failed)
            block(fixture)
        }
    }

    private fun NotificationBootstrapTestFixture.assertOnboardingAfterSingleStart(expectedSubscriptions: Int? = null) {
        assertTrue(appState.phase is AppPhase.Onboarding)
        assertEquals(1, runtimeStartCalls.get())
        expectedSubscriptions?.let { assertEquals(it, subscriptionCalls.get()) }
    }

    private suspend fun NotificationBootstrapTestFixture.awaitOnboardingPhase() =
        runWithMainLooperPumping {
            withTimeout(5_000L) { while (appState.phase !is AppPhase.Onboarding) yield() }
        }

    private fun NotificationBootstrapTestFixture.activeNotification() = requireNotNull(activeCardNotificationOrNull())

    private fun NotificationBootstrapTestFixture.singleMessageText() = activeNotification().messagingTexts().single()

    private fun NotificationCompat.MessagingStyle.latestSenderName(): String? =
        messages
            .last()
            .person
            ?.name
            ?.toString()

    private suspend fun withHeldDisplayName(
        previewText: String,
        usersHaveDisplayNames: Boolean,
        block: suspend (NotificationBootstrapTestFixture, CountDownLatch, AtomicInteger) -> Unit,
    ) {
        context.grantPostNotificationsPermission()
        val releaseFirstRead = CountDownLatch(1)
        val fixture =
            NotificationBootstrapTestFixture(
                context = context,
                notificationUsersHaveDisplayNames = usersHaveDisplayNames,
                previewText = previewText,
                onDisplayName = { _, _ ->
                    releaseFirstRead.await(5, TimeUnit.SECONDS)
                    "Alice"
                },
            )
        try {
            withCardWriteCount { writes -> block(fixture, releaseFirstRead, writes) }
        } finally {
            releaseFirstRead.countDown()
            fixture.close()
        }
    }

    private suspend fun assertLateCorrectionRejected(invalidate: suspend (NotificationBootstrapTestFixture) -> Unit) {
        context.grantPostNotificationsPermission()
        val releaseFirstRead = CountDownLatch(1)
        val id = randomHexId64()
        val fixture =
            NotificationBootstrapTestFixture(
                context = context,
                notificationUsersHaveDisplayNames = true,
                previewText = "**resolved after fallback**",
                messageIdHex = id,
                groupIdHex = id,
                accounts = listOf(stateBAccount("account-a", "self")),
                onDisplayName = { call, _ ->
                    if (call > 0) releaseFirstRead.await(RACE_HANG_GUARD_MS, TimeUnit.MILLISECONDS)
                    "Alice"
                },
            )
        val barrier = LateCorrectionBarrier(fixture)
        try {
            withConversationCardHook(barrier.hook) {
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
                awaitWrites(barrier.writes, expected = 1)
                assertEquals(1, barrier.writes.get())
                assertEquals("**resolved after fallback**", fixture.singleMessageText())
                releaseFirstRead.countDown()
                awaitMainLooperLatch(barrier.beforeWrite, RACE_HANG_GUARD_MS)
                invalidate(fixture)
                barrier.release.countDown()
                awaitMainLooperLatch(barrier.finished, RACE_HANG_GUARD_MS)
                assertFalse(
                    "the correction must be released by the test, not by its hang guard",
                    barrier.parkTimedOut.get(),
                )
                assertEquals(1, barrier.writes.get())
                assertEquals("**resolved after fallback**", fixture.singleMessageText())
            }
        } finally {
            releaseFirstRead.countDown()
            barrier.release.countDown()
            resetAppState(fixture)
            fixture.close()
        }
    }

    private suspend fun resetAppState(fixture: NotificationBootstrapTestFixture) {
        fixture.appState.setAppLockScreenVisibleForTest(false)
        fixture.appState.setAppInForeground(false)
        if (fixture.appState.activeAccountRef != "account-a") {
            fixture.appState.setActiveAccount(
                "account-a",
                preloadPolicy = AccountSwitchPreloadPolicy.TARGET_CONVERSATION_FIRST,
            )
        }
        fixture.appState.setConversationNotifyForMode(fixture.update.groupIdHex, ChatNotifyMode.ALL)
    }

    private suspend fun awaitWrites(
        writes: AtomicInteger,
        expected: Int,
    ) = awaitMainLooper(RACE_HANG_GUARD_MS) { writes.get() >= expected }

    private suspend fun withFirstCardEnrichmentBlocked(block: suspend () -> Unit) {
        val release = CountDownLatch(1)
        val claimed = AtomicBoolean(false)
        val hook =
            conversationCardHook(
                onBarrier = { op, barrier, _, _ ->
                    val isFirstEnrich =
                        op == ConversationCardOp.SHOW_ENRICH && barrier == ConversationCardBarrier.AFTER_REGISTER
                    if (isFirstEnrich && claimed.compareAndSet(false, true)) release.await(5, TimeUnit.SECONDS)
                },
            )
        try {
            withConversationCardHook(hook, block)
        } finally {
            release.countDown()
        }
    }
}

private const val RACE_HANG_GUARD_MS = 60_000L

private class LateCorrectionBarrier(
    private val fixture: NotificationBootstrapTestFixture,
) {
    val beforeWrite = CountDownLatch(1)
    val release = CountDownLatch(1)
    val finished = CountDownLatch(1)
    val writes = AtomicInteger(0)
    val parkTimedOut = AtomicBoolean(false)
    private val claimed = AtomicBoolean(false)

    private fun owns(
        tag: String,
        id: Int,
    ) = tag == fixture.notificationCardKey.tag && id == fixture.notificationCardKey.id

    val hook =
        conversationCardHook(
            onBarrier = { op, barrier, tag, id ->
                if (op == ConversationCardOp.SHOW_NOTIFY && owns(tag, id)) {
                    if (
                        barrier == ConversationCardBarrier.BEFORE_WRITE &&
                        writes.get() == 1 &&
                        claimed.compareAndSet(false, true)
                    ) {
                        beforeWrite.countDown()
                        if (!release.await(RACE_HANG_GUARD_MS, TimeUnit.MILLISECONDS)) parkTimedOut.set(true)
                    }
                    if (barrier == ConversationCardBarrier.AFTER_WRITE) writes.incrementAndGet()
                }
            },
            onLockReleased = { op, tag, id ->
                if (op == ConversationCardOp.SHOW_NOTIFY && owns(tag, id) && claimed.get()) finished.countDown()
            },
        )
}
