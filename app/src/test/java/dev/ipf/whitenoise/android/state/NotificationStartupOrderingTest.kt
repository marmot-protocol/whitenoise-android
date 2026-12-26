package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Application
import android.app.Notification
import androidx.core.app.NotificationCompat
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.notifications.ConversationCardBarrier
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardTestHook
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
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
            grantPostNotifications()
            NotificationBootstrapTestFixture(context, notificationUsersHaveDisplayNames = false).use { fixture ->
                withFirstCardEnrichmentBlocked {
                    fixture.bootstrap()
                    fixture.awaitNotificationPosted()
                    val style = fixture.activeMessagingStyle()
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

    /** Resolves fast local content before the only first-draw platform write. */
    @Test
    fun fastLocalContentIsCompleteOnTheOnlyFirstDrawWrite() =
        runBlocking {
            grantPostNotifications()
            val accounts = listOf(stateBAccount("account-a", "self"), stateBAccount("account-b", "other-self"))
            NotificationBootstrapTestFixture(
                context = context,
                notificationUsersHaveDisplayNames = false,
                notificationReceiverHasDisplayName = true,
                previewText = "**ready on first draw**",
                accounts = accounts,
                groupMemberAccountRefs = setOf("account-b"),
            ).use { fixture ->
                withNotificationWriteCount { writes ->
                    fixture.bootstrap()
                    fixture.awaitNotificationPosted()
                    awaitWrites(writes, expected = 1)
                    delay(250L)
                    val notification = fixture.activeNotification()
                    val style = fixture.activeMessagingStyle()
                    assertEquals("Alice", style.latestSenderName())
                    assertEquals("General", style.conversationTitle?.toString())
                    assertEquals("ready on first draw", fixture.singleMessageText())
                    assertEquals("Alice", notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString())
                    assertTrue(fixture.markdownParseCalls.get() >= 1)
                    assertEquals(1, writes.get())
                }
            }
        }

    /** Avoids a replacement when late resolution is visually identical to fallback. */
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

    /** Keeps profile hydration outside the fast local mention deadline. */
    @Test
    fun fastLocalMentionNeverStartsProfileHydrationBeforeTheFirstWrite() =
        runBlocking {
            grantPostNotifications()
            val mentionNpub = "npub1" + "z".repeat(58)
            val mentionHex = "f".repeat(64)
            withNotificationWriteCount { writes ->
                val refreshRequest = CompletableDeferred<String>()
                val writesAtRefresh = AtomicInteger(-1)
                NotificationBootstrapTestFixture(
                    context = context,
                    previewText = "hello mention",
                    accountIdHexResolver = { reference -> mentionHex.takeIf { reference == mentionNpub } },
                    markdownDocumentFactory = { mentionMarkdown(mentionNpub) },
                    onDisplayName = { _, accountIdHex -> "Alice".takeUnless { accountIdHex == mentionHex } },
                    profileRefreshRequest = { accountIdHex ->
                        if (accountIdHex == mentionHex) {
                            writesAtRefresh.set(writes.get())
                            refreshRequest.complete(accountIdHex)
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

    /** Publishes one fallback then one same-key silent correction after timeout. */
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
                assertEquals(
                    listOf("resolved after fallback"),
                    NotificationCompat.MessagingStyle
                        .extractMessagingStyleFromNotification(corrected)
                        ?.messages
                        ?.map { it.text.toString() },
                )
                assertEquals("Alice", fixture.activeMessagingStyle().latestSenderName())
            }
        }

    @Test
    fun lifecycleEpochChangeAtTheFinalWriteBoundaryRejectsLateCorrection() =
        runBlocking {
            assertLateCorrectionRejected {
                it.appState.setAppInForeground(foreground = true, dismissRetainedVisibleConversation = false)
            }
        }

    /** A mentions-only choice saved while a late correction waits at its final write keeps that correction out. */
    @Test
    fun notificationPolicyChangeAtTheFinalWriteBoundaryRejectsLateCorrection() =
        runBlocking {
            assertLateCorrectionRejected {
                val update = it.update
                val mode = ChatNotifyMode.MENTIONS_ONLY
                it.appState.chatMutePreferences.setNotifyForMode(update.accountRef, update.groupIdHex, mode)
            }
        }

    @Test
    fun appLockAtTheFinalWriteBoundaryRejectsUnredactedLateCorrection() =
        runBlocking {
            assertLateCorrectionRejected(inForeground = true) { it.appState.setAppLockScreenVisibleForTest(true) }
        }

    @Test
    fun accountTeardownAtTheFinalWriteBoundaryRejectsLateCorrection() =
        runBlocking {
            assertLateCorrectionRejected { it.appState.networkNotificationRecoverySuppressed = true }
        }

    @Test
    fun accountCacheLifetimeChangeAtTheFinalWriteBoundaryRejectsLateCorrection() =
        runBlocking { assertLateCorrectionRejected { it.appState.clearCrossAccountCachesForTest() } }

    @Test
    fun newerTypedUpdateRegisteredAtTheFinalWriteBoundaryRejectsOldCorrection() =
        runBlocking {
            assertNewerTypedUpdateRejectsOldCorrection(context)
        }

    /** A first post uses the contact nickname as sender name without reading the profile display name. */
    @Test
    fun contactNicknameFirstPostBypassesProfileBindingRead() =
        runBlocking {
            grantPostNotifications()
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
                    assertEquals("Alice (work)", fixture.activeMessagingStyle().latestSenderName())
                }
                assertEquals(0, fixture.senderDisplayNameCalls.get())
            } finally {
                fixture.appState.setContactNickname(senderIdHex, "")
                fixture.close()
            }
        }

    @Test
    fun warmDmFirstPostUsesKnownLocalNameAndDmTitle() =
        runBlocking {
            grantPostNotifications()
            NotificationBootstrapTestFixture(
                context = context,
                notificationUsersHaveDisplayNames = false,
                delayFirstNotificationDispatchAfterRuntimeStart = true,
                isDm = true,
            ).use { fixture ->
                withFirstCardEnrichmentBlocked {
                    fixture.bootstrap()
                    fixture.warmNpubCache()
                    fixture.releaseNotificationDispatch()
                    fixture.awaitNotificationPosted()
                    val notification = fixture.activeNotification()
                    val style = fixture.activeMessagingStyle()
                    assertEquals("Alice", style.latestSenderName())
                    assertEquals("Alice", notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
                    assertEquals(null, style.conversationTitle)
                }
                assertEquals(0, fixture.npubCalls.get())
            }
        }

    @Test
    fun trulyUnresolvedFirstPostUsesWarmShortNpubFallback() =
        runBlocking {
            grantPostNotifications()
            NotificationBootstrapTestFixture(
                context = context,
                notificationUsersHaveDisplayNames = false,
                localDisplayName = null,
                delayFirstNotificationDispatchAfterRuntimeStart = true,
            ).use { fixture ->
                withFirstCardEnrichmentBlocked {
                    fixture.bootstrap()
                    fixture.warmNpubCache()
                    fixture.releaseNotificationDispatch()
                    fixture.awaitNotificationPosted()
                    assertEquals(
                        IdentityFormatter.short("npub1coldidentityfallback", prefix = 10, suffix = 8),
                        fixture.activeMessagingStyle().latestSenderName(),
                    )
                }
            }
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
                val completedWithinBound =
                    withTimeoutOrNull(2_000L) {
                        bootstrap.join()
                        true
                    } ?: false
                assertTrue("bootstrap must remain bounded while native subscription setup blocks", completedWithinBound)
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

    /** A background retry preserves the actionable failure while later receiver recovery keeps a realistic timeout. */
    @Test
    fun backgroundRetryCannotReplaceAnActionableBootstrapFailureWithLoading() =
        runBlocking {
            NotificationBootstrapTestFixture(
                context = context,
                initiallyBlockRuntimeStartSynchronously = true,
                receiverTimeoutMillis = 5_000L,
                bootstrapActionableTimeoutMillis = 100L,
            ).use { fixture ->
                fixture.bootstrap()
                assertTrue(fixture.appState.phase is AppPhase.Failed)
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
        }

    @Test
    fun explicitRetryRestoresLoadingAndReusesTheInFlightBootstrapAttempt() =
        runBlocking {
            NotificationBootstrapTestFixture(
                context = context,
                initiallyBlockRuntimeStartSynchronously = true,
                bootstrapActionableTimeoutMillis = 100L,
            ).use { fixture ->
                fixture.bootstrap()
                assertTrue(fixture.appState.phase is AppPhase.Failed)
                val retry = async { fixture.retryBootstrap() }
                withTimeout(1_000L) { while (fixture.appState.phase !is AppPhase.Bootstrapping) yield() }
                assertEquals(1, fixture.runtimeStartCalls.get())
                fixture.allowRuntimeStart()
                retry.await()
                fixture.awaitOnboardingPhase()
                fixture.assertOnboardingAfterSingleStart()
            }
        }

    private fun grantPostNotifications() = shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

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

    private fun NotificationBootstrapTestFixture.activeMessagingStyle(): NotificationCompat.MessagingStyle =
        requireNotNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(activeNotification()))

    private fun NotificationBootstrapTestFixture.singleMessageText(): String =
        activeMessagingStyle()
            .messages
            .single()
            .text
            .toString()

    private fun NotificationCompat.MessagingStyle.latestSenderName(): String? =
        messages
            .last()
            .person
            ?.name
            ?.toString()

    private fun mentionMarkdown(mentionNpub: String) =
        stateBMarkdown().copy(
            blocks =
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            MarkdownInlineFfi.Text("hello "),
                            MarkdownInlineFfi.NostrMention(
                                MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, mentionNpub),
                            ),
                        ),
                    ),
                ),
        )

    private suspend fun withHeldDisplayName(
        previewText: String,
        usersHaveDisplayNames: Boolean,
        block: suspend (NotificationBootstrapTestFixture, CountDownLatch, AtomicInteger) -> Unit,
    ) {
        grantPostNotifications()
        val releaseFirstRead = CountDownLatch(1)
        val fixture =
            NotificationBootstrapTestFixture(
                context = context,
                notificationUsersHaveDisplayNames = usersHaveDisplayNames,
                previewText = previewText,
                keepFirstPostContentDeadline = true,
                onDisplayName = { _, _ ->
                    releaseFirstRead.await(5, TimeUnit.SECONDS)
                    "Alice"
                },
            )
        try {
            withNotificationWriteCount { writes -> block(fixture, releaseFirstRead, writes) }
        } finally {
            releaseFirstRead.countDown()
            fixture.close()
        }
    }

    private suspend fun withCardTestHook(
        hook: ConversationCardTestHook,
        block: suspend () -> Unit,
    ) {
        ConversationCardPostSynchronizer.testHook = hook
        try {
            block()
        } finally {
            ConversationCardPostSynchronizer.testHook = null
        }
    }

    private suspend fun withNotificationWriteCount(block: suspend (AtomicInteger) -> Unit) {
        val writes = AtomicInteger(0)
        withCardTestHook(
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
            },
        ) { block(writes) }
    }

    /** Gives each late writer a distinct card, keeping other pending notification hooks out of its barriers. */
    private fun lateCorrectionFixture(releaseFirstRead: CountDownLatch): NotificationBootstrapTestFixture {
        val id =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .padEnd(64, '0')
        return NotificationBootstrapTestFixture(
            context = context,
            notificationUsersHaveDisplayNames = true,
            previewText = "**resolved after fallback**",
            messageIdHex = id,
            groupIdHex = id,
            accounts = listOf(stateBAccount("account-a", "self")),
            keepFirstPostContentDeadline = true,
            // Only the sender's reads wait; the account's own name seed must not sit out the latch.
            onDisplayName = { call, _ ->
                if (call > 0) releaseFirstRead.await(RACE_HANG_GUARD_MS, TimeUnit.MILLISECONDS)
                "Alice"
            },
        )
    }

    /** Holds a late writer at its final gate, applies invalidation, then releases it. */
    private suspend fun assertLateCorrectionRejected(
        inForeground: Boolean = false,
        invalidate: suspend (NotificationBootstrapTestFixture) -> Unit,
    ) {
        grantPostNotifications()
        val releaseFirstRead = CountDownLatch(1)
        val fixture = lateCorrectionFixture(releaseFirstRead)
        fixture.appState.setAppInForeground(inForeground)
        val barrier = LateCorrectionBarrier(fixture)
        try {
            withCardTestHook(barrier) {
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
                awaitWrites(barrier.writes, expected = 1)
                assertEquals(1, barrier.writes.get())
                assertEquals("**resolved after fallback**", fixture.singleMessageText())
                releaseFirstRead.countDown()
                awaitMainLooper(RACE_HANG_GUARD_MS) { barrier.beforeWrite.count == 0L }
                invalidate(fixture)
                barrier.release.countDown()
                awaitMainLooper(RACE_HANG_GUARD_MS) { barrier.finished.count == 0L }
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
            fixture.appState.setAppLockScreenVisibleForTest(false)
            fixture.appState.setAppInForeground(false)
            if (fixture.appState.activeAccountRef != "account-a") {
                fixture.appState.setActiveAccount(
                    label = "account-a",
                    preloadPolicy = AccountSwitchPreloadPolicy.TARGET_CONVERSATION_FIRST,
                )
            }
            val update = fixture.update
            val modes = fixture.appState.chatMutePreferences
            modes.setNotifyForMode(update.accountRef, update.groupIdHex, ChatNotifyMode.ALL)
            fixture.close()
        }
    }

    private suspend fun awaitWrites(
        writes: AtomicInteger,
        expected: Int,
    ) = awaitMainLooper(RACE_HANG_GUARD_MS) { writes.get() >= expected }

    private suspend fun withFirstCardEnrichmentBlocked(block: suspend () -> Unit) {
        val release = CountDownLatch(1)
        val claimed = AtomicBoolean(false)
        try {
            withCardTestHook(
                object : ConversationCardTestHook {
                    override fun onBarrier(
                        op: ConversationCardOp,
                        barrier: ConversationCardBarrier,
                        notificationTag: String,
                        notificationId: Int,
                    ) {
                        val isFirstEnrich =
                            op == ConversationCardOp.SHOW_ENRICH && barrier == ConversationCardBarrier.AFTER_REGISTER
                        if (isFirstEnrich && claimed.compareAndSet(false, true)) release.await(5, TimeUnit.SECONDS)
                    }
                },
                block,
            )
        } finally {
            release.countDown()
        }
    }
}

/** Bounds only a hung run; every race step waits on a barrier (#4817). */
private const val RACE_HANG_GUARD_MS = 60_000L

private class LateCorrectionBarrier(
    private val fixture: NotificationBootstrapTestFixture,
) : ConversationCardTestHook {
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

    override fun onBarrier(
        op: ConversationCardOp,
        barrier: ConversationCardBarrier,
        notificationTag: String,
        notificationId: Int,
    ) {
        if (op != ConversationCardOp.SHOW_NOTIFY || !owns(notificationTag, notificationId)) return
        val parkNow = barrier == ConversationCardBarrier.BEFORE_WRITE && writes.get() == 1
        if (parkNow && claimed.compareAndSet(false, true)) {
            beforeWrite.countDown()
            if (!release.await(RACE_HANG_GUARD_MS, TimeUnit.MILLISECONDS)) parkTimedOut.set(true)
        }
        if (barrier == ConversationCardBarrier.AFTER_WRITE) writes.incrementAndGet()
    }

    override fun onLockReleased(
        op: ConversationCardOp,
        notificationTag: String,
        notificationId: Int,
    ) {
        if (op == ConversationCardOp.SHOW_NOTIFY && owns(notificationTag, notificationId) && claimed.get()) {
            finished.countDown()
        }
    }
}
