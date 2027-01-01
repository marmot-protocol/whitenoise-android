package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.media.PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME
import dev.ipf.whitenoise.android.media.REMOTE_GIPHY_AUTO_LOAD_PREFERENCES_NAME
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cross-checks [ChatUpgrade] against every account-scoped preference file and main-preference key prefix registered
 * in [AccountResidueCoverageTest] and [MAIN_PREFERENCE_ACCOUNT_KEY_PREFIXES], so a new per-chat local store cannot
 * ship without either migrating across MLS group upgrades or recording why it is not per-chat (#5402).
 */
class ChatUpgradePreferenceCoverageTest {
    private sealed interface Decision {
        /** Migrated during MLS group upgrades; [moverCall] runs on upgrade and [candidateCall] discovers old IDs. */
        data class Migrated(
            val moverCall: String,
            val candidateCall: String,
        ) : Decision

        /** Not a persistent per-chat user preference keyed by groupIdHex. */
        data class NotPerChat(
            val reason: String,
        ) : Decision
    }

    /** Every non-device preference file registered in AccountResidueCoverageTest (excluding shared "whitenoise"). */
    private val preferenceFiles: Map<String, Decision> =
        mapOf(
            "amber_signer_prefs" to Decision.NotPerChat("per-account Amber remote-signer bindings"),
            "chat_upgrade_resources.keystore" to Decision.NotPerChat("chat-upgrade reconciliation inventory itself"),
            "conversation_widget_choices" to Decision.NotPerChat("legacy per-account widget config"),
            "conversation_widget_choices.keystore" to Decision.NotPerChat("per-account widget config"),
            "device_link_request_history" to Decision.NotPerChat("per-account device-link request history"),
            "friends_on_marmot_requests" to Decision.NotPerChat("per-account follow availability request"),
            "missed_device_links" to Decision.NotPerChat("per-account missed device-link notices"),
            "notification_tap_tokens" to Decision.NotPerChat("transient notification tap tokens"),
            "pinned_conversation_token_verifiers" to
                Decision.Migrated("resources.begin(", "ChatUpgradeInventory"),
            "pinned_conversation_tokens" to
                Decision.Migrated("resources.begin(", "ChatUpgradeInventory"),
            "pinned_conversation_tokens.keystore" to
                Decision.Migrated("resources.begin(", "ChatUpgradeInventory"),
            "shared_plaintext_wipe" to Decision.NotPerChat("account-wide shared plaintext wipe marker"),
            "sign_in_alerts" to Decision.NotPerChat("per-account sign-in alerts"),
            "translation_choices" to
                Decision.Migrated(
                    "moveTranslationChoices(appContext, account, previousId, target, stillCurrent)",
                    "translationChoiceGroupIds(appContext, owner)",
                ),
            "whitenoise.attachment_installer_handoff.keystore" to
                Decision.NotPerChat("ephemeral APK installer handoff records"),
            "whitenoise.attachment_network_waits.keystore" to
                Decision.NotPerChat("ephemeral automatic attachment network-wait records"),
            "whitenoise.chat_folders" to
                Decision.Migrated(
                    "chatFolderPreferences.moveChatFolders(account, previousId, target, current)",
                    "chatFolderPreferences.upgradeCandidates(owner)",
                ),
            "whitenoise.chat_folders.keystore" to
                Decision.Migrated(
                    "chatFolderPreferences.moveChatFolders(account, previousId, target, current)",
                    "chatFolderPreferences.upgradeCandidates(owner)",
                ),
            "whitenoise.chat_mute" to
                Decision.Migrated(
                    "chatMutePreferences.moveNotifyMode(account, previousId, target, current)",
                    "chatMutePreferences.state.value",
                ),
            "whitenoise.contact_details.keystore" to Decision.NotPerChat("per-contact private nicknames and notes"),
            "whitenoise.conversation_alerts" to
                Decision.Migrated(
                    "conversationAlertPreferences.moveAlertChoices(account, previousId, target, current)",
                    "conversationAlertPreferences.groupIdsForAccount(owner, knownIds)",
                ),
            "whitenoise.conversation_channel_owners" to
                Decision.Migrated("appContext.copyUpgradedChannels(", "ChatUpgradeInventory"),
            "whitenoise.conversation_notification_routing" to
                Decision.Migrated("appContext.copyUpgradedChannels(", "ChatUpgradeInventory"),
            "whitenoise.conversation_vibration" to
                Decision.Migrated(
                    "conversationVibrationPreferences.moveVibrationPattern(account, previousId, target, current)",
                    "conversationVibrationPreferences.groupIdsForAccount(owner)",
                ),
            "whitenoise.device_link_offers" to Decision.NotPerChat("per-account device-link offer state"),
            "whitenoise.drafts.keystore" to Decision.NotPerChat("legacy draft migration source"),
            "whitenoise.hidden_messages.keystore" to
                Decision.Migrated(
                    "moveHiddenMessagesForGroup(account, previousId, target, stillCurrent)",
                    "hiddenMessagesStore::groupIdsForAccount",
                ),
            "whitenoise.known_agent_accounts" to Decision.NotPerChat("per-account known agent pubkeys"),
            "whitenoise.linked_device_notices" to Decision.NotPerChat("per-account linked-device notices"),
            "whitenoise.lookalike_dismissals" to Decision.NotPerChat("per-contact lookalike warning dismissals"),
            "whitenoise.member_mute" to
                Decision.Migrated(
                    "memberMutePreferences.moveMemberMutes(account, previousId, target, current)",
                    "memberMutePreferences.groupIdsForAccount(owner)",
                ),
            "whitenoise.member_mute.keystore" to
                Decision.Migrated(
                    "memberMutePreferences.moveMemberMutes(account, previousId, target, current)",
                    "memberMutePreferences.groupIdsForAccount(owner)",
                ),
            "whitenoise.my_agents" to Decision.NotPerChat("per-account marks keyed by agent pubkey"),
            "whitenoise.notification_action_retries" to
                Decision.NotPerChat("transient notification action retry state"),
            "whitenoise.notification_profile_repeats" to
                Decision.NotPerChat("ephemeral repeat-caller ring timestamps keyed by sender"),
            "whitenoise.notification_profiles" to
                Decision.Migrated(
                    "notificationProfiles.moveAllowedChat(account, previousId, target, current)",
                    "notificationProfiles.allowedChatGroupIdsForAccount(owner)",
                ),
            "whitenoise.notification_profiles.keystore" to
                Decision.Migrated(
                    "notificationProfiles.moveAllowedChat(account, previousId, target, current)",
                    "notificationProfiles.allowedChatGroupIdsForAccount(owner)",
                ),
            "whitenoise.notification_replies" to
                Decision.NotPerChat("transient notification inline-reply completion records"),
            "whitenoise.photo_editor_sessions" to Decision.NotPerChat("ephemeral photo editor sessions"),
            "whitenoise.photo_editor_source_records" to Decision.NotPerChat("ephemeral photo editor source leases"),
            "whitenoise.profile_notification_overrides" to Decision.NotPerChat("per-person notification overrides"),
            PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME to Decision.NotPerChat("per-account public JPEG preview consent"),
            REMOTE_GIPHY_AUTO_LOAD_PREFERENCES_NAME to Decision.NotPerChat("per-account remote GIPHY consent"),
            "whitenoise.push.tokens.keystore" to Decision.NotPerChat("per-account MIP-05 push tokens"),
            "whitenoise.tts_auto_read" to
                Decision.Migrated(
                    "ttsAutoReadPreferences.moveConversationOverride(account, previousId, target, current)",
                    "ttsAutoReadPreferences.state.value.overrides",
                ),
            "whitenoise.wave_dismissals" to
                Decision.Migrated(
                    "moveWaveHiDismissals(appContext, account, previousId, target, stillCurrent)",
                    "waveHiDismissalGroupIds(appContext, owner)",
                ),
        )

    /** Every account-scoped key prefix in the shared "whitenoise" preferences file. */
    private val mainKeyPrefixes: Map<String, Decision> =
        mapOf(
            LongMessageCollapsePreferences.KEY_PREFIX to
                Decision.Migrated(
                    "moveChatSettings(owner, previousId, target, current)",
                    "LongMessageCollapsePreferences.chatGroupIds(preferences, owner)",
                ),
            WideGroupMessagesPreferences.CHAT_KEY_PREFIX to
                Decision.Migrated(
                    "moveChatSettings(owner, previousId, target, current)",
                    "WideGroupMessagesPreferences.chatGroupIds(preferences, owner)",
                ),
            AgentMessageTargetPreferences.CHAT_KEY_PREFIX to
                Decision.Migrated(
                    "agentMessageTargetPreferences.moveGroup(account, previousId, target, stillCurrent)",
                    "agentMessageTargetPreferences.chatGroupIds(owner)",
                ),
            ActionColorPreferences.PREFIX to Decision.NotPerChat("per-account global action color"),
            ATTACHMENT_POLICY_ENFORCED_KEY_PREFIX to
                Decision.NotPerChat("per-account attachment acquisition policy marker"),
            LegacyBubbleColors.CHAT_PREFIX to
                Decision.Migrated(
                    "moveChatSettings(owner, previousId, target, current)",
                    "LegacyBubbleColors.chatGroupIds(preferences.all, owner)",
                ),
            LegacyBubbleColors.GLOBAL_PREFIX to Decision.NotPerChat("per-account global bubble color"),
        )

    @Test
    fun everyAccountPreferenceFileInAccountResidueCoverageHasAnUpgradeDecision() {
        val discovered = accountScopedPreferenceFiles(AccountResidueCoverageTest().preferenceFiles)
        assertEquals(
            "Classify every new account-scoped preference file for MLS chat upgrades in ChatUpgrade",
            preferenceFiles.keys.toSortedSet(),
            discovered,
        )
        assertEvidence(preferenceFiles)
    }

    @Test
    fun namedConstantAccountStoreIsNotSkippedByUpgradeCoverageRegistry() {
        val augmented =
            AccountResidueCoverageTest().preferenceFiles +
                (NAMED_CONSTANT_TEST_STORE to AccountResidueCoverageTest.Decision.Registry("custom.removeAccounts("))
        val discovered = accountScopedPreferenceFiles(augmented)
        assertTrue(NAMED_CONSTANT_TEST_STORE in discovered)
        assertFalse(NAMED_CONSTANT_TEST_STORE in preferenceFiles)
    }

    @Test
    fun everyMainPreferenceAccountKeyPrefixHasAnUpgradeDecision() {
        assertEquals(
            "Classify every new main-preference account key prefix for MLS chat upgrades in ChatUpgrade",
            mainKeyPrefixes.keys.toSortedSet(),
            MAIN_PREFERENCE_ACCOUNT_KEY_PREFIXES.keys.toSortedSet(),
        )
        assertEvidence(mainKeyPrefixes)
    }

    @Test
    fun chatUpgradeWiresRemainingMoversAndCandidateDiscovery() {
        val upgrade = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatUpgrade.kt")
        val recovery = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatUpgradeRecovery.kt")
        assertTrue(
            "moveChatPreferences must call commitChatPreferenceMove for the predecessor",
            "commitChatPreferenceMove(owner, previousId, currentId, transfer, notificationChoicesReady)" in
                upgrade.functionBody("moveChatPreferences"),
        )
        assertTrue(
            "finishChatPreferencesMove must call moveRemainingChatPreferences",
            "moveRemainingChatPreferences(account, previousId, target, current)" in
                upgrade.functionBody("finishChatPreferencesMove"),
        )
        assertTrue(
            "chatPreferenceRecovery must include remainingChatPreferenceIds",
            "remainingChatPreferenceIds(owner, inventoryUnavailable)" in
                recovery.functionBody("chatPreferenceRecovery"),
        )
        val notificationIdsDecl =
            recovery
                .substringAfter("fun WhiteNoiseAppState.notificationPreferenceIds(")
                .substringBefore("internal suspend fun WhiteNoiseAppState.discoverNotificationPreferences(")
        assertTrue(
            "notificationPreferenceIds must delegate to discoverNotificationPreferences",
            "discoverNotificationPreferences(owner, knownIds, inventoryUnavailable)" in notificationIdsDecl,
        )
        assertTrue(
            "discoverNotificationPreferences must include notificationProfiles.allowedChatGroupIdsForAccount",
            "notificationProfiles.allowedChatGroupIdsForAccount(owner)" in
                recovery.functionBody("discoverNotificationPreferences"),
        )
    }

    /** Account-switch fixtures must exercise the owner fence through the project's setter helper. */
    @Test
    fun accountSwitchFixturesDoNotReadTheComposeDelegate() {
        val sourceSets = appModuleFile("src")
        val fieldName = "activeAccountRef"
        val directLookup = "\"$fieldName\\${'$'}delegate\""
        val genericLookup = Regex("\\.delegate<[^>]+>\\(\\s*" + Regex.escape("\"$fieldName\""))
        val violations =
            sourceSets
                .walkTopDown()
                .onEnter { it.parentFile != sourceSets || it.name == "androidTest" || it.name.startsWith("test") }
                .filter { it.isFile && it.extension == "kt" }
                .filter { file -> file.readText().let { directLookup in it || genericLookup.containsMatchIn(it) } }
                .map { it.relativeTo(sourceSets).path }
                .toList()
        assertTrue("Use replaceActiveAccountForTest in $violations", violations.isEmpty())
    }

    /**
     * Canonical `ss1:` chat values sit outside the legacy key prefixes above, so a successor needs its own move and
     * a cold start must find a predecessor that only has canonical values. The move carries every family's pending
     * legacy chat keys and keeps queued saves ordered before it.
     */
    @Test
    fun chatUpgradeMovesAndDiscoversScopedChatSettings() {
        val upgrade = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatUpgrade.kt")
        val recovery = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatUpgradeRecovery.kt")
        val settings = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatUpgradeLocalPreferences.kt")
        assertTrue(
            "finishChatPreferencesMove must move scoped chat settings",
            "moveChatSettings(owner, previousId, target, current)" in upgrade.functionBody("finishChatPreferencesMove"),
        )
        val mover = settings.functionBody("moveChatSettings")
        assertTrue("moveChatSettings must keep save order", "scopedSettings.saveOrder.withLock" in mover)
        assertTrue("moveChatSettings must carry every legacy family", "SCOPED_SETTINGS_MIGRATIONS, current)" in mover)
        assertTrue(
            "restoreChatUpgrades must discover chats with canonical scoped values",
            "scopedSettings.chatIds(" in recovery.functionBody("restoreChatUpgrades"),
        )
    }

    /** Settled cold-start bootstrap skips chat-list reads when active hashes are accounted for (#5654). */
    @Test
    fun coldStartBootstrapGatesChatListReadsOnUnaccountedInventory() {
        val notifUpgrades =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/NotificationChatUpgrades.kt")
        val body = notifUpgrades.substringAfter("readIds: suspend (String) -> List<String>")
        assertTrue(
            "indexLegacyAlertGroups must gate readIds on inventory.needsIds(owner, globallyMatched, resources)",
            "inventory.needsIds(owner, globallyMatched, resources)" in body,
        )
        assertTrue(
            "indexLegacyAlertGroups must persist settled unmatched hashes after a complete scan",
            "inventory.settleUnmatched(owner, globallyMatched, resources)" in body,
        )
    }

    private fun assertEvidence(decisions: Map<String, Decision>) {
        val upgrade = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatUpgrade.kt")
        val recovery = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatUpgradeRecovery.kt")
        val local = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatUpgradeLocalPreferences.kt")
        val resources = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatUpgradeResources.kt")
        val moveBodies =
            upgrade.functionBody("moveChatPreferences") + "\n" +
                upgrade.functionBody("commitChatPreferenceMove") + "\n" +
                upgrade.functionBody("finishChatPreferencesMove") + "\n" +
                local.functionBody("moveChatDeliveryChoices") + "\n" +
                local.functionBody("moveRemainingChatPreferences")
        val candidateBodies =
            recovery.functionBody("chatPreferenceRecovery") + "\n" +
                recovery.functionBody("notificationPreferenceIds") + "\n" +
                recovery.functionBody("discoverNotificationPreferences") + "\n" +
                local.functionBody("remainingChatPreferenceIds") + "\n" +
                resources
        decisions.forEach { (store, decision) ->
            when (decision) {
                is Decision.Migrated -> {
                    assertTrue("$store mover missing: ${decision.moverCall}", decision.moverCall in moveBodies)
                    assertTrue(
                        "$store candidate discovery missing: ${decision.candidateCall}",
                        decision.candidateCall in candidateBodies,
                    )
                }
                is Decision.NotPerChat -> assertTrue("$store needs a reason", decision.reason.isNotBlank())
            }
        }
    }

    private fun accountScopedPreferenceFiles(registry: Map<String, AccountResidueCoverageTest.Decision>): Set<String> =
        registry
            .filterValues {
                it !is AccountResidueCoverageTest.Decision.Device && it !is AccountResidueCoverageTest.Decision.ByKey
            }.keys
            .toSortedSet()

    private companion object {
        const val NAMED_CONSTANT_TEST_STORE = "whitenoise.named_constant_probe"
    }
}
