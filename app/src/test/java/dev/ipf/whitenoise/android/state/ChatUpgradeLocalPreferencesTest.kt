package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.notifications.InMemorySharedPreferences
import dev.ipf.whitenoise.android.notifications.NotificationProfile
import dev.ipf.whitenoise.android.notifications.NotificationProfileChat
import dev.ipf.whitenoise.android.notifications.NotificationProfilePreferences
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.OTHER_ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.appState
import dev.ipf.whitenoise.android.translation.TRANSLATION_ENABLED_SETTING
import dev.ipf.whitenoise.android.translation.TRANSLATION_PREFERENCES_NAME
import dev.ipf.whitenoise.android.translation.TRANSLATION_TARGET_SETTING
import dev.ipf.whitenoise.android.translation.TranslationPreferences
import dev.ipf.whitenoise.android.ui.conversation.WAVE_DISMISSAL_PREFERENCES_NAME
import dev.ipf.whitenoise.android.ui.conversation.loadWaveHiDismissal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.security.ProviderException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/** Verifies all remaining device-local per-chat preferences survive MLS group upgrades (#5402). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatUpgradeLocalPreferencesTest {
    private val old = "aa11"
    private val head = "bb22"
    private val agentA = "a1".repeat(32)
    private val agentB = "b2".repeat(32)
    private val waveMsg = "deadbeef01"
    private val hiddenOld = "1111111111111111"
    private val hiddenHead = "2222222222222222"

    @Test
    fun upgradeMovesAllEightRemainingLocalPerChatStoresAndLeavesOtherAccountsUntouched() =
        runTest {
            val app = appState()
            val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
            seedAllEightStores(app, ACCOUNT, old, agentA, 0xFF112233L, 0xFF445566L)
            seedAllEightStores(app, OTHER_ACCOUNT, old, agentB, 0xFF778899L, 0xFF102030L)

            assertTrue(old in app.chatPreferenceIds(ACCOUNT, emptyList()))
            assertTrue(old in app.notificationPreferenceIds(ACCOUNT, emptyList()))

            assertTrue(app.moveChatPreferences(owner, old, head))

            assertMainPrefsMoved(app)
            assertSeparateStoresMoved(app)
        }

    @Test
    fun memoryFirstFailuresRetryAllThreeWritesBeforeRetiringTheMove() =
        runTest {
            val main = InMemorySharedPreferences()
            val wave = InMemorySharedPreferences()
            val translation = InMemorySharedPreferences()
            val app =
                appWithChatUpgradeNotificationStores(
                    mapOf(
                        "whitenoise" to main,
                        WAVE_DISMISSAL_PREFERENCES_NAME to wave,
                        TRANSLATION_PREFERENCES_NAME to translation,
                    ),
                )
            val accountPrefix = "${ACCOUNT.length}:$ACCOUNT:"
            val oldWave = "$accountPrefix$old:$waveMsg"
            val newWave = "$accountPrefix$head:$waveMsg"
            val resources = app.conversationAlertPreferences.resources
            app.agentMessageTargetPreferences.updateTarget(ACCOUNT, old, agentA)
            assertTrue(wave.edit().putBoolean(oldWave, true).commit())
            TranslationPreferences(app.appContext).setOutgoingTarget(ACCOUNT, old, "fr")
            resources.remember(ACCOUNT, listOf(old)) { true }
            val stores = listOf(main, wave, translation)
            try {
                stores.forEach { it.failCommits = true }
                app.prepareChatPreferences(ACCOUNT, head) { _, id -> head.takeIf { id == old } }
                assertTrue(stores.all { it.failedCommitCalls > 0 })
                assertEquals(setOf(old), resources.pending(ACCOUNT))
            } finally {
                stores.forEach { it.failCommits = false }
            }
            awaitChatUpgradeMigration("the pending move retired once each save was durable") {
                resources.pending(ACCOUNT).isEmpty()
            }

            stores.forEach(InMemorySharedPreferences::restart)
            assertEquals(agentA, app.agentMessageTargetPreferences.targetPubkeyHex(ACCOUNT, head))
            assertNull(app.agentMessageTargetPreferences.targetPubkeyHex(ACCOUNT, old))
            assertTrue(wave.getBoolean(newWave, false))
            assertFalse(wave.getBoolean(oldWave, false))
            val restored = TranslationPreferences(app.appContext)
            assertEquals("fr", restored.outgoingTarget(ACCOUNT, head))
            assertNull(restored.outgoingTarget(ACCOUNT, old))
        }

    /** Checks that main-preference and scoped chat choices moved to the successor; the other account keeps its own. */
    private suspend fun assertMainPrefsMoved(app: WhiteNoiseAppState) {
        assertNull(app.scopedSettings.explicit(BUBBLE_COLORS_SETTING, chat(app, ACCOUNT, old)))
        assertEquals(
            bubbles(0xFF112233L, 0xFF445566L),
            app.scopedSettings.explicit(BUBBLE_COLORS_SETTING, chat(app, ACCOUNT, head)),
        )
        assertEquals(
            bubbles(0xFF778899L, 0xFF102030L),
            app.scopedSettings.explicit(BUBBLE_COLORS_SETTING, chat(app, OTHER_ACCOUNT, old)),
        )
        assertTrue(app.collapseLongMessagesInGroup(old))
        assertFalse(app.collapseLongMessagesInGroup(head))
        assertFalse(app.collapseLongMessagesInGroup(old, OTHER_ACCOUNT))
        assertNull(app.wideGroupMessagesForChat(old, ACCOUNT).explicitValue)
        assertEquals(true, app.wideGroupMessagesForChat(head, ACCOUNT).explicitValue)
        assertEquals(true, app.wideGroupMessagesForChat(old, OTHER_ACCOUNT).explicitValue)
        assertNull(app.agentMessageTargetPreferences.targetPubkeyHex(ACCOUNT, old))
        assertEquals(agentA, app.agentMessageTargetPreferences.targetPubkeyHex(ACCOUNT, head))
        assertEquals(agentB, app.agentMessageTargetPreferences.targetPubkeyHex(OTHER_ACCOUNT, old))
    }

    private suspend fun assertSeparateStoresMoved(app: WhiteNoiseAppState) {
        val oldWave = loadWaveHiDismissal(app.appContext, "${ACCOUNT.length}:$ACCOUNT:$old:$waveMsg")
        val headWave = loadWaveHiDismissal(app.appContext, "${ACCOUNT.length}:$ACCOUNT:$head:$waveMsg")
        val otherWave = loadWaveHiDismissal(app.appContext, "${OTHER_ACCOUNT.length}:$OTHER_ACCOUNT:$old:$waveMsg")
        assertFalse(oldWave.dismissed)
        assertTrue(headWave.dismissed)
        assertTrue(otherWave.dismissed)

        val translation = TranslationPreferences(app.appContext)
        assertNull(app.scopedSettings.explicit(TRANSLATION_ENABLED_SETTING, chat(app, ACCOUNT, old)))
        assertNull(app.scopedSettings.explicit(TRANSLATION_TARGET_SETTING, chat(app, ACCOUNT, old)))
        assertNull(translation.outgoingTarget(ACCOUNT, old))
        assertEquals(true, app.scopedSettings.explicit(TRANSLATION_ENABLED_SETTING, chat(app, ACCOUNT, head)))
        assertEquals("es", app.scopedSettings.explicit(TRANSLATION_TARGET_SETTING, chat(app, ACCOUNT, head)))
        assertEquals("fr", translation.outgoingTarget(ACCOUNT, head))
        assertEquals(true, app.scopedSettings.explicit(TRANSLATION_ENABLED_SETTING, chat(app, OTHER_ACCOUNT, old)))

        assertTrue(app.hiddenMessageIdsInGroup(ACCOUNT, old).isEmpty())
        assertEquals(setOf(hiddenOld), app.hiddenMessageIdsInGroup(ACCOUNT, head))
        assertEquals(setOf(hiddenOld), app.hiddenMessageIdsInGroup(OTHER_ACCOUNT, old))

        val workProfile =
            app.notificationProfiles.state.value.profiles
                .single { it.id == "upgrade-profile" }
        assertFalse(NotificationProfileChat(ACCOUNT, old) in workProfile.allowedChats)
        assertTrue(NotificationProfileChat(ACCOUNT, head) in workProfile.allowedChats)
        assertTrue(NotificationProfileChat(OTHER_ACCOUNT, old) in workProfile.allowedChats)
    }

    /** Choices already saved on the successor win over the moved ones; hidden messages from both stay hidden. */
    @Test
    fun upgradePreservesNewerHeadChoicesAndUnionsHiddenMessages() =
        runTest {
            val app = appState()
            val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
            seedAllEightStores(app, ACCOUNT, old, agentA, 0xFF112233L, 0xFF445566L)

            // Newer head choices already saved before the late upgrade finishes.
            app.scopedSettings
                .set(BUBBLE_COLORS_SETTING, chat(app, ACCOUNT, head), bubbles(0xFFAA0000L, null))
                .getOrThrow()
            app.scopedSettings.set(WIDE_GROUP_MESSAGES_SETTING, chat(app, ACCOUNT, head), false).getOrThrow()
            app.scopedSettings.set(LONG_MESSAGE_COLLAPSE_SETTING, chat(app, ACCOUNT, head), true).getOrThrow()
            app.agentMessageTargetPreferences.updateTarget(ACCOUNT, head, agentB)
            app.scopedSettings.set(TRANSLATION_ENABLED_SETTING, chat(app, ACCOUNT, head), false).getOrThrow()
            app.scopedSettings.set(TRANSLATION_TARGET_SETTING, chat(app, ACCOUNT, head), "de").getOrThrow()
            TranslationPreferences(app.appContext).setOutgoingTarget(ACCOUNT, head, "de")
            assertTrue(app.hideMessageForMe(ACCOUNT, head, hiddenHead))

            assertTrue(app.moveChatPreferences(owner, old, head))

            assertEquals(
                bubbles(0xFFAA0000L, null),
                app.scopedSettings.explicit(BUBBLE_COLORS_SETTING, chat(app, ACCOUNT, head)),
            )
            assertEquals(false, app.wideGroupMessagesForChat(head, ACCOUNT).explicitValue)
            assertEquals(true, app.longMessageCollapseForChat(head, ACCOUNT).explicitValue)
            assertEquals(agentB, app.agentMessageTargetPreferences.targetPubkeyHex(ACCOUNT, head))
            assertEquals(false, app.scopedSettings.explicit(TRANSLATION_ENABLED_SETTING, chat(app, ACCOUNT, head)))
            assertEquals("de", app.scopedSettings.explicit(TRANSLATION_TARGET_SETTING, chat(app, ACCOUNT, head)))
            assertEquals("de", TranslationPreferences(app.appContext).outgoingTarget(ACCOUNT, head))
            // Hidden messages merge as a union so hides from neither old nor head are dropped.
            assertEquals(setOf(hiddenOld, hiddenHead), app.hiddenMessageIdsInGroup(ACCOUNT, head))
        }

    @Test
    fun keystoreFailureOnHiddenMessagesOrProfilesKeepsUpgradePendingForRetry() =
        runTest {
            val app = appState()
            val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
            assertTrue(app.hideMessageForMe(ACCOUNT, old, hiddenOld))
            assertTrue(
                app.notificationProfiles.save(
                    NotificationProfile(
                        id = "retry-profile",
                        name = "Retry",
                        allowedChats = setOf(NotificationProfileChat(ACCOUNT, old)),
                        allowMentions = false,
                        schedule = null,
                        createdAtMs = 1L,
                    ),
                ),
            )
            try {
                MessageHideSecureStore.installKeyProvider(
                    object : SecureStoreKeyProvider {
                        override fun secretKey(): Nothing = throw java.security.ProviderException("locked")
                    },
                )
                assertFalse(app.moveChatPreferences(owner, old, head))
                assertTrue(old in ChatUpgradeResources(app.appContext).pending(ACCOUNT))
                val movedProfileDuringFailure =
                    app.notificationProfiles.state.value.profiles
                        .single { it.id == "retry-profile" }
                assertTrue(NotificationProfileChat(ACCOUNT, head) in movedProfileDuringFailure.allowedChats)
                assertFalse(NotificationProfileChat(ACCOUNT, old) in movedProfileDuringFailure.allowedChats)
            } finally {
                installLocalStoreTestKeys()
            }

            assertTrue(app.moveChatPreferences(owner, old, head))
            assertEquals(setOf(hiddenOld), app.hiddenMessageIdsInGroup(ACCOUNT, head))
            val profile =
                app.notificationProfiles.state.value.profiles
                    .single { it.id == "retry-profile" }
            assertTrue(NotificationProfileChat(ACCOUNT, head) in profile.allowedChats)
        }

    @Test
    fun recoveredNotificationProfileReconcilesBeforeFirstSuccessorNotification() =
        runTest {
            val failKey = AtomicBoolean(false)
            val context = RuntimeEnvironment.getApplication()
            try {
                NotificationProfilePreferences.installKeyProvider(toggleableKeyProvider(failKey))
                val seeder = NotificationProfilePreferences(context)
                assertTrue(
                    seeder.save(
                        NotificationProfile(
                            id = "work-profile",
                            name = "Work",
                            allowedChats = setOf(NotificationProfileChat(ACCOUNT, old)),
                            allowMentions = false,
                            schedule = null,
                            createdAtMs = 1L,
                        ),
                    ),
                )
                assertTrue(seeder.turnOn("work-profile", untilMs = null))

                failKey.set(true)
                val restarted = appState()
                val profilesState = restarted.notificationProfiles.state.value
                assertTrue(profilesState.profiles.isEmpty())

                failKey.set(false)
                restarted.prepareChatPreferences(ACCOUNT, head) { _, id -> if (id == old) head else null }

                val active = checkNotNull(restarted.notificationProfiles.active())
                val work = active.profile
                assertEquals("work-profile", work.id)
                assertFalse(NotificationProfileChat(ACCOUNT, old) in work.allowedChats)
                assertTrue(NotificationProfileChat(ACCOUNT, head) in work.allowedChats)
            } finally {
                installLocalStoreTestKeys()
            }
        }

    @Test
    fun coldStartHiddenMessageKeystoreFailureRetriesWithBackoffAndUpdatesOpenTimeline() =
        runTest {
            val app = appState()
            val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
            assertTrue(app.hideMessageForMe(ACCOUNT, old, hiddenOld))
            val successor = InviteAcceptanceTestData.group(false, null).copy(groupIdHex = head)
            val visibleId = "4444444444444444"
            val chats = ChatsController(app, ACCOUNT) { _, _ -> emptyList() }
            val controller = ConversationController(appState = app, initialGroup = successor)
            app.attachChatsController(chats)
            app.attachConversationController(controller)
            try {
                // Open successor timeline publishes before cold-start discovery records the Keystore failure.
                controller.testRefreshCurrentTimeline(ACCOUNT) { successorTimelinePage(visibleId) }
                assertEquals(listOf(hiddenOld, visibleId), controller.timeline.map { it.record.messageIdHex })

                chats.groupRecordsById = mapOf(head to successor)
                chats.upgrades.read = { _, id ->
                    if (id == old) successor else InviteAcceptanceTestData.group(false, null).copy(groupIdHex = id)
                }
                val scheduledAttempts = mutableListOf<Int>()
                chats.upgrades.discoveryRetryDelayMillis = { attempt ->
                    scheduledAttempts += attempt
                    25L * (attempt + 1)
                }
                val prefix = checkNotNull(MessageHidePreferences.accountKeyPrefix(ACCOUNT))
                try {
                    MessageHideSecureStore.installKeyProvider(failingKeyProvider())
                    assertTrue(runCatching { app.hiddenMessagesStore.groupIdsForAccount(prefix) }.isFailure)
                    chats.restoreChatUpgrades(emptyMap())
                    assertTrue(app.chatMuteOwner.upgrades.needsDiscoveryRetry(ACCOUNT, owner))
                    assertTrue(chats.upgrades.hasScheduledDiscoveryRetry())
                    assertEquals(listOf(0), scheduledAttempts)
                } finally {
                    installLocalStoreTestKeys()
                }

                // Without forcing another store read or group update, the scheduled backoff updates the open timeline.
                awaitOnMainLooper { controller.timeline.map { it.record.messageIdHex } == listOf(visibleId) }
                assertFalse(app.chatMuteOwner.upgrades.needsDiscoveryRetry(ACCOUNT, owner))
                assertFalse(chats.upgrades.hasScheduledDiscoveryRetry())
                assertEquals(setOf(hiddenOld), app.hiddenMessageIdsInGroup(ACCOUNT, head))
                assertTrue(app.hiddenMessageIdsInGroup(ACCOUNT, old).isEmpty())
            } finally {
                app.detachConversationController(controller)
                controller.onCleared()
                app.attachChatsController(null)
                chats.onCleared()
            }
        }

    @Test
    fun scheduledColdStartDiscoveryRetryCancelsWhenChatListBindingChanges() =
        runTest {
            val app = appState()
            val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
            assertTrue(app.hideMessageForMe(ACCOUNT, old, hiddenOld))
            val chats = ChatsController(app, ACCOUNT) { _, _ -> emptyList() }
            app.attachChatsController(chats)
            try {
                chats.upgrades.discoveryRetryDelayMillis = { 10_000L }
                try {
                    MessageHideSecureStore.installKeyProvider(failingKeyProvider())
                    chats.restoreChatUpgrades(emptyMap())
                    assertTrue(app.chatMuteOwner.upgrades.needsDiscoveryRetry(ACCOUNT, owner))
                    assertTrue(chats.upgrades.hasScheduledDiscoveryRetry())
                } finally {
                    installLocalStoreTestKeys()
                }

                chats.advanceBindEpoch()
                assertFalse(chats.upgrades.hasScheduledDiscoveryRetry())
            } finally {
                app.attachChatsController(null)
                chats.onCleared()
            }
        }

    @Test
    fun moveHiddenMessagesRepublishesAlreadyPublishedSuccessorConversationTimeline() =
        runTest {
            val app = appState()
            assertTrue(app.hideMessageForMe(ACCOUNT, old, hiddenOld))
            val successor = InviteAcceptanceTestData.group(false, null).copy(groupIdHex = head)
            val visibleId = "3333333333333333"
            val controller = ConversationController(appState = app, initialGroup = successor)
            app.attachConversationController(controller)
            try {
                controller.testRefreshCurrentTimeline(ACCOUNT) { successorTimelinePage(visibleId) }
                assertEquals(listOf(hiddenOld, visibleId), controller.timeline.map { it.record.messageIdHex })

                val moveJob = async(Dispatchers.Default) { app.moveHiddenMessagesForGroup(ACCOUNT, old, head) }
                awaitOnMainLooper { moveJob.isCompleted }
                moveJob.await()
                assertEquals(listOf(visibleId), controller.timeline.map { it.record.messageIdHex })
            } finally {
                app.detachConversationController(controller)
                controller.onCleared()
            }
        }

    /**
     * A legacy chat choice the account has not imported yet is discovered at cold start and moves with the chat, so the
     * import gives it to the successor. A different account ID bound to the same label keeps its own chat values.
     */
    @Test
    fun pendingLegacyWideChoiceMovesToSuccessorForTheExactOwner() =
        runTest {
            val app = appState()
            val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
            val legacy = { id: String -> "${WideGroupMessagesPreferences.CHAT_KEY_PREFIX}$ACCOUNT:$id" }
            app.preferences
                .edit()
                .putBoolean(legacy(old), true)
                .commit()
            val reused = SettingScope.Chat(SettingOwner(ACCOUNT, "cc"), old)
            app.scopedSettings.set(WIDE_GROUP_MESSAGES_SETTING, reused, false).getOrThrow()
            assertTrue(old in app.chatPreferenceIds(ACCOUNT, emptyList()))

            assertTrue(app.moveChatPreferences(owner, old, head))

            assertFalse(app.preferences.contains(legacy(old)))
            assertEquals(true, app.preferences.all[legacy(head)])
            assertEquals(true, app.wideGroupMessagesForChat(head, ACCOUNT).value)
            app.migrateScopedSettings().getOrThrow()
            assertNull(app.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, chat(app, ACCOUNT, old)))
            assertEquals(true, app.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, chat(app, ACCOUNT, head)))
            assertEquals(false, app.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, reused))
        }

    @Test
    fun incompleteLegacyHiddenMessageMigrationFailsMoveAndDiscovery() {
        val context = RuntimeEnvironment.getApplication().applicationContext
        val backing = context.getSharedPreferences("legacy-hide-fail-test", Context.MODE_PRIVATE)
        backing.edit().clear().commit()
        val oldKey = checkNotNull(MessageHidePreferences.preferenceKey(ACCOUNT, old))
        val newKey = checkNotNull(MessageHidePreferences.preferenceKey(ACCOUNT, head))
        val prefix = checkNotNull(MessageHidePreferences.accountKeyPrefix(ACCOUNT))
        backing.edit().putStringSet(oldKey, setOf(hiddenOld)).commit()

        val failingCommitPrefs =
            object : SharedPreferences by backing {
                override fun edit(): SharedPreferences.Editor =
                    object : SharedPreferences.Editor by backing.edit() {
                        override fun commit(): Boolean = false
                    }
            }
        val store = MessageHideSecureStore.forPreferences(failingCommitPrefs)

        assertThrows(IllegalStateException::class.java) { store.moveGroup(oldKey, newKey) }
        assertThrows(IllegalStateException::class.java) { store.groupIdsForAccount(prefix) }
    }

    @Test
    fun cancellingHiddenMessageMoveStillUpdatesInMemoryCacheAtomically() =
        runTest {
            val key = SecretKeySpec(ByteArray(32) { (51 + it).toByte() }, "AES")
            val gateActive = AtomicBoolean(false)
            val enteredStore = CountDownLatch(1)
            val allowFinish = CountDownLatch(1)
            val app = appState()
            try {
                MessageHideSecureStore.installKeyProvider(
                    object : SecureStoreKeyProvider {
                        override fun secretKey(): SecretKey {
                            if (gateActive.compareAndSet(true, false)) {
                                enteredStore.countDown()
                                assertTrue(allowFinish.await(5, TimeUnit.SECONDS))
                            }
                            return key
                        }
                    },
                )
                assertTrue(app.hideMessageForMe(ACCOUNT, old, hiddenOld))
                assertTrue(app.hideMessageForMe(ACCOUNT, head, hiddenHead))
                assertEquals(setOf(hiddenHead), app.hiddenMessageIdsInGroup(ACCOUNT, head))

                gateActive.set(true)
                val moveJob = launch(Dispatchers.Default) { app.moveHiddenMessagesForGroup(ACCOUNT, old, head) }
                assertTrue(enteredStore.await(5, TimeUnit.SECONDS))
                moveJob.cancel()
                allowFinish.countDown()
                moveJob.join()

                assertEquals(setOf(hiddenOld, hiddenHead), app.hiddenMessageIdsInGroup(ACCOUNT, head))
                assertTrue(app.hiddenMessageIdsInGroup(ACCOUNT, old).isEmpty())
            } finally {
                installLocalStoreTestKeys()
            }
        }

    private fun successorTimelinePage(visibleId: String): TimelinePageFfi =
        TimelinePageFfi(
            messages =
                listOf(
                    stateBTimelineRecord().copy(messageIdHex = hiddenOld, groupIdHex = head),
                    stateBTimelineRecord().copy(
                        messageIdHex = visibleId,
                        groupIdHex = head,
                        timelineAt = 2uL,
                    ),
                ),
            hasMoreBefore = false,
            hasMoreAfter = false,
        )

    private fun awaitOnMainLooper(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            shadowOf(RuntimeEnvironment.getApplication().mainLooper).idleFor(Duration.ofMillis(10L))
            if (condition()) return
            assertTrue("Timed out waiting for main looper condition", System.nanoTime() < deadline)
            Thread.sleep(10L)
        }
    }

    private fun failingKeyProvider(): SecureStoreKeyProvider =
        object : SecureStoreKeyProvider {
            override fun secretKey(): Nothing = throw ProviderException("locked")
        }

    private fun toggleableKeyProvider(fail: AtomicBoolean): SecureStoreKeyProvider =
        object : SecureStoreKeyProvider {
            private val key = SecretKeySpec(ByteArray(32) { (41 + it).toByte() }, "AES")

            override fun secretKey(): SecretKey {
                if (fail.get()) throw ProviderException("locked")
                return key
            }
        }

    /** Bubble colours with only the Light pair set to [mine] and [other]. */
    private fun bubbles(
        mine: Long?,
        other: Long?,
    ) = BubbleColors.THEME.with(BubbleTheme.Light, BubbleColorPair(mine, other))

    private fun chat(
        app: WhiteNoiseAppState,
        account: String,
        groupId: String,
    ) = SettingScope.Chat(checkNotNull(app.settingOwner(account)), groupId)

    private suspend fun seedAllEightStores(
        app: WhiteNoiseAppState,
        account: String,
        groupId: String,
        agentHex: String,
        mineColor: Long,
        otherColor: Long,
    ) {
        app.scopedSettings
            .set(BUBBLE_COLORS_SETTING, chat(app, account, groupId), bubbles(mineColor, otherColor))
            .getOrThrow()
        app.scopedSettings.set(LONG_MESSAGE_COLLAPSE_SETTING, chat(app, account, groupId), false).getOrThrow()
        app.scopedSettings.set(WIDE_GROUP_MESSAGES_SETTING, chat(app, account, groupId), true).getOrThrow()
        app.agentMessageTargetPreferences.updateTarget(account, groupId, agentHex)
        app.appContext
            .getSharedPreferences(WAVE_DISMISSAL_PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("${account.length}:$account:$groupId:$waveMsg", true)
            .commit()
        app.scopedSettings.set(TRANSLATION_ENABLED_SETTING, chat(app, account, groupId), true).getOrThrow()
        app.scopedSettings.set(TRANSLATION_TARGET_SETTING, chat(app, account, groupId), "es").getOrThrow()
        TranslationPreferences(app.appContext).setOutgoingTarget(account, groupId, "fr")
        assertTrue(app.hideMessageForMe(account, groupId, hiddenOld))
        val existing =
            app.notificationProfiles.state.value.profiles
                .firstOrNull { it.id == "upgrade-profile" }
        val chats = existing?.allowedChats.orEmpty() + NotificationProfileChat(account, groupId)
        assertTrue(
            app.notificationProfiles.save(
                NotificationProfile(
                    id = "upgrade-profile",
                    name = "Work",
                    allowedChats = chats,
                    allowMentions = false,
                    schedule = null,
                    createdAtMs = 1L,
                ),
            ),
        )
    }
}
