package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.notifications.ConversationNotificationChannels
import dev.ipf.whitenoise.android.notifications.ConversationNotificationRoutingPreferences
import dev.ipf.whitenoise.android.notifications.ConversationNotificationScope
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPreferences
import dev.ipf.whitenoise.android.notifications.EXTRA_CONTENT_REDACTED
import dev.ipf.whitenoise.android.notifications.InMemorySharedPreferences
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.NotificationChannels
import dev.ipf.whitenoise.android.notifications.NotificationProfile
import dev.ipf.whitenoise.android.notifications.NotificationProfileChat
import dev.ipf.whitenoise.android.notifications.NotificationProfilePreferences
import dev.ipf.whitenoise.android.notifications.OverridableConversationNotificationCategory
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.notifications.overrideSharedPreferences
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Checks the Android channel selected by a first receipt while a verified move is still pending. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatUpgradeNotificationRoutingRetryTest {
    @Test
    fun firstPushWaitsForBlockedPredecessorPastItsRecordedIntermediate() =
        runBlocking {
            val context = applicationWithChannels()
            rememberPendingMove(context)
            val parent = ConversationNotificationChannels.primaryMessageParent(isDm = false).id
            val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
            seedChild(manager, parent, OLD)
            val successor = ConversationNotificationChannels.conversationChannelId(parent, shortcut(HEAD))
            val available = AtomicBoolean(false)
            val failures = AtomicInteger()
            withReceipt(
                context,
                beforePredecessorRead = {
                    if (!available.get()) {
                        failures.incrementAndGet()
                        error("predecessor read unavailable")
                    }
                },
            ) { fixture ->
                val readsBeforeReceipt = failures.get()
                fixture.runWithMainLooperPumping { fixture.appState.processNotificationUpdateForTest(fixture.update) }
                assertTrue("the receipt attempted the keyed predecessor read", failures.get() > readsBeforeReceipt)
                assertNull("no default channel may lock in", manager.getNotificationChannel(successor))
                assertNull(fixture.activeCardNotificationOrNull())
                available.set(true)
                awaitMainLooper { !fixture.appState.notificationCandidateGate.retries.hasPending }
                assertEquals(NotificationManager.IMPORTANCE_NONE, manager.getNotificationChannel(successor)?.importance)
            }
        }

    @Test
    fun firstRetryWithholdsCardWhileRecordedPredecessorBlockIsUnresolved() {
        verifyFirstRetryWithholdsCard(recordedDestinationResolvesTo = HEAD)
    }

    @Test
    fun firstRetryWithholdsCardWhenRecordedDestinationCannotBeVerified() {
        verifyFirstRetryWithholdsCard(recordedDestinationResolvesTo = null)
    }

    /** A later recorded predecessor keeps the unread receipt eligible after selection changes. */
    @Test
    fun laterRecordedPredecessorRetainsReceiptAfterUnrelatedLookupAndAccountSwitch() {
        verifyLaterRecordedPredecessorAfterSwitch(laterBlocked = false)
    }

    /** A later recorded predecessor still supplies its Android block after the first lookup fails. */
    @Test
    fun laterRecordedPredecessorBlockSurvivesEarlierFailedLookupAndAccountSwitch() {
        verifyLaterRecordedPredecessorAfterSwitch(laterBlocked = true)
    }

    /** A later journal entry may still lead to this receipt through another upgrade. */
    @Test
    fun laterIndirectPredecessorRetainsReceiptAfterSwitch() {
        verifyLaterRecordedPredecessorAfterSwitch(laterBlocked = false, destination = "dd44")
    }

    /** Changes account selection during the first keyed lookup, before the journal-only entry is read. */
    private fun verifyLaterRecordedPredecessorAfterSwitch(
        laterBlocked: Boolean,
        destination: String = HEAD,
    ) = runBlocking {
        val context = applicationWithChannels()
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
        val parent = ConversationNotificationChannels.primaryMessageParent(isDm = false).id
        val pausedRead = PausedPredecessorRead(fails = laterBlocked)
        withOneFastRetry {
            withReceipt(
                context,
                recordedDestinationResolvesTo = HEAD.takeIf { destination != HEAD },
                beforePredecessorRead = pausedRead::onRead,
                canSwitch = true,
                predecessorIsCurrent = !laterBlocked,
            ) { fixture ->
                val resources = ChatUpgradeResources(context)
                // The vibration inventory scans OLD before the journal-only predecessor.
                val vibration = ConversationVibrationPreferences(context)
                vibration.setPattern(ACCOUNT, OLD, ConversationVibrationPattern.LONG)
                assertEquals(destination, resources.begin(ACCOUNT, INTERMEDIATE, destination) { true })
                if (laterBlocked) {
                    assertEquals(HEAD, resources.begin(ACCOUNT, OLD, HEAD) { true })
                    seedChild(manager, parent, INTERMEDIATE)
                }
                receiveWhileSwitching(fixture, pausedRead)
                assertEquals(destination, resources.pendingEntries(ACCOUNT)[INTERMEDIATE])
                assertFallbackCard(fixture, parent, blocked = laterBlocked)
            }
        }
    }

    /** Repeated read failures delay a quiet unread card through the first retry. */
    @Test
    fun finalRetryPostsQuietlyWhenBothRecordedRouteLookupsStayUnavailable() {
        verifyUnresolvedRouteAtFinalRetry(blocked = false)
    }

    /** Android blocking still applies when the journaled predecessor cannot be verified. */
    @Test
    fun finalRetryHonorsTheUnresolvedPredecessorsAndroidBlock() = verifyUnresolvedRouteAtFinalRetry(blocked = true)

    /** A member mute on a possible predecessor can veto the last quiet card. */
    @Test
    fun finalRetryHonorsTheUnresolvedPredecessorsMemberMute() {
        verifyUnresolvedRouteAtFinalRetry(blocked = false, senderMuted = true, switchesAccount = true)
    }

    /** A still-signed-in account's receipt can use the fallback after its selection retires. */
    @Test
    fun finalRetryPostsQuietlyAfterSwitchDuringAnUnresolvedRouteLookup() {
        verifyUnresolvedRouteAtFinalRetry(blocked = false, switchesAccount = true)
    }

    /** A profile allowlist entry for an unresolved predecessor cannot allow the incoming chat. */
    @Test
    fun unresolvedPredecessorCannotGrantTheFinalFallbackAnAllowedProfileAlias() =
        verifyUnresolvedRouteAtFinalRetry(blocked = false, profileAllowsOnlyPredecessor = true)

    /** A recovered native route supplies delivery choices without reviving the previous selection's move. */
    @Test
    fun retryVerifiesRecordedIntermediateAfterAccountSwitchWithoutMovingPreferences() {
        verifyRouteAfterSwitch(existingChannel = false)
    }

    /** An ended selection cannot make an already-created successor channel audible. */
    @Test
    fun retryStaysQuietOnExistingSuccessorAfterSelectionEnds() {
        verifyRouteAfterSwitch(existingChannel = true)
    }

    /** Route verification after a switch cannot bypass the intermediate sender mute. */
    @Test
    fun recoveredRouteKeepsSenderMute() = verifyRouteAfterSwitch(existingChannel = false, intermediateMuted = true)

    /** A successor created before the retry still inherits the pending mute veto. */
    @Test
    fun existingChannelKeepsSenderMute() = verifyRouteAfterSwitch(existingChannel = true, intermediateMuted = true)

    /** A successful first read can also land after the selection has ended. */
    @Test
    fun firstReadKeepsMute() = verifyRouteAfterSwitch(existingChannel = false, intermediateMuted = true, fails = false)

    /** A partial transfer can leave a sender mute at the intermediate chat even after route verification. */
    private fun verifyRouteAfterSwitch(
        existingChannel: Boolean,
        intermediateMuted: Boolean = false,
        fails: Boolean = true,
    ) = runBlocking {
        val context = applicationWithChannels()
        val parent = ConversationNotificationChannels.primaryMessageParent(isDm = false).id
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
        val existing =
            if (existingChannel) seedChild(manager, parent, HEAD, NotificationManager.IMPORTANCE_DEFAULT) else null
        val pausedRead = PausedPredecessorRead(fails)
        val reads = AtomicInteger()
        // Neither a mute nor a permitted quiet card may wait for the long final delay.
        withFastRetries(listOf(20L, 60_000L)) {
            withReceipt(
                context,
                beforePredecessorRead = { if (reads.incrementAndGet() == 1) pausedRead.onRead() },
                canSwitch = true,
            ) { fixture ->
                rememberPendingMove(context)
                if (intermediateMuted) {
                    val sender = fixture.update.sender.accountIdHex
                    fixture.appState.setMemberMutedInGroup(ACCOUNT, INTERMEDIATE, sender, muted = true)
                }
                receiveWhileSwitching(fixture, pausedRead)
                assertEquals("only a failed lookup needs a second native read", if (fails) 2 else 1, reads.get())
                assertEquals(INTERMEDIATE, ChatUpgradeResources(context).pendingEntries(ACCOUNT)[OLD])
                assertFallbackCard(fixture, parent, blocked = intermediateMuted, existing = existing)
            }
        }
    }

    /** A transient failure reading an existing channel cannot route around its Android block. */
    @Test
    @Config(shadows = [FailingUpgradeChannelRead::class])
    fun fallbackRechecksTheIncomingAndroidBlockAfterItsPreliminaryReadFails() =
        runBlocking {
            val context = applicationWithChannels()
            val parent = ConversationNotificationChannels.primaryMessageParent(isDm = false).id
            val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
            try {
                withOneFastRetry {
                    withReceipt(context, beforePredecessorRead = { error("predecessor read unavailable") }) { fixture ->
                        ChatUpgradeResources(context).remember(ACCOUNT, listOf(OLD)) { true }
                        val incoming = seedChild(manager, parent, HEAD)
                        FailingUpgradeChannelRead.failOnceOn(incoming)
                        fixture.runWithMainLooperPumping {
                            fixture.appState.processNotificationUpdateForTest(fixture.update)
                        }
                        awaitMainLooper { !fixture.appState.notificationCandidateGate.retries.hasPending }
                        assertEquals(false, FailingUpgradeChannelRead.failedOnMain)
                        assertEquals(
                            NotificationManager.IMPORTANCE_NONE,
                            manager.getNotificationChannel(incoming)?.importance,
                        )
                        assertNull(
                            "the shared channel must honor the incoming channel's block",
                            fixture.activeCardNotificationOrNull(),
                        )
                    }
                }
            } finally {
                FailingUpgradeChannelRead.reset()
            }
        }

    /** A successor's existing child cannot bypass the unresolved predecessor's sender mute. */
    @Test
    fun existingSuccessorChannelStillHonorsJournaledMemberMute() {
        verifyUnresolvedRouteAtFinalRetry(blocked = false, senderMuted = true, existingChannel = true)
    }

    /** A previous transfer can move the channel block before finishing the folder write. */
    @Test
    fun intermediateBlockVetoesTheFinalFallback() {
        verifyUnresolvedRouteAtFinalRetry(blocked = true, blockedGroup = INTERMEDIATE)
    }

    /** A partial transfer may have already moved the user's notification mode to the intermediate chat. */
    @Test
    fun intermediateMentionsOnlyVetoesTheFinalFallback() {
        verifyUnresolvedRouteAtFinalRetry(blocked = false, mentionsOnly = true)
    }

    /** Keeps both route lookups unavailable through a two-attempt retry schedule. */
    private fun verifyUnresolvedRouteAtFinalRetry(
        blocked: Boolean,
        switchesAccount: Boolean = false,
        profileAllowsOnlyPredecessor: Boolean = false,
        senderMuted: Boolean = false,
        blockedGroup: String = OLD,
        existingChannel: Boolean = false,
        mentionsOnly: Boolean = false,
    ) = runBlocking {
        val context = applicationWithChannels()
        val parent = ConversationNotificationChannels.primaryMessageParent(isDm = false).id
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
        val pausedRead = PausedPredecessorRead(fails = true)
        val reads = AtomicInteger()
        if (blocked) seedChild(manager, parent, blockedGroup)
        val existing =
            if (existingChannel) seedChild(manager, parent, HEAD, NotificationManager.IMPORTANCE_DEFAULT) else null
        withFastRetries(listOf(20L, 20L)) {
            withReceipt(
                context,
                beforePredecessorRead = {
                    reads.incrementAndGet()
                    pausedRead.onRead()
                },
                canSwitch = switchesAccount,
            ) { fixture ->
                rememberPendingMove(context)
                if (mentionsOnly) {
                    fixture.appState.chatMutePreferences.setMode(ACCOUNT, INTERMEDIATE, ChatNotifyMode.MENTIONS_ONLY)
                }
                if (senderMuted) {
                    val sender = fixture.update.sender.accountIdHex
                    fixture.appState.setMemberMutedInGroup(ACCOUNT, OLD, sender, muted = true)
                }
                if (profileAllowsOnlyPredecessor) enableProfileForPredecessor(fixture.appState.notificationProfiles)
                val readsBeforeReceipt = reads.get()
                if (switchesAccount) {
                    receiveWhileSwitching(fixture, pausedRead)
                    assertTrue(
                        "the signed-in receipt retried the unavailable route",
                        reads.get() >= readsBeforeReceipt + 3,
                    )
                } else {
                    fixture.runWithMainLooperPumping {
                        fixture.appState.processNotificationUpdateForTest(fixture.update)
                    }
                    awaitMainLooper { !fixture.appState.notificationCandidateGate.retries.hasPending }
                    assertTrue("the receipt tried both retries", reads.get() >= readsBeforeReceipt + 3)
                }
                val veto = blocked || profileAllowsOnlyPredecessor || senderMuted || mentionsOnly
                assertFallbackCard(fixture, parent, veto, existing)
                assertEquals(INTERMEDIATE, ChatUpgradeResources(context).pendingEntries(ACCOUNT)[OLD])
            }
        }
    }

    /** Checks the final visible disposition and the absence of a new child channel. */
    private fun assertFallbackCard(
        fixture: NotificationBootstrapTestFixture,
        parent: String,
        blocked: Boolean,
        existing: String? = null,
    ) {
        val card = fixture.activeCardNotificationOrNull()
        if (blocked) {
            assertNull("the active delivery veto must suppress the receipt", card)
        } else {
            assertEquals("use the existing channel or its shared parent", existing ?: parent, card?.channelId)
            assertTrue(checkNotNull(card).extras.getBoolean(EXTRA_CONTENT_REDACTED))
            assertEquals(Notification.GROUP_ALERT_SUMMARY, card.groupAlertBehavior)
        }
        val child = ConversationNotificationChannels.conversationChannelId(parent, shortcut(HEAD))
        val context = RuntimeEnvironment.getApplication()
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
        val saved = manager.getNotificationChannel(child)
        assertEquals("fallback must not create or replace a child", existing, saved?.id)
        if (saved != null) assertEquals(NotificationManager.IMPORTANCE_DEFAULT, saved.importance)
    }

    /** Releases the native lookup only after the account change advances the cache epoch. */
    private suspend fun receiveWhileSwitching(
        fixture: NotificationBootstrapTestFixture,
        pausedRead: PausedPredecessorRead,
    ) = coroutineScope {
        pausedRead.armed.set(true)
        val receipt =
            async {
                fixture.runWithMainLooperPumping { fixture.appState.processNotificationUpdateForTest(fixture.update) }
            }
        try {
            withTimeout(8_000L) { pausedRead.started.await() }
            val app = fixture.appState
            val epoch = app.profileCacheLifetime.capture()
            assertEquals(ACCOUNT, app.activeAccountRef)
            assertTrue(fixture.runOnMainLooperPumping { app.setActiveAccount(OTHER_ACCOUNT) })
            assertEquals(OTHER_ACCOUNT, app.activeAccountRef)
            assertFalse(app.profileCacheLifetime.isCurrent(epoch))
        } finally {
            pausedRead.release.complete(Unit)
        }
        receipt.await()
        awaitMainLooper { !fixture.appState.notificationCandidateGate.retries.hasPending }
    }

    private fun verifyFirstRetryWithholdsCard(recordedDestinationResolvesTo: String?) =
        runBlocking {
            val context = applicationWithChannels()
            rememberPendingMove(context)
            val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
            val parent = ConversationNotificationChannels.primaryMessageParent(isDm = false).id
            seedChild(manager, parent, OLD)
            val failures = AtomicInteger()
            withOneFastRetry {
                withReceipt(
                    context,
                    recordedDestinationResolvesTo = recordedDestinationResolvesTo,
                    beforePredecessorRead = {
                        failures.incrementAndGet()
                        error("predecessor read unavailable")
                    },
                ) { fixture ->
                    val readsBeforeReceipt = failures.get()
                    fixture.runWithMainLooperPumping {
                        fixture.appState.processNotificationUpdateForTest(fixture.update)
                    }
                    awaitMainLooper { !fixture.appState.notificationCandidateGate.retries.hasPending }
                    assertTrue("the first retry rechecked the predecessor", failures.get() >= readsBeforeReceipt + 2)
                    assertNull(
                        "an unresolved predecessor block must not show a card",
                        fixture.activeCardNotificationOrNull(),
                    )
                }
            }
        }

    @Test
    fun unrelatedSharedMentionPostsNormallyWhenRecordedDestinationIsStillCurrent() =
        runBlocking {
            val context = applicationWithChannels()
            rememberPendingMove(context)
            val reads = AtomicInteger()
            val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
            withOneFastRetry {
                withReceipt(
                    context,
                    recordedDestinationResolvesTo = INTERMEDIATE,
                    beforePredecessorRead = {
                        reads.incrementAndGet()
                        error("predecessor read unavailable")
                    },
                ) { fixture ->
                    val readsBeforeReceipt = reads.get()
                    val update = fixture.update.copy(isMention = true)
                    val sender = update.sender.accountIdHex
                    fixture.appState.setMemberMutedInGroup(ACCOUNT, OLD, sender, muted = true)
                    fixture.runWithMainLooperPumping { fixture.appState.processNotificationUpdateForTest(update) }
                    awaitMainLooper { !fixture.appState.notificationCandidateGate.retries.hasPending }
                    val key = LocalNotificationFormatter.notificationDismissalKey(update)
                    val card =
                        manager.activeNotifications.singleOrNull { it.tag == key.tag && it.id == key.id }?.notification
                    assertTrue("receipt tried the recorded predecessor", reads.get() > readsBeforeReceipt)
                    assertEquals(NotificationChannelSpec.MENTIONS.id, card?.channelId)
                    assertFalse(
                        "another chat's upgrade must not redact the mention",
                        checkNotNull(card).extras.getBoolean(EXTRA_CONTENT_REDACTED),
                    )
                    assertEquals(Notification.GROUP_ALERT_CHILDREN, card.groupAlertBehavior)
                }
            }
        }

    @Test
    fun firstMentionUsesTheSavedSharedRouteWhileTheProfileMoveFails() =
        runBlocking {
            val profiles = InMemorySharedPreferences(mutateMemoryOnCommitFailure = false)
            val context =
                applicationWithChannels().overrideSharedPreferences(
                    NotificationProfilePreferences.SECURE_PREFERENCES_NAME,
                ) {
                    profiles
                }
            val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
            val parent = NotificationChannelSpec.MENTIONS.id
            val previousChild = seedChild(manager, parent, OLD)
            val routing = ConversationNotificationRoutingPreferences(context)
            val mentions = OverridableConversationNotificationCategory.MENTIONS
            val shared = ConversationNotificationScope.USE_GLOBAL_DEFAULT
            assertTrue(routing.set(shortcut(OLD), mentions, shared))
            ChatUpgradeResources(context).remember(ACCOUNT, listOf(OLD)) { true }

            withReceipt(context) { fixture ->
                enableProfileForPredecessor(fixture.appState.notificationProfiles)
                profiles.failCommits = true
                val update = fixture.update.copy(isMention = true)
                fixture.runWithMainLooperPumping { fixture.appState.processNotificationUpdateForTest(update) }
                awaitMainLooper(timeoutMillis = 4_000L) {
                    !fixture.appState.notificationCandidateGate.retries.hasPending
                }
                assertTrue("the profile move reached the failing save", profiles.failedCommitCalls > 0)
                assertEquals(shared, routing.get(shortcut(HEAD), mentions))
                assertEquals(
                    NotificationManager.IMPORTANCE_NONE,
                    manager.getNotificationChannel(previousChild)?.importance,
                )
                val key = LocalNotificationFormatter.notificationDismissalKey(update)
                val card =
                    manager.activeNotifications.singleOrNull { it.tag == key.tag && it.id == key.id }?.notification
                assertEquals("the unread mention must use the shared channel", parent, card?.channelId)
                assertTrue(checkNotNull(card).extras.getBoolean(EXTRA_CONTENT_REDACTED))
                assertEquals(Notification.GROUP_ALERT_SUMMARY, card.groupAlertBehavior)
            }
        }

    private fun applicationWithChannels(): Context {
        installLocalStoreTestKeys()
        val application = RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        NotificationChannels.ensureChannels(application)
        return application
    }

    /** Leaves the move journaled at the intermediate id while the native lookup is unavailable. */
    private suspend fun rememberPendingMove(context: Context) {
        val resources = ChatUpgradeResources(context)
        resources.remember(ACCOUNT, listOf(OLD)) { true }
        assertEquals(INTERMEDIATE, resources.begin(ACCOUNT, OLD, INTERMEDIATE) { true })
    }

    /** Runs a single retry so tests can observe its outcome without sleeping through the full schedule. */
    private suspend fun withOneFastRetry(check: suspend () -> Unit) = withFastRetries(listOf(20L), check)

    /** Checks the retry schedule without waiting through real delays. */
    private suspend fun withFastRetries(
        delays: List<Long>,
        check: suspend () -> Unit,
    ) {
        val original = notificationCandidateRetryDelaysMillis
        try {
            notificationCandidateRetryDelaysMillis = delays
            check()
        } finally {
            notificationCandidateRetryDelaysMillis = original
        }
    }

    private fun seedChild(
        manager: NotificationManager,
        parent: String,
        group: String,
        importance: Int = NotificationManager.IMPORTANCE_NONE,
    ): String {
        val shortcut = shortcut(group)
        val child = ConversationNotificationChannels.conversationChannelId(parent, shortcut)
        manager.createNotificationChannel(
            NotificationChannel(child, "Existing chat", importance).apply {
                setConversationId(parent, shortcut)
            },
        )
        return child
    }

    private fun enableProfileForPredecessor(profiles: NotificationProfilePreferences) {
        val allowed = setOf(NotificationProfileChat(ACCOUNT, OLD))
        val profile = NotificationProfile("saved", "Saved", allowed, false, null, 0L)
        assertTrue(profiles.save(profile))
        assertTrue(profiles.turnOn(profile.id, untilMs = null))
    }

    /** Starts a receipt fixture that can resolve or suspend either predecessor route. */
    private suspend fun withReceipt(
        context: Context,
        recordedDestinationResolvesTo: String? = null,
        beforePredecessorRead: () -> Unit = {},
        canSwitch: Boolean = false,
        predecessorIsCurrent: Boolean = false,
        check: suspend (NotificationBootstrapTestFixture) -> Unit,
    ) {
        val row = StateRecords.chatListRow(groupIdHex = HEAD, title = "Upgraded chat")
        val presented = MarmotWindowTestFakes.windowSnapshot(ChatListViewFfi.CHATS, listOf(row)).rows.single()
        val predecessor =
            if (predecessorIsCurrent) {
                val old = StateRecords.chatListRow(groupIdHex = OLD, title = "Original chat")
                MarmotWindowTestFakes.windowSnapshot(ChatListViewFfi.CHATS, listOf(old)).rows.single()
            } else {
                presented
            }
        val recorded =
            recordedDestinationResolvesTo?.let { group ->
                val destination = StateRecords.chatListRow(groupIdHex = group, title = "Recorded chat")
                MarmotWindowTestFakes.windowSnapshot(ChatListViewFfi.CHATS, listOf(destination)).rows.single()
            }
        NotificationBootstrapTestFixture(
            context = context,
            accounts =
                listOf(StateRecords.accountSummary(ACCOUNT, "aa")) +
                    listOf(StateRecords.accountSummary(OTHER_ACCOUNT, "dd")).takeIf { canSwitch }.orEmpty(),
            groupIdHex = HEAD,
            chatListRows = listOf(row),
            emitStartupNotification = false,
            onPresentedChatListRow = { label, id ->
                when {
                    label != ACCOUNT -> null
                    id == OLD -> predecessor.also { beforePredecessorRead() }
                    id == INTERMEDIATE -> recorded
                    else -> null
                }
            },
        ).use { fixture ->
            fixture.bootstrap()
            check(fixture)
        }
    }

    private fun shortcut(group: String) = checkNotNull(conversationShortcutId(ACCOUNT, group))

    private companion object {
        const val ACCOUNT = "account-a"
        const val OTHER_ACCOUNT = "account-d"
        const val OLD = "aa11"
        const val INTERMEDIATE = "bb22"
        const val HEAD = "cc33"
    }
}
