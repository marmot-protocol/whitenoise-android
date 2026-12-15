package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.notifications.NotificationProfile
import dev.ipf.whitenoise.android.notifications.NotificationProfileChat
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.OTHER_ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.appState
import dev.ipf.whitenoise.android.translation.TranslationOverride
import dev.ipf.whitenoise.android.translation.TranslationPreferences
import dev.ipf.whitenoise.android.ui.conversation.WAVE_DISMISSAL_PREFERENCES_NAME
import dev.ipf.whitenoise.android.ui.conversation.loadWaveHiDismissal
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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

    private suspend fun assertMainPrefsMoved(app: WhiteNoiseAppState) {
        assertNull(BubbleColorPreferences.readChatColor(app.preferences, ACCOUNT, old, BubbleSide.Mine))
        assertNull(BubbleColorPreferences.readChatColor(app.preferences, ACCOUNT, old, BubbleSide.Other))
        assertEquals(0xFF112233L, app.chatBubbleColorArgb(head, BubbleSide.Mine))
        assertEquals(0xFF445566L, app.chatBubbleColorArgb(head, BubbleSide.Other))
        assertEquals(
            0xFF778899L,
            BubbleColorPreferences.readChatColor(app.preferences, OTHER_ACCOUNT, old, BubbleSide.Mine),
        )
        assertTrue(app.collapseLongMessagesInGroup(old))
        assertFalse(app.collapseLongMessagesInGroup(head))
        assertFalse(LongMessageCollapsePreferences.readCollapseLongMessages(app.preferences, OTHER_ACCOUNT, old))
        assertNull(app.wideGroupMessagesOverrideInGroup(old, ACCOUNT))
        assertEquals(WideGroupMessagesOverride.ON, app.wideGroupMessagesOverrideInGroup(head, ACCOUNT))
        assertEquals(WideGroupMessagesOverride.ON, app.wideGroupMessagesOverrideInGroup(old, OTHER_ACCOUNT))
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
        try {
            assertEquals(TranslationOverride.INHERIT, translation.override(ACCOUNT, old))
            assertNull(translation.targetOverride(ACCOUNT, old))
            assertNull(translation.outgoingTarget(ACCOUNT, old))
            assertEquals(TranslationOverride.ON, translation.override(ACCOUNT, head))
            assertEquals("es", translation.targetOverride(ACCOUNT, head))
            assertEquals("fr", translation.outgoingTarget(ACCOUNT, head))
            assertEquals(TranslationOverride.ON, translation.override(OTHER_ACCOUNT, old))
        } finally {
            translation.close()
        }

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

    @Test
    fun upgradePreservesNewerHeadChoicesAndUnionsHiddenMessages() =
        runTest {
            val app = appState()
            val owner = checkNotNull(app.chatUpgradeOwner(ACCOUNT))
            seedAllEightStores(app, ACCOUNT, old, agentA, 0xFF112233L, 0xFF445566L)

            // Newer head choices already saved before the late upgrade finishes.
            BubbleColorPreferences.writeChatColor(app.preferences, ACCOUNT, head, BubbleSide.Mine, 0xFFAA0000L)
            app.wideGroupMessagesState.updateOverride(ACCOUNT, head, WideGroupMessagesOverride.OFF)
            app.agentMessageTargetPreferences.updateTarget(ACCOUNT, head, agentB)
            val translation = TranslationPreferences(app.appContext)
            try {
                translation.setOverride(ACCOUNT, head, TranslationOverride.OFF)
                translation.setTargetOverride(ACCOUNT, head, "de")
                translation.setOutgoingTarget(ACCOUNT, head, "de")
            } finally {
                translation.close()
            }
            assertTrue(app.hideMessageForMe(ACCOUNT, head, hiddenHead))

            assertTrue(app.moveChatPreferences(owner, old, head))

            assertEquals(0xFFAA0000L, app.chatBubbleColorArgb(head, BubbleSide.Mine))
            assertEquals(0xFF445566L, app.chatBubbleColorArgb(head, BubbleSide.Other))
            assertEquals(WideGroupMessagesOverride.OFF, app.wideGroupMessagesOverrideInGroup(head, ACCOUNT))
            assertEquals(agentB, app.agentMessageTargetPreferences.targetPubkeyHex(ACCOUNT, head))
            val checkTranslation = TranslationPreferences(app.appContext)
            try {
                assertEquals(TranslationOverride.OFF, checkTranslation.override(ACCOUNT, head))
                assertEquals("de", checkTranslation.targetOverride(ACCOUNT, head))
                assertEquals("de", checkTranslation.outgoingTarget(ACCOUNT, head))
            } finally {
                checkTranslation.close()
            }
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

    private suspend fun seedAllEightStores(
        app: WhiteNoiseAppState,
        account: String,
        groupId: String,
        agentHex: String,
        mineColor: Long,
        otherColor: Long,
    ) {
        BubbleColorPreferences.writeChatColor(app.preferences, account, groupId, BubbleSide.Mine, mineColor)
        BubbleColorPreferences.writeChatColor(app.preferences, account, groupId, BubbleSide.Other, otherColor)
        app.longMessageCollapseState.updateCollapseLongMessages(account, groupId, false)
        app.wideGroupMessagesState.updateOverride(account, groupId, WideGroupMessagesOverride.ON)
        app.agentMessageTargetPreferences.updateTarget(account, groupId, agentHex)
        app.appContext
            .getSharedPreferences(WAVE_DISMISSAL_PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("${account.length}:$account:$groupId:$waveMsg", true)
            .commit()
        val translation = TranslationPreferences(app.appContext)
        try {
            translation.setOverride(account, groupId, TranslationOverride.ON)
            translation.setTargetOverride(account, groupId, "es")
            translation.setOutgoingTarget(account, groupId, "fr")
        } finally {
            translation.close()
        }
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
