package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.InMemorySharedPreferences
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.NotificationChannelWriteGuard
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.ACCOUNT
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicReference

/** Newer choices remain authoritative when notification delivery and startup meet unfinished chat moves. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatUpgradeChoicePrecedenceTest {
    private val old = "aa11"
    private val intermediate = "bb22"
    private val latest = "cc33"

    @Test
    fun enablingSuccessorMessagesOverridesTheSamePredecessorSwitch() =
        withFixture { fixture ->
            val app = fixture.appState
            val alerts = app.conversationAlertPreferences
            assertTrue(alerts.setEnabled(ACCOUNT, old, NotificationChannelSpec.GROUP_MESSAGES, false))
            assertFalse(fixture.allowsFallbackFrom(old))
            assertTrue(alerts.setEnabled(ACCOUNT, latest, NotificationChannelSpec.GROUP_MESSAGES, true))
            assertTrue(fixture.allowsFallbackFrom(old))
        }

    @Test
    fun enablingSuccessorMessagesOverridesPredecessorMentionsOnly() =
        withFixture { fixture ->
            val app = fixture.appState
            val alerts = app.conversationAlertPreferences
            app.chatMutePreferences.setMode(ACCOUNT, old, ChatNotifyMode.MENTIONS_ONLY)
            assertFalse(fixture.allowsFallbackFrom(old))
            assertTrue(alerts.setEnabled(ACCOUNT, latest, NotificationChannelSpec.GROUP_MESSAGES, true))
            assertTrue(fixture.allowsFallbackFrom(old))
        }

    @Test
    fun selectedAccountRestoreCarriesIntermediateChoicesBeforeOlderOnes() =
        withRecordedMove { app ->
            val current = InviteAcceptanceTestData.group(false, null).copy(groupIdHex = latest)
            val previous =
                linkedMapOf(
                    old to current.copy(groupIdHex = old),
                    intermediate to current.copy(groupIdHex = intermediate),
                )
            val chats = ChatsController(app, ACCOUNT) { _, _ -> emptyList() }
            app.attachChatsController(chats)
            try {
                chats.groupRecordsById = mapOf(latest to current)
                chats.upgrades.read = { account, _ ->
                    assertEquals(ACCOUNT, account)
                    current
                }
                chats.restoreChatUpgrades(previous)
            } finally {
                app.attachChatsController(null)
                chats.onCleared()
            }
        }

    @Test
    fun firstPushCarriesIntermediateChoicesBeforeOlderOnes() =
        withRecordedMove { app ->
            val lookups = mutableListOf<String>()
            app.setMemberMutedInGroup(ACCOUNT, old, "a1".repeat(32), muted = true)
            app.memberMutePreferences.awaitPendingWrites()
            assertTrue(app.memberMutePreferences.groupIdsForAccount(ACCOUNT).contains(old))
            app.prepareChatPreferences(ACCOUNT, latest) { account, id ->
                assertEquals(ACCOUNT, account)
                lookups += id
                latest.takeIf { id == old || id == intermediate }
            }
            assertTrue(lookups.containsAll(listOf(old, intermediate)))
        }

    @Test
    fun firstPushPreservesTheChainWhileIntermediateLookupIsUnavailable() =
        withRecordedMove { app ->
            val resources = app.conversationAlertPreferences.resources
            val gates =
                app.prepareChatPreferences(ACCOUNT, latest) { _, id ->
                    check(id != intermediate) { "Intermediate lookup unavailable" }
                    latest
                }
            assertTrue(gates.any { it.move.previous == old })
            assertEquals(intermediate, resources.pendingEntries(ACCOUNT)[old])
            assertNull(app.conversationVibrationPreferences.explicitPattern(ACCOUNT, latest))

            app.prepareChatPreferences(ACCOUNT, latest) { _, _ -> latest }
        }

    /** A recovered intermediate lookup can dismiss a veto without caching the failed predecessor lookup. */
    @Test
    fun aDifferentRecordedDestinationRulesOutTheWaitingGate() =
        withFixture { fixture ->
            val app = fixture.appState
            val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
            val move = ChatUpgradeMove(owner, old, latest, null, NotificationChannelWriteGuard.captureEpoch())
            fixture.runWithMainLooperPumping {
                val result =
                    move.reconcileNotification(
                        app,
                        resolve = { _, id ->
                            check(id == intermediate) { "predecessor read unavailable" }
                            intermediate
                        },
                        recordedDestination = intermediate,
                        verifyWithoutMoving = true,
                    )
                assertTrue(result.ruledOut)
                assertFalse(result.complete)
                assertNull(result.postGate)
            }
        }

    @Test
    fun firstPushDoesNotCopyAChoiceFromAnUnrelatedIntermediateChat() =
        withFixture { fixture ->
            val app = fixture.appState
            val vibration = app.conversationVibrationPreferences
            val resources = app.conversationAlertPreferences.resources
            seedRecordedMove(app)

            fixture.runWithMainLooperPumping {
                app.prepareChatPreferences(ACCOUNT, latest) { _, id -> if (id == old) latest else "dd44" }
            }

            assertEquals(ConversationVibrationPattern.DOUBLE, vibration.explicitPattern(ACCOUNT, latest))
            assertEquals(ConversationVibrationPattern.SYSTEM_DEFAULT, vibration.explicitPattern(ACCOUNT, intermediate))
            assertTrue(resources.pendingEntries(ACCOUNT).isEmpty())
        }

    @Test
    fun scheduledMoveRefreshesItsDestinationBeforeCopyingOlderChoices() =
        runBlocking {
            installLocalStoreTestKeys()
            val modes = InMemorySharedPreferences()
            val app = appWithChatUpgradeNotificationStores(mapOf("whitenoise.chat_mute" to modes))
            val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
            val newest = "dd44"
            val resolved = AtomicReference(latest)
            val move = ChatUpgradeMove(owner, old, latest, null, NotificationChannelWriteGuard.captureEpoch())
            val jobs = checkNotNull(app.mutationsScope.coroutineContext[Job]).children.toSet()
            seedRecordedMove(app)
            app.chatMutePreferences.setMode(ACCOUNT, old, ChatNotifyMode.ALL)
            app.chatMutePreferences.setMode(ACCOUNT, intermediate, ChatNotifyMode.MENTIONS_ONLY)
            try {
                modes.failCommits = true
                assertFalse(move.reconcileNotification(app, { _, _ -> resolved.get() }).complete)
                assertTrue(modes.failedCommitCalls > 0)
                val retry = (checkNotNull(app.mutationsScope.coroutineContext[Job]).children.toSet() - jobs).single()
                resolved.set(newest)
                modes.failCommits = false
                awaitChatUpgradeMigration("the original scheduled move must finish against the newly verified chat") {
                    retry.isCompleted
                }
                val vibration = app.conversationVibrationPreferences
                assertNull(vibration.explicitPattern(ACCOUNT, latest))
                assertEquals(ConversationVibrationPattern.SYSTEM_DEFAULT, vibration.explicitPattern(ACCOUNT, newest))
            } finally {
                app.ownedScopeJobs().forEach { it.cancel() }
            }
        }

    /** Evaluate the same predecessor policy used by a waiting receipt. */
    private fun NotificationBootstrapTestFixture.allowsFallbackFrom(previous: String): Boolean =
        appState.shouldPostNotification(
            update,
            engineMuted = false,
            fallbackPredecessors = NotificationUpgradePredecessors(setOf(previous)),
        )

    /** The journal still points to B, while MDK now authenticates C for both predecessors. */
    private fun withRecordedMove(restore: suspend (WhiteNoiseAppState) -> Unit) =
        withFixture { fixture ->
            val app = fixture.appState
            seedRecordedMove(app)

            fixture.runWithMainLooperPumping { restore(app) }

            assertEquals(
                ConversationVibrationPattern.SYSTEM_DEFAULT,
                app.conversationVibrationPreferences.explicitPattern(ACCOUNT, latest),
            )
            val pending = app.conversationAlertPreferences.resources.pendingEntries(ACCOUNT)
            assertTrue(pending.isEmpty())
        }

    /** A recorded move can outlive a choice already saved on its first successor. */
    private fun seedRecordedMove(app: WhiteNoiseAppState) {
        val vibration = app.conversationVibrationPreferences
        vibration.setPattern(ACCOUNT, old, ConversationVibrationPattern.DOUBLE)
        vibration.setPattern(ACCOUNT, intermediate, ConversationVibrationPattern.SYSTEM_DEFAULT)
        val resources = app.conversationAlertPreferences.resources
        assertEquals(intermediate, resources.begin(ACCOUNT, old, intermediate) { true })
    }

    /** Keep the test owner selected and leave notification ingestion under the test's control. */
    private fun withFixture(test: suspend (NotificationBootstrapTestFixture) -> Unit) =
        runBlocking {
            installLocalStoreTestKeys()
            NotificationBootstrapTestFixture(
                context = RuntimeEnvironment.getApplication(),
                accounts = listOf(StateRecords.accountSummary(ACCOUNT, "aa")),
                groupIdHex = latest,
                emitStartupNotification = false,
            ).use { fixture ->
                fixture.bootstrap()
                test(fixture)
            }
        }
}
