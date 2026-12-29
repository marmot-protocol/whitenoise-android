package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Looper
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.notifications.ConversationCardBarrier
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardTestHook
import dev.ipf.whitenoise.android.notifications.ConversationNotificationChannels
import dev.ipf.whitenoise.android.notifications.ConversationNotificationRoutingPreferences
import dev.ipf.whitenoise.android.notifications.ConversationNotificationScope
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPreferences
import dev.ipf.whitenoise.android.notifications.EXTRA_CONTENT_REDACTED
import dev.ipf.whitenoise.android.notifications.InMemorySharedPreferences
import dev.ipf.whitenoise.android.notifications.NotificationChannels
import dev.ipf.whitenoise.android.notifications.NotificationProfile
import dev.ipf.whitenoise.android.notifications.NotificationProfileChat
import dev.ipf.whitenoise.android.notifications.NotificationProfilePreferences
import dev.ipf.whitenoise.android.notifications.OverridableConversationNotificationCategory
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.notifications.overrideSharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager
import java.security.ProviderException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Covers the production typed notification entry point while a confirmed preference move is pending. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatUpgradeNotificationPostTest {
    /** A blocked channel move postpones the first post until the original quiet channel can be copied. */
    @Test
    fun firstPushPreservesThePredecessorsQuietChannelAfterACommitFailure() = verifyFirstPushAfterRoutingFailure()

    /** A failed routing save leaves the selected predecessor channel in charge of the first receipt. */
    @Test
    fun blockedSelectedPredecessorCannotPostWhileRoutingSaveFails() =
        runBlocking {
            installLocalStoreTestKeys()
            val application = RuntimeEnvironment.getApplication()
            shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val routes = InMemorySharedPreferences()
            val context =
                application.overrideSharedPreferences("whitenoise.conversation_notification_routing") { routes }
            val account = "account-a"
            val old = "aa11"
            val head = "bb22"
            val row = StateRecords.chatListRow(groupIdHex = head, title = "Upgraded chat")
            val presented = MarmotWindowTestFakes.windowSnapshot(ChatListViewFfi.CHATS, listOf(row)).rows.single()
            val channels = FallbackChannels(context, account, old, head)
            NotificationBootstrapTestFixture(
                context = context,
                accounts = listOf(StateRecords.accountSummary(account, "aa")),
                groupIdHex = head,
                chatListRows = listOf(row),
                emitStartupNotification = false,
                onPresentedChatListRow = { label, id -> presented.takeIf { label == account && id == old } },
            ).use { fixture ->
                fixture.bootstrap()
                channels.seedBlockedPredecessor()
                seedRoutingPreferences(context, account, old, checkNotNull(conversationShortcutId(account, old)))
                routes.failCommits = true
                try {
                    fixture.runWithMainLooperPumping {
                        fixture.appState.processNotificationUpdateForTest(fixture.update)
                    }
                    assertTrue("routing save must fail before the children are copied", routes.failedCommitCalls > 0)
                    awaitMainLooper(timeoutMillis = 4_000L) {
                        !fixture.appState.notificationCandidateGate.retries.hasPending
                    }
                    assertNull(
                        "the blocked predecessor must not leave a quiet card",
                        fixture.activeCardNotificationOrNull(),
                    )
                    assertNull(channels.manager.getNotificationChannel(channels.quietAfter))
                } finally {
                    routes.failCommits = false
                }
                fixture.runWithMainLooperPumping { fixture.appState.prepareChatPreferences(account, head) }
                assertEquals(
                    NotificationManager.IMPORTANCE_NONE,
                    channels.manager.getNotificationChannel(channels.quietAfter)?.importance,
                )
                assertEquals(
                    ConversationVibrationPattern.LONG,
                    fixture.appState.conversationVibrationPreferences.explicitPattern(account, head),
                )
            }
        }

    /** An unrelated switch must not invalidate a background receipt or its account-owned transfer. */
    @Test
    fun aBackgroundReceiptSurvivesProductionAccountSwitch() =
        verifyFirstPushAfterRoutingFailure(initialSelection = "foreground-a") { fixture, _ ->
            switchToForegroundC(fixture, previousSelection = "foreground-a")
        }

    /** Leaving the receipt's own account retires its selected move but preserves a quiet card for that account. */
    @Test
    fun leavingTheReceiptsSignedInAccountPostsWithoutCreatingItsChildChannel() =
        verifyFirstPushAfterRoutingFailure(expectFallback = true) { fixture, _ ->
            switchToForegroundC(fixture, previousSelection = "account-a")
        }

    /** A recorded move still governs the receipt when its first predecessor lookup fails after a switch. */
    @Test
    fun recordedReceiptPostsQuietlyAfterSelectionChangesDuringItsFirstFailedRead() =
        runBlocking {
            installLocalStoreTestKeys()
            val context = RuntimeEnvironment.getApplication()
            shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val account = "account-a"
            val old = "aa11"
            val head = "bb22"
            val lookupStarted = CompletableDeferred<Unit>()
            val releaseLookup = CompletableDeferred<Unit>()
            val failLookup = AtomicBoolean(false)
            val channels = FallbackChannels(context, account, old, head)
            NotificationBootstrapTestFixture(
                context = context,
                accounts = listOf(StateRecords.accountSummary(account, "aa")) + additionalSelections(needed = true),
                initialActiveAccountRef = account,
                groupIdHex = head,
                chatListRows = listOf(StateRecords.chatListRow(groupIdHex = head, title = "Upgraded chat")),
                emitStartupNotification = false,
                onPresentedChatListRow = { label, id ->
                    if (label == account && id == old && failLookup.get()) {
                        lookupStarted.complete(Unit)
                        runBlocking { withTimeout(12_000L) { releaseLookup.await() } }
                        error("predecessor read unavailable")
                    }
                    null
                },
            ).use { fixture ->
                fixture.bootstrap()
                val resources = ChatUpgradeResources(context)
                assertEquals(head, resources.begin(account, old, head) { true })
                val oldShortcut = checkNotNull(conversationShortcutId(account, old))
                seedQuietPredecessorChannel(channels.manager, channels.before, channels.parent, oldShortcut)
                failLookup.set(true)
                val receipt =
                    async {
                        fixture.runWithMainLooperPumping {
                            fixture.appState.processNotificationUpdateForTest(fixture.update)
                        }
                    }
                try {
                    withTimeout(8_000L) { lookupStarted.await() }
                    switchToForegroundC(fixture, previousSelection = account)
                } finally {
                    releaseLookup.complete(Unit)
                }
                receipt.await()
                awaitMainLooper(timeoutMillis = 12_000L) {
                    !fixture.appState.notificationCandidateGate.retries.hasPending
                }
                assertQuietFallback(fixture, channels.parent, channels.after)
                assertEquals(head, resources.pendingEntries(account)[old])
            }
        }

    /** A completed transfer can still deliver on its restored child after the selection that started it ends. */
    @Test
    fun leavingACompletedReceiptsAccountKeepsItsRestoredChildChannel() =
        verifyFirstPushAfterRoutingFailure { fixture, routes ->
            routes.failCommits = false
            val pending =
                fixture.runWithMainLooperPumping {
                    fixture.appState.prepareChatPreferences("account-a", "bb22")
                }
            assertTrue("the delivery choices have moved", pending.isEmpty())
            assertTrue(
                "the original receipt is still waiting",
                fixture.appState.notificationCandidateGate.retries.hasPending,
            )
            switchToForegroundC(fixture, previousSelection = "account-a")
        }

    /** Drives a genuine account switch and observes that it invalidated the shared notification caches. */
    private suspend fun switchToForegroundC(
        fixture: NotificationBootstrapTestFixture,
        previousSelection: String,
    ) {
        val app = fixture.appState
        val cacheEpoch = app.profileCacheLifetime.capture()
        assertEquals(previousSelection, app.activeAccountRef)
        assertTrue(fixture.runOnMainLooperPumping { app.setActiveAccount("foreground-c") })
        assertEquals("foreground-c", app.activeAccountRef)
        assertTrue(cacheEpoch != app.profileCacheLifetime.capture())
    }

    /** Blocks the migration with a real routing commit failure before exercising the waiting first receipt. */
    private fun verifyFirstPushAfterRoutingFailure(
        initialSelection: String = "account-a",
        expectFallback: Boolean = false,
        onPending: (suspend (NotificationBootstrapTestFixture, InMemorySharedPreferences) -> Unit)? = null,
    ) = runBlocking {
        installLocalStoreTestKeys()
        val application = RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val account = "account-a"
        val old = "aa11"
        val head = "bb22"
        val routes = InMemorySharedPreferences()
        val context =
            application.overrideSharedPreferences("whitenoise.conversation_notification_routing") { routes }
        val row = StateRecords.chatListRow(groupIdHex = head, title = "Upgraded chat")
        val presented = MarmotWindowTestFakes.windowSnapshot(ChatListViewFfi.CHATS, listOf(row)).rows.single()
        val accounts = listOf(StateRecords.accountSummary(account, "aa")) + additionalSelections(onPending != null)
        NotificationBootstrapTestFixture(
            context = context,
            accounts = accounts,
            initialActiveAccountRef = initialSelection,
            groupIdHex = head,
            chatListRows = listOf(row),
            emitStartupNotification = false,
            onPresentedChatListRow = { label, id -> presented.takeIf { label == account && id == old } },
        ).use { fixture ->
            fixture.bootstrap()
            val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
            val from = checkNotNull(conversationShortcutId(account, old))
            val to = checkNotNull(conversationShortcutId(account, head))
            val parent = ConversationNotificationChannels.primaryMessageParent(isDm = false).id
            val before = ConversationNotificationChannels.conversationChannelId(parent, from)
            val after = ConversationNotificationChannels.conversationChannelId(parent, to)
            NotificationChannels.ensureChannels(context)
            seedQuietPredecessorChannel(manager, before, parent, from)
            seedRoutingPreferences(context, account, old, from)
            routes.failCommits = true
            try {
                fixture.runWithMainLooperPumping {
                    fixture.appState.processNotificationUpdateForTest(fixture.update)
                }
                assertTrue("the verified transfer reached the failed routing write", routes.failedCommitCalls > 0)
                assertNull(
                    "the first post must not lock in the default successor channel",
                    manager.getNotificationChannel(after),
                )
                onPending?.invoke(fixture, routes)
            } finally {
                routes.failCommits = false
            }
            fixture.awaitNotificationPosted()
            if (expectFallback) {
                assertQuietFallback(fixture, parent, after)
            } else {
                assertQuietSuccessor(manager, after, fixture)
            }
        }
    }

    /** Adds unrelated signed-in accounts only in tests that drive a selection transition. */
    private fun additionalSelections(needed: Boolean) =
        if (needed) {
            listOf(StateRecords.accountSummary("foreground-a", "bb"), StateRecords.accountSummary("foreground-c", "cc"))
        } else {
            emptyList()
        }

    /** Gives the predecessor a routing choice so the first move must persist its replacement scope. */
    private fun seedRoutingPreferences(
        context: Context,
        account: String,
        old: String,
        shortcut: String,
    ) {
        ChatUpgradeResources(context).remember(account, listOf(old)) { true }
        val routing = ConversationNotificationRoutingPreferences(context)
        assertTrue(
            routing.set(
                shortcut,
                OverridableConversationNotificationCategory.REACTIONS,
                ConversationNotificationScope.CUSTOM_FOR_THIS_CHAT,
            ),
        )
    }

    /** A first receipt retries a failed native lookup even when discovery has no recorded destination. */
    @Test
    fun firstPushRetriesAnUnverifiedPredecessorLookup() = verifyLookupRetry(recordedMove = false)

    /** A Binder read failure cannot discard the pending lookup or force the incoming card onto a default. */
    @Test
    @Config(shadows = [FailingUpgradeChannelRead::class])
    fun unconfirmedPredecessorStillRetriesWhenItsSuccessorChannelReadThrows() {
        try {
            verifyLookupRetry(recordedMove = false) { _, account, _, successor ->
                val parent = ConversationNotificationChannels.primaryMessageParent(isDm = false).id
                val shortcut = checkNotNull(conversationShortcutId(account, successor))
                FailingUpgradeChannelRead.failOnceOn(
                    ConversationNotificationChannels.conversationChannelId(parent, shortcut),
                )
            }
            assertEquals(false, FailingUpgradeChannelRead.failedOnMain)
        } finally {
            FailingUpgradeChannelRead.reset()
        }
    }

    /** A durable pending move still requires a fresh native lookup after restart. */
    @Test
    fun firstPushRetriesARecordedPredecessorLookupAfterRestart() = verifyLookupRetry(recordedMove = true)

    /** A recorded, temporarily unreadable predecessor keeps its local mention-only choice. */
    @Test
    fun recordedPredecessorMentionOnlyStillSuppressesAnOrdinaryMessage() =
        verifyLookupRetry(recordedMove = true, expectFallback = false) { fixture, account, old, _ ->
            fixture.appState.chatMutePreferences.setMode(account, old, ChatNotifyMode.MENTIONS_ONLY)
        }

    /** A permanently unreadable predecessor keeps the account's mute for this message's sender. */
    @Test
    fun recordedPredecessorMemberMuteStillSuppressesTheMutedSender() =
        verifyLookupRetry(recordedMove = true, expectFallback = false) { fixture, account, old, _ ->
            fixture.appState.setMemberMutedInGroup(account, old, fixture.update.sender.accountIdHex, muted = true)
        }

    /** An explicit successor setting wins while a recorded predecessor is still unreadable. */
    @Test
    fun choosingAllOnTheSuccessorLetsItsFirstOrdinaryMessagePost() =
        verifyLookupRetry(recordedMove = true, expectFallback = true) { fixture, account, old, successor ->
            fixture.appState.chatMutePreferences.setMode(account, old, ChatNotifyMode.MENTIONS_ONLY)
            fixture.appState.chatMutePreferences.setMode(account, successor, ChatNotifyMode.ALL)
        }

    /** A sender explicitly unmuted on the successor may alert during the interrupted preference move. */
    @Test
    fun unmutingTheSenderOnTheSuccessorLetsTheirFirstMessagePost() =
        verifyLookupRetry(recordedMove = true, expectFallback = true) { fixture, account, old, successor ->
            val sender = fixture.update.sender.accountIdHex
            fixture.appState.setMemberMutedInGroup(account, old, sender, muted = true)
            fixture.appState.setMemberMutedInGroup(account, successor, sender, muted = false)
        }

    /** Selecting the displayed default persists a choice even when the effective channel is unchanged. */
    @Test
    fun explicitlySelectingSystemVibrationOnTheSuccessorSurvivesRetry() =
        runBlocking {
            installLocalStoreTestKeys()
            val context = RuntimeEnvironment.getApplication()
            val account = "account-a"
            val old = "aa11"
            val successor = "bb22"
            NotificationBootstrapTestFixture(
                context = context,
                accounts = listOf(StateRecords.accountSummary(account, "aa")),
                groupIdHex = successor,
                emitStartupNotification = false,
            ).use { fixture ->
                fixture.bootstrap()
                val app = fixture.appState
                val vibration = app.conversationVibrationPreferences
                vibration.setPattern(account, old, ConversationVibrationPattern.DOUBLE)
                val settingsJob = checkNotNull(app.mutationsScope.coroutineContext[Job])
                val selection =
                    app.conversationVibrationChannelMutex.withLock {
                        val previous = settingsJob.children.toSet()
                        app.setConversationVibrationPattern(
                            successor,
                            isDm = false,
                            conversationTitle = "Replacement",
                            pattern = ConversationVibrationPattern.SYSTEM_DEFAULT,
                        )
                        settingsJob.children.single { it !in previous }
                    }
                fixture.runWithMainLooperPumping { selection.join() }
                vibration.moveVibrationPattern(account, old, successor)
                assertEquals(ConversationVibrationPattern.SYSTEM_DEFAULT, vibration.explicitPattern(account, successor))
            }
        }

    /** A blocked Android conversation channel remains blocked while delivery choices are unresolved. */
    @Test
    fun recordedPredecessorBlockedChannelStillSuppressesAQuietFallback() =
        verifyLookupRetry(recordedMove = true, expectFallback = false, importance = NotificationManager.IMPORTANCE_NONE)

    /** The profile's explicit predecessor entry allows the same logical conversation while it moves. */
    @Test
    fun profileAllowingTheRecordedPredecessorAllowsTheQuietFallback() =
        verifyLookupRetry(recordedMove = true, expectFallback = true) { fixture, account, old, _ ->
            allowOnlyChatInActiveProfile(fixture, account, old)
        }

    /** A profile already saved for the successor also allows the same logical conversation. */
    @Test
    fun profileAllowingTheSuccessorAllowsTheQuietFallback() =
        verifyLookupRetry(recordedMove = true, expectFallback = true) { fixture, account, _, successor ->
            allowOnlyChatInActiveProfile(fixture, account, successor)
        }

    /** An unrelated profile entry gives the receipt no exemption. */
    @Test
    fun profileAllowingAnUnrelatedChatKeepsTheFallbackSilent() =
        verifyLookupRetry(recordedMove = true, expectFallback = false) { fixture, account, _, _ ->
            allowOnlyChatInActiveProfile(fixture, account, "cc33")
        }

    /** A sweep refuses the early redacted write, and the same waiting receipt retries it. */
    @Test
    fun sweepRefusingTheFirstQuietWriteKeepsTheWaitingReceipt() {
        val swept = AtomicBoolean(false)
        val oldHook = ConversationCardPostSynchronizer.testHook
        ConversationCardPostSynchronizer.testHook =
            object : ConversationCardTestHook {
                override fun onBarrier(
                    op: ConversationCardOp,
                    barrier: ConversationCardBarrier,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    if (op == ConversationCardOp.SHOW_NOTIFY &&
                        barrier == ConversationCardBarrier.AFTER_REGISTER &&
                        swept.compareAndSet(false, true)
                    ) {
                        ConversationCardPostSynchronizer.markDismissed(notificationTag, notificationId, swept = true)
                    }
                }
            }
        try {
            verifyLookupRetry(recordedMove = true, expectFallback = true)
            assertTrue("the sweep refused the first registered card", swept.get())
        } finally {
            ConversationCardPostSynchronizer.testHook = oldHook
        }
    }

    private fun allowOnlyChatInActiveProfile(
        fixture: NotificationBootstrapTestFixture,
        account: String,
        group: String,
    ) {
        val profile =
            NotificationProfile("saved", "Saved", setOf(NotificationProfileChat(account, group)), false, null, 0L)
        with(fixture.appState.notificationProfiles) {
            assertTrue(save(profile))
            assertTrue(turnOn(profile.id, untilMs = null))
        }
    }

    /** Restores native reads after processing one receipt and checks that the same receipt can post. */
    private fun verifyLookupRetry(
        recordedMove: Boolean,
        expectFallback: Boolean? = null,
        importance: Int = NotificationManager.IMPORTANCE_LOW,
        configurePolicy: (NotificationBootstrapTestFixture, String, String, String) -> Unit = { _, _, _, _ -> },
    ) = runBlocking {
        installLocalStoreTestKeys()
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val account = "account-a"
        val old = "aa11"
        val head = "bb22"
        val resources = ChatUpgradeResources(context)
        resources.remember(account, listOf(old)) { true }
        if (recordedMove) assertEquals(head, resources.begin(account, old, head) { true })
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
        val from = checkNotNull(conversationShortcutId(account, old))
        val to = checkNotNull(conversationShortcutId(account, head))
        val parent = ConversationNotificationChannels.primaryMessageParent(isDm = false).id
        val after = ConversationNotificationChannels.conversationChannelId(parent, to)
        NotificationChannels.ensureChannels(context)
        val before = ConversationNotificationChannels.conversationChannelId(parent, from)
        seedQuietPredecessorChannel(manager, before, parent, from, importance)
        val row = StateRecords.chatListRow(groupIdHex = head, title = "Upgraded chat")
        val presented = MarmotWindowTestFakes.windowSnapshot(ChatListViewFfi.CHATS, listOf(row)).rows.single()
        val available = AtomicBoolean(false)
        val failures = AtomicInteger()
        NotificationBootstrapTestFixture(
            context = context,
            accounts = listOf(StateRecords.accountSummary(account, "aa")),
            groupIdHex = head,
            chatListRows = listOf(row),
            emitStartupNotification = false,
            onPresentedChatListRow = { label, id ->
                if (label != account || id != old) {
                    null
                } else {
                    if (!available.get()) {
                        failures.incrementAndGet()
                        error("predecessor read unavailable")
                    }
                    presented
                }
            },
        ).use { fixture ->
            fixture.bootstrap()
            configurePolicy(fixture, account, old, head)
            fixture.runWithMainLooperPumping { fixture.appState.processNotificationUpdateForTest(fixture.update) }
            assertTrue("the first receipt must attempt the keyed predecessor read", failures.get() > 0)
            assertNull(
                "no default channel may lock in while verification is pending",
                manager.getNotificationChannel(after),
            )
            assertNull(fixture.activeCardNotificationOrNull())
            if (expectFallback == null) {
                available.set(true)
                fixture.awaitNotificationPosted()
                assertQuietSuccessor(manager, after, fixture)
            } else {
                assertWaitingFallback(fixture, failures, parent, after, expectFallback)
            }
        }
    }

    /** Waits for the unavailable keyed read to be tried again and verifies the fallback policy. */
    private suspend fun assertWaitingFallback(
        fixture: NotificationBootstrapTestFixture,
        failures: AtomicInteger,
        parent: String,
        after: String,
        expectFallback: Boolean,
    ) {
        val readsAfterArrival = failures.get()
        awaitMainLooper(timeoutMillis = 12_000L) { !fixture.appState.notificationCandidateGate.retries.hasPending }
        assertTrue("the waiting receipt must retry the unavailable predecessor", failures.get() > readsAfterArrival)
        if (expectFallback) {
            assertQuietFallback(fixture, parent, after)
        } else {
            assertNull(fixture.activeCardNotificationOrNull())
        }
    }

    /** A permanently failed profile store leaves a quiet first card within the push wake budget. */
    @Test
    fun permanentlyUnreadableProfileStoreStillAllowsAQuietRedactedCard() {
        verifyUnreadableProfileFallback(FallbackChannel.Shared)
    }

    /** A copied Android child may still alert while the failed profile store keeps the content redacted. */
    @Test
    fun copiedSuccessorChannelCanAlertWithoutExposingContent() = verifyUnreadableProfileFallback(FallbackChannel.Copied)

    /** The new chat's Android setting wins over the preserved predecessor's platform block. */
    @Test
    fun anExplicitlyUnblockedSuccessorCanAlertWhileOtherChoicesAreUnavailable() {
        verifyUnreadableProfileFallback(FallbackChannel.UnblockedSuccessor)
    }

    /** The default copy cannot alert while the custom quiet selection still belongs to the predecessor. */
    @Test
    fun anAudibleDefaultCopyDoesNotOverrideThePredecessorsQuietSelectedChannel() {
        verifyUnreadableProfileFallback(FallbackChannel.SelectedQuiet)
    }

    /** A Binder read failure on one attempt must leave the verified new message eligible for the next. */
    @Test
    @Config(shadows = [FailingUpgradeChannelRead::class])
    fun aFailedChannelReadRetriesOffMainAndStillPosts() = verifyUnreadableProfileFallback(FallbackChannel.ReadFailure)

    private enum class FallbackChannel {
        Shared,
        Copied,
        UnblockedSuccessor,
        SelectedQuiet,
        ReadFailure,
    }

    private fun verifyUnreadableProfileFallback(channel: FallbackChannel) =
        runBlocking {
            installLocalStoreTestKeys()
            val application = RuntimeEnvironment.getApplication()
            shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val vibrationStore = InMemorySharedPreferences()
            val context = application.overrideSharedPreferences("whitenoise.conversation_vibration") { vibrationStore }
            val account = "account-a"
            val old = "aa11"
            val head = "bb22"
            val profile = NotificationProfile("saved", "Saved", emptySet(), false, null, 0L)
            assertTrue(NotificationProfilePreferences(context).save(profile))
            ChatUpgradeResources(context).remember(account, listOf(old)) { true }
            val channels = FallbackChannels(context, account, old, head)
            channels.seed(channel, vibrationStore)
            val row = StateRecords.chatListRow(groupIdHex = head, title = "Upgraded chat")
            val presented = MarmotWindowTestFakes.windowSnapshot(ChatListViewFfi.CHATS, listOf(row)).rows.single()
            val rejections = AtomicInteger()
            NotificationProfilePreferences.installKeyProvider(
                object : SecureStoreKeyProvider {
                    override fun secretKey(): Nothing {
                        rejections.incrementAndGet()
                        throw ProviderException("profile storage unavailable")
                    }
                },
            )
            val oldDelays = notificationCandidateRetryDelaysMillis
            try {
                notificationCandidateRetryDelaysMillis =
                    if (channel == FallbackChannel.ReadFailure) listOf(20L, 50L) else listOf(20L, 15_000L)
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(StateRecords.accountSummary(account, "aa")),
                    groupIdHex = head,
                    chatListRows = listOf(row),
                    emitStartupNotification = false,
                    onPresentedChatListRow = { label, id -> presented.takeIf { label == account && id == old } },
                ).use { fixture ->
                    fixture.bootstrap()
                    if (channel == FallbackChannel.ReadFailure) {
                        FailingUpgradeChannelRead.failOnceOn(channels.before, channels.after)
                    }
                    fixture.runWithMainLooperPumping {
                        fixture.appState.processNotificationUpdateForTest(fixture.update)
                    }
                    awaitMainLooper(timeoutMillis = 2_000L) { fixture.activeCardNotificationOrNull() != null }
                    assertFallbackChannel(channel, channels, fixture, vibrationStore)
                    assertTrue(
                        "delivery-choice lookup must reach a failed store",
                        rejections.get() > 0 || vibrationStore.failedCommitCalls > 0,
                    )
                }
            } finally {
                notificationCandidateRetryDelaysMillis = oldDelays
                FailingUpgradeChannelRead.reset()
                installLocalStoreTestKeys()
            }
        }

    /** Android's old and new children are separate, even when both were copied from the old chat. */
    private class FallbackChannels(
        private val context: Context,
        private val account: String,
        private val old: String,
        head: String,
    ) {
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
        val parent = ConversationNotificationChannels.primaryMessageParent(isDm = false).id
        private val original = checkNotNull(conversationShortcutId(account, old))
        private val replacement = checkNotNull(conversationShortcutId(account, head))
        private val quiet = ConversationVibrationPattern.LONG
        val before = ConversationNotificationChannels.conversationChannelId(parent, original)
        val after = ConversationNotificationChannels.conversationChannelId(parent, replacement)
        val quietAfter = ConversationNotificationChannels.conversationChannelId(parent, replacement, quiet)

        /** Creates only the channel choices that already exist when the move begins. */
        fun seed(
            channel: FallbackChannel,
            vibrationStore: InMemorySharedPreferences,
        ) {
            when (channel) {
                FallbackChannel.Shared -> Unit
                FallbackChannel.Copied, FallbackChannel.ReadFailure -> seedAudibleChannel(original)
                FallbackChannel.UnblockedSuccessor -> {
                    manager.createNotificationChannel(
                        NotificationChannel(before, "Original chat", NotificationManager.IMPORTANCE_NONE).apply {
                            setConversationId(parent, original)
                        },
                    )
                    seedAudibleChannel(replacement)
                }
                FallbackChannel.SelectedQuiet -> {
                    seedAudibleChannel(original)
                    val quietBefore = ConversationNotificationChannels.conversationChannelId(parent, original, quiet)
                    manager.createNotificationChannel(
                        NotificationChannel(quietBefore, "Quiet pattern", NotificationManager.IMPORTANCE_LOW).apply {
                            setConversationId(parent, original)
                            setSound(null, null)
                            enableVibration(false)
                        },
                    )
                    ConversationVibrationPreferences(context).setPattern(account, old, quiet)
                    vibrationStore.failCommits = true
                }
            }
        }

        /** Only the selected predecessor child is blocked. Its unselected default still permits an alert. */
        fun seedBlockedPredecessor() {
            seedAudibleChannel(original)
            val blocked = ConversationNotificationChannels.conversationChannelId(parent, original, quiet)
            manager.createNotificationChannel(
                NotificationChannel(blocked, "Blocked pattern", NotificationManager.IMPORTANCE_NONE).apply {
                    setConversationId(parent, original)
                },
            )
            ConversationVibrationPreferences(context).setPattern(account, old, quiet)
        }

        /** Gives one default child a sound so a wrongly chosen child can actually alert. */
        private fun seedAudibleChannel(shortcut: String) {
            val id = ConversationNotificationChannels.conversationChannelId(parent, shortcut)
            manager.createNotificationChannel(
                NotificationChannel(id, "Existing chat", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setConversationId(parent, shortcut)
                    setSound(
                        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build(),
                    )
                },
            )
        }
    }

    /** The card remains redacted and any permitted alert uses the selected, existing child. */
    private fun assertFallbackChannel(
        channel: FallbackChannel,
        channels: FallbackChannels,
        fixture: NotificationBootstrapTestFixture,
        vibrationStore: InMemorySharedPreferences,
    ) {
        when (channel) {
            FallbackChannel.Shared -> assertQuietFallback(fixture, channels.parent, channels.after)
            FallbackChannel.Copied, FallbackChannel.UnblockedSuccessor ->
                assertAudibleRedactedFallback(fixture, channels.after)
            FallbackChannel.SelectedQuiet -> {
                val card = checkNotNull(fixture.activeCardNotificationOrNull())
                assertTrue("selected pattern save failed", vibrationStore.failedCommitCalls > 0)
                val defaultCopy = checkNotNull(channels.manager.getNotificationChannel(channels.after))
                assertEquals(NotificationManager.IMPORTANCE_DEFAULT, defaultCopy.importance)
                assertTrue(card.extras.getBoolean(EXTRA_CONTENT_REDACTED))
                assertEquals(channels.quietAfter, card.channelId)
                assertEquals(Notification.GROUP_ALERT_SUMMARY, card.groupAlertBehavior)
            }
            FallbackChannel.ReadFailure -> {
                assertEquals(false, FailingUpgradeChannelRead.failedOnMain)
                assertAudibleRedactedFallback(fixture, channels.after)
            }
        }
    }

    private fun assertAudibleRedactedFallback(
        fixture: NotificationBootstrapTestFixture,
        successorChannel: String,
    ) {
        val card = checkNotNull(fixture.activeCardNotificationOrNull())
        val context = fixture.appState.appContext
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
        val copied = checkNotNull(manager.getNotificationChannel(successorChannel))
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, copied.importance)
        assertEquals(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION), copied.sound)
        assertEquals(successorChannel, card.channelId)
        assertTrue(card.extras.getBoolean(EXTRA_CONTENT_REDACTED))
        assertTrue(
            card.extras
                .getCharSequence(Notification.EXTRA_TEXT)
                .toString()
                .contains(context.getString(R.string.notification_hidden_content)),
        )
        assertEquals("the copied child can alert", Notification.GROUP_ALERT_CHILDREN, card.groupAlertBehavior)
    }

    /** A quiet fallback uses the shared parent and leaves the child available for a later verified transfer. */
    private fun assertQuietFallback(
        fixture: NotificationBootstrapTestFixture,
        parent: String,
        after: String,
    ) {
        val card = checkNotNull(fixture.activeCardNotificationOrNull()) { "the quiet fallback must post a card" }
        val context = fixture.appState.appContext
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
        val text = card.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertTrue(text.contains(context.getString(R.string.notification_hidden_content)))
        assertEquals(parent, card.channelId)
        assertEquals(Notification.GROUP_ALERT_SUMMARY, card.groupAlertBehavior)
        assertNull(manager.getNotificationChannel(after))
    }

    /** The verified successor inherits the old Android channel's alerting behavior. */
    private fun assertQuietSuccessor(
        manager: NotificationManager,
        after: String,
        fixture: NotificationBootstrapTestFixture,
    ) {
        val restored = checkNotNull(manager.getNotificationChannel(after))
        assertEquals(NotificationManager.IMPORTANCE_LOW, restored.importance)
        assertNull(restored.sound)
        val card = checkNotNull(fixture.activeCardNotificationOrNull())
        assertEquals(after, card.channelId)
        assertFalse("a completed move posts the normal card", card.extras.getBoolean(EXTRA_CONTENT_REDACTED))
    }

    /** Uses a genuine conversation child instead of a default Android parent. */
    private fun seedQuietPredecessorChannel(
        manager: NotificationManager,
        channelId: String,
        parent: String,
        shortcut: String,
        importance: Int = NotificationManager.IMPORTANCE_LOW,
    ) {
        manager.createNotificationChannel(
            NotificationChannel(channelId, "Quiet chat", importance).apply {
                setConversationId(parent, shortcut)
                setSound(null, null)
            },
        )
    }
}

/** Fails one lookup on either child, without intercepting creation or the provider's channel inventory. */
@Implements(NotificationManager::class)
class FailingUpgradeChannelRead : ShadowNotificationManager() {
    @Implementation
    override fun getNotificationChannel(channelId: String): NotificationChannel? {
        if (channelId in watched && fail.compareAndSet(true, false)) {
            failedOnMain = Looper.myLooper() == Looper.getMainLooper()
            throw IllegalStateException("notification service unavailable")
        }
        return super.getNotificationChannel(channelId)
    }

    companion object {
        @Volatile private var watched = emptySet<String>()
        private val fail = AtomicBoolean()

        @Volatile var failedOnMain: Boolean? = null
            private set

        fun failOnceOn(vararg channelIds: String) {
            watched = channelIds.toSet()
            fail.set(true)
        }

        fun reset() {
            fail.set(false)
            watched = emptySet()
            failedOnMain = null
        }
    }
}
