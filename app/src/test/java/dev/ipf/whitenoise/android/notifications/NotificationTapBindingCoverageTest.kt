package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.ReplyMediaKind
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.inboundProfileDataString
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.share.ShareRequest
import dev.ipf.whitenoise.android.share.resolveShareDirectGroupId
import dev.ipf.whitenoise.android.state.AccountResidueMatch
import dev.ipf.whitenoise.android.state.NotificationFirstPostContent
import dev.ipf.whitenoise.android.state.PinnedShortcutLockDecision
import dev.ipf.whitenoise.android.state.mergeFirstPostNotificationContent
import dev.ipf.whitenoise.android.updates.AppUpdateInfo
import dev.ipf.whitenoise.android.updates.AppUpdateNavigation
import dev.ipf.whitenoise.android.updates.AppUpdateNotifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/**
 * Invariant: every notification tap route checks that its token was issued for the account it opens. A signed tap
 * proves account, chat, message and kind; an unsigned one (conversation shortcut, widget, card fallback, or a shortcut
 * pinned before this rule) opens its chat only when the stored owner of the token is the account the intent names, and
 * otherwise falls back to a plain launch. A widget tap judges the saved choice the running app sees, even when cold.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationTapBindingCoverageTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private val issued = NotificationTarget("account-a", "group-a", null, NotificationTargetKind.MESSAGE)

    @Test
    fun unsignedTapOpensTheChatOnlyForTheAccountThatIssuedTheToken() {
        val tokens = NotificationTapTokens.create(context)
        val intent = unsignedIntent(issued, "shortcut-key", tokens.tokenFor("shortcut-key", "account-a"))
        assertEquals(issued, parse(intent, tokens))

        val token = tokens.tokenFor("shortcut-key", "account-a")
        val foreign = unsignedIntent(issued.copy(accountRef = "account-b"), "shortcut-key", token)
        assertNull(parse(foreign, tokens))

        tokens.removeAccounts(AccountResidueMatch.departing("account-a", accountId = null))
        assertNull(parse(intent, tokens))
    }

    @Test
    fun theLegacyBranchReceivesTheParsedTargetAndMainActivityBindsIt() {
        val parse = source("notifications/NotificationTarget.kt").functionBody("parse")
        assertTrue("isTrustedNotificationTap(notificationKey, token, target, isTrustedTapToken)" in parse)

        val activity = source("MainActivityNotificationTarget.kt")
        assertTrue("isTrustedTapToken = tokens::isValidForTarget" in activity)
        assertFalse("tokens.isValid(" in activity)

        val tokens = source("notifications/NotificationTapTokens.kt")
        assertTrue("attachmentIdentityDigest(target.accountRef)" in tokens.functionBody("isValidForTarget"))
    }

    /** A widget tap reads its saved choice only once the app runs, then binds its token to the account it opens. */
    @Test
    fun aWidgetTapJudgesTheRunningAppsChoiceAndBindsItsToken() {
        val tap = source("widget/ConversationWidgetTapTarget.kt").functionBody("widgetTapIntent")
        val running = tap.indexOf("runningState()")
        val choice = tap.indexOf("tapRequest(context, row)")
        val handOff = tap.indexOf("NotificationNavigation.applyToIntent(")
        assertTrue("the saved choice is read after the app state is obtained", running in 0 until choice)
        assertTrue("the chat is handed off only after the choice is read", choice in 0 until handOff)
        assertTrue("the token is bound to the opened account", "tokenFor(key, request.account)" in tap)

        val activity = source("widget/ConversationWidgetTapActivity.kt")
        assertTrue("every tap goes through the shared check", "widgetTapIntent(" in activity)
        val started = activity.functionBody("started")
        assertFalse("an app state that exists may still be starting", "initializedAppState()" in started)
        assertTrue("the tap awaits widget readiness on the app state", "state.awaitWidgetTapReadiness()" in started)
        val readiness = activity.functionBody("awaitWidgetTapReadiness")
        val startingWait =
            "if (phase == AppPhase.Bootstrapping) withTimeoutOrNull(WIDGET_READ_TIMEOUT_MS) { awaitLocalReady() }"
        assertTrue("a tap made while the app starts waits for local readiness", startingWait in readiness)
    }

    /** Internal MainActivity actions require valid NotificationTapTokens; bare/malformed pins are ignored (#5135). */
    @Test
    fun internalNavigationActionsRequireAuthenticationAndSuppressLinkFallback() {
        val tokens = NotificationTapTokens.create(context)
        val tileRoute = NotificationProfileTileRoute()

        val forgedTile = Intent(NotificationProfileTileRoute.ACTION_OPEN, Uri.parse("whitenoise:profile"))
        assertFalse(tileRoute.accept(forgedTile, tokens))
        assertFalse(tileRoute.pending)
        assertNull(inboundProfileDataString(forgedTile, retainNotification = false))
        assertTrue(tileRoute.accept(NotificationProfileTileRoute.intent(context), tokens))
        assertTrue(tileRoute.pending)

        val forgedUpdate =
            Intent(AppUpdateNavigation.ACTION_OPEN_UPDATE, Uri.parse("darkmatter-update://available/2026.9.1"))
        assertFalse(AppUpdateNavigation.isUpdateTap(forgedUpdate, tokens))
        assertNull(inboundProfileDataString(forgedUpdate, retainNotification = false))
        val mintedUpdate = Intent()
        AppUpdateNavigation.applyToIntent(
            mintedUpdate,
            "2026.9.1",
            AppUpdateNavigation.issueToken(context, "2026.9.1"),
        )
        assertTrue(AppUpdateNavigation.isUpdateTap(mintedUpdate, tokens))

        val barePin = Intent(PinnedConversationNavigation.ACTION_OPEN)
        val badPin = Intent(PinnedConversationNavigation.ACTION_OPEN, Uri.parse("whitenoise-pinned://conversation/bad"))
        val gate = PinnedShortcutTapGate({ PinnedShortcutLockDecision.WAIT }, { "account-a" }, { true })
        assertNull(PinnedConversationNavigation.target(context, barePin, "account-a", locked = false))
        assertNull(PinnedConversationNavigation.target(context, badPin, "account-a", locked = false))
        assertFalse(gate.hold(barePin))
        assertFalse(gate.hold(badPin))
        assertNull(inboundProfileDataString(badPin, retainNotification = false))
    }

    /** Direct Share shortcut IDs are keyed by an install-local HMAC secret and cannot be predicted from IDs (#5135). */
    @Test
    fun conversationShortcutIdsAreInstallKeyedAndUnpredictableFromIdentifiersAlone() {
        val dirA = File(context.cacheDir, "shortcut-install-a").apply { mkdirs() }
        val dirB = File(context.cacheDir, "shortcut-install-b").apply { mkdirs() }
        val installA =
            object : ContextWrapper(context) {
                override fun getNoBackupFilesDir(): File = dirA
            }
        val installB =
            object : ContextWrapper(context) {
                override fun getNoBackupFilesDir(): File = dirB
            }
        val idA = checkNotNull(keyedConversationShortcutId("account-a", "group-1", installA))
        val idARepeat = checkNotNull(keyedConversationShortcutId("account-a", "group-1", installA))
        val idB = checkNotNull(keyedConversationShortcutId("account-a", "group-1", installB))
        val unkeyed = checkNotNull(conversationShortcutId("account-a", "group-1"))

        assertEquals(idA, idARepeat)
        assertNotEquals(idA, idB)
        assertNotEquals(idA, unkeyed)
        assertNotEquals(idB, unkeyed)

        // Unreadable/corrupt key storage fails closed to null rather than throwing into Compose UI.
        val brokenDir = File(context.cacheDir, "shortcut-install-broken").apply { mkdirs() }
        File(brokenDir, "conversation_shortcut_id_key").writeBytes(byteArrayOf(1, 2, 3))
        val brokenInstall =
            object : ContextWrapper(context) {
                override fun getNoBackupFilesDir(): File = brokenDir
            }
        assertNull(keyedConversationShortcutId("account-a", "group-1", brokenInstall))
    }

    /**
     * Upgrading to keyed Direct Share IDs preserves pre-upgrade ConversationAlertPreferences keys and Android
     * conversation channel overrides while keeping Direct Share matching strictly keyed (#5135).
     */
    @Test
    fun upgradePreservesConversationAlertPreferencesAndChannelIdsWhileKeyingDirectShare() {
        val accountRef = "account-upgrade"
        val groupId = "ab".repeat(16)
        val preUpgradeShortcutId = "$CONVERSATION_SHORTCUT_PREFIX${sha256Hex("$accountRef\u0000$groupId").take(32)}"
        val alertPrefs = context.getSharedPreferences("upgrade-alert-prefs-test", Context.MODE_PRIVATE)
        alertPrefs.edit().clear().commit()
        val preUpgradePrefKey =
            "${sha256Hex(accountRef)}:$preUpgradeShortcutId:${NotificationChannelSpec.DIRECT_MESSAGES.id}"
        assertTrue(alertPrefs.edit().putBoolean(preUpgradePrefKey, false).commit())

        NotificationChannels.ensureChannels(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        val preUpgradeChannelId =
            ConversationNotificationChannels.conversationChannelId(
                NotificationChannelSpec.DIRECT_MESSAGES.id,
                preUpgradeShortcutId,
            )
        val existingChannel =
            NotificationChannel(preUpgradeChannelId, "Pre-upgrade DM", NotificationManager.IMPORTANCE_LOW).apply {
                setConversationId(NotificationChannelSpec.DIRECT_MESSAGES.id, preUpgradeShortcutId)
            }
        manager.createNotificationChannel(existingChannel)

        ConversationShortcutKey.attach(context)
        ConversationShortcutKey.warmAndPurgeLegacyShortcuts(context)

        val restoredAlerts = ConversationAlertPreferences(context, alertPrefs)
        assertEquals(false, restoredAlerts.choice(accountRef, groupId, NotificationChannelSpec.DIRECT_MESSAGES))

        val routingPrefs = context.getSharedPreferences("upgrade-routing-prefs-test", Context.MODE_PRIVATE)
        routingPrefs.edit().clear().commit()
        val routing =
            ConversationNotificationRouting(context, ConversationNotificationRoutingPreferences(context, routingPrefs))
        val route =
            routing.resolveForPost(
                channel = NotificationChannelSpec.DIRECT_MESSAGES,
                conversationShortcutId = conversationShortcutId(accountRef, groupId),
                conversationTitle = "Pre-upgrade DM",
                primaryVibrationPattern = ConversationVibrationPattern.SYSTEM_DEFAULT,
            )
        assertEquals(preUpgradeChannelId, route.channelId)
        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(route.channelId)?.importance)

        val shareShortcutId = checkNotNull(directShareConversationShortcutId(accountRef, groupId))
        assertNotEquals(preUpgradeShortcutId, shareShortcutId)
        val payload = SharePayload(text = "hi", streamUris = emptyList(), intentMimeType = "text/plain")
        assertNull(resolveShareDirectGroupId(ShareRequest(payload, preUpgradeShortcutId), accountRef, setOf(groupId)))
        assertEquals(
            groupId,
            resolveShareDirectGroupId(ShareRequest(payload, shareShortcutId), accountRef, setOf(groupId)),
        )
    }

    /**
     * Startup purge of legacy Direct Share shortcuts must serialize on [UserEventNotificationGroup.mutationLock] and
     * protect [InFlightConversationShortcuts.ids] so a concurrent notification publication is never evicted (#5135).
     * The fixture starts the purge itself after installing the legacy shortcut.
     */
    @Test
    @Config(application = Application::class)
    fun legacyDirectSharePurgeHoldsMutationLockAndProtectsInFlightNotificationShortcut() {
        val legacyId = checkNotNull(conversationShortcutId("account-interleave", "cd".repeat(16)))
        val installDir = File(context.cacheDir, "shortcut-interleave-test")
        installDir.deleteRecursively()
        installDir.mkdirs()
        val enteringPurge = CountDownLatch(1)
        val installContext = isolatedNoBackupContext(installDir, onApplicationContext = enteringPurge::countDown)
        // Warm the install key before acquiring mutationLock so the worker does not spend its wait on disk I/O.
        assertTrue(ConversationShortcutKey.hmacHex("warmup", installContext) != null)
        val purgeFinished = CountDownLatch(1)
        var worker: Thread? = null
        try {
            synchronized(UserEventNotificationGroup.mutationLock) {
                ShortcutManagerCompat.pushDynamicShortcut(context, legacyDirectShareShortcut(legacyId))
                worker =
                    Thread {
                        ConversationShortcutKey.warmAndPurgeLegacyShortcuts(installContext)
                        purgeFinished.countDown()
                    }.also(Thread::start)
                assertTrue(enteringPurge.await(5, TimeUnit.SECONDS))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (worker.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
                }
                assertEquals(Thread.State.BLOCKED, worker.state)
                assertEquals(1L, purgeFinished.count)
                InFlightConversationShortcuts.hold(legacyId)
            }
            assertTrue(purgeFinished.await(5, TimeUnit.SECONDS))
            worker?.join(5_000L)
            assertTrue(ShortcutManagerCompat.getDynamicShortcuts(context).any { it.id == legacyId })

            synchronized(UserEventNotificationGroup.mutationLock) {
                InFlightConversationShortcuts.release(legacyId)
                File(installDir, "conversation_shortcut_legacy_purge_done").delete()
                ConversationShortcutKey.warmAndPurgeLegacyShortcuts(installContext)
                assertFalse(ShortcutManagerCompat.getDynamicShortcuts(context).any { it.id == legacyId })
            }
        } finally {
            InFlightConversationShortcuts.release(legacyId)
            ShortcutManagerCompat.removeDynamicShortcuts(context, listOf(legacyId))
            installDir.deleteRecursively()
        }
    }

    /** Building candidate content and action PendingIntents for message B or another kind must not mutate card A. */
    @Test
    fun candidatePendingIntentsDoNotMutateEarlierVisibleCardDestinations() {
        val tokens = NotificationTapTokens.create(context)
        val factory = NotificationInteractionFactory(context, tokens)
        val tag = "account-a|group-a"
        val targetA = NotificationTarget("account-a", "group-a", "msg-a", NotificationTargetKind.MESSAGE)
        val targetB = NotificationTarget("account-a", "group-a", "msg-b", NotificationTargetKind.MESSAGE)

        val contentA = factory.conversationPendingIntentForTarget(targetA, tag, acceptsDraft = true)
        val contentB = factory.conversationPendingIntentForTarget(targetB, tag, acceptsDraft = true)
        assertEquals(
            targetA,
            NotificationNavigation.parse(
                shadowOf(contentA).savedIntent,
                isTrustedTargetSignature = tokens::isValidTarget,
                isTrustedTapToken = tokens::isValidForTarget,
            ),
        )
        assertEquals(
            targetB,
            NotificationNavigation.parse(
                shadowOf(contentB).savedIntent,
                isTrustedTargetSignature = tokens::isValidTarget,
                isTrustedTapToken = tokens::isValidForTarget,
            ),
        )

        val membershipTag = "group-membership|account-a|group-a"
        val adminTarget = NotificationTarget("account-a", "group-a", null, NotificationTargetKind.MESSAGE)
        val removedTarget = NotificationTarget("account-a", "group-a", null, NotificationTargetKind.CHAT_LIST)
        val adminIntent = factory.conversationPendingIntentForTarget(adminTarget, membershipTag, acceptsDraft = false)
        val removedIntent =
            factory.conversationPendingIntentForTarget(removedTarget, membershipTag, acceptsDraft = false)
        assertEquals(adminTarget, parse(shadowOf(adminIntent).savedIntent, tokens))
        assertEquals(removedTarget, parse(shadowOf(removedIntent).savedIntent, tokens))

        val actionTargetA = NotificationActionTarget(targetA, tag, LocalNotificationFormatter.MESSAGE_NOTIFICATION_ID)
        val actionTargetB = NotificationActionTarget(targetB, tag, LocalNotificationFormatter.MESSAGE_NOTIFICATION_ID)
        val markReadA = factory.markReadNotificationAction(actionTargetA)
        val markReadB = factory.markReadNotificationAction(actionTargetB)
        val parsedA = NotificationActions.parse(shadowOf(markReadA.actionIntent).savedIntent, tokens::isValidAction)
        val parsedB = NotificationActions.parse(shadowOf(markReadB.actionIntent).savedIntent, tokens::isValidAction)
        assertEquals("msg-a", parsedA?.target?.messageIdHex)
        assertEquals("msg-b", parsedB?.target?.messageIdHex)

        val presenter = source("notifications/LocalNotificationPresenter.kt")
        assertFalse(
            "content PendingIntent must be attached inside the card lock, not before pacing",
            ".setContentIntent(interactions.conversationPendingIntent(" in presenter,
        )
    }

    /** Pruning past 512 tokens protects active card and shortcut keys while still evicting retired tokens. */
    @Test
    fun pruningProtectsActiveCardAndShortcutCredentialsBeyondTokenLimit() {
        var now = 1_000L
        val activeKeys = mutableSetOf("active-card-key")
        val prefs = context.getSharedPreferences("tap-token-pruning-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val tokens =
            NotificationTapTokens(
                preferences = prefs,
                nowMillis = { now++ },
                protectedKeys = { activeKeys.toSet() },
            )
        val activeToken = tokens.tokenFor("active-card-key", "account-a")
        val retiredOldestToken = tokens.tokenFor("retired-oldest-key", "account-a")

        repeat(NotificationTapTokens.MAX_STORED_TOKENS + 10) { index ->
            tokens.tokenFor("churn-key-$index", "account-a")
        }

        assertTrue(
            "active card token must survive >512 credential churn",
            tokens.isValid("active-card-key", activeToken),
        )
        assertFalse(
            "oldest unprotected token must be pruned",
            tokens.isValid("retired-oldest-key", retiredOldestToken),
        )

        val failPrefs = context.getSharedPreferences("tap-token-pruning-fail-test", Context.MODE_PRIVATE)
        failPrefs.edit().clear().commit()
        val unavailableTokens =
            NotificationTapTokens(
                preferences = failPrefs,
                nowMillis = { now++ },
                protectedKeys = { null },
            )
        val retainedToken = unavailableTokens.tokenFor("must-not-evict", "account-a")
        repeat(NotificationTapTokens.MAX_STORED_TOKENS + 5) { index ->
            unavailableTokens.tokenFor("fail-churn-$index", "account-a")
        }
        assertTrue(
            "failed platform discovery must skip pruning rather than evicting live tokens",
            unavailableTokens.isValid("must-not-evict", retainedToken),
        )
    }

    /** Conversation shortcuts carry no stale single-message anchor and detect tap-token renewal. */
    @Test
    fun conversationShortcutsOmitStaleMessageAnchorsAndTrackCredentialRenewal() {
        val tokens = NotificationTapTokens.create(context)
        val factory = NotificationInteractionFactory(context, tokens)
        val update =
            testNotificationUpdate(
                notificationKey = "account-a|group-a",
                messageIdHex = "msg-first",
                previewText = "Hello",
            )
        val content =
            LocalNotificationContent(
                notificationTag = "account-a|group-a",
                notificationId = LocalNotificationFormatter.MESSAGE_NOTIFICATION_ID,
                title = "Alice",
                body = "Hello",
                senderName = "Alice",
                senderKey = "aa".repeat(32),
                selfName = "Me",
                selfKey = "bb".repeat(32),
                isGroupConversation = false,
                conversationTitle = "Alice",
            )

        val shortcutIntent = factory.conversationShortcutOpenIntent(update, content)
        val parsed = parse(shortcutIntent, tokens)
        assertEquals(NotificationTarget("account-a", "group-a", null, NotificationTargetKind.MESSAGE), parsed)

        val beforeDigest = factory.shortcutCredentialDigest(content.notificationTag, update.accountRef)
        tokens.remove(content.notificationTag)
        val afterDigest = factory.shortcutCredentialDigest(content.notificationTag, update.accountRef)
        assertNotEquals("renewing the token must change the shortcut snapshot digest", beforeDigest, afterDigest)
    }

    /** A reaction card tap targets the verified reacted-to original message id instead of the kind-7 reaction id. */
    @Test
    fun reactionNotificationTapTargetsOriginalReactedMessageIdWhenResolved() {
        val tokens = NotificationTapTokens.create(context)
        val factory = NotificationInteractionFactory(context, tokens)
        val reactionUpdate =
            testNotificationUpdate(
                notificationKey = "reaction|account-a|group-a",
                messageIdHex = "reaction-event-id",
                previewText = null,
                reactionEmoji = "👍",
                reactedToPreview = "Original message",
            )

        val pendingIntent =
            factory.conversationPendingIntent(
                update = reactionUpdate,
                tag = "reaction|account-a|group-a",
                tapMessageIdOverride = "original-message-id",
            )
        val parsed = parse(shadowOf(pendingIntent).savedIntent, tokens)
        assertEquals(
            NotificationTarget("account-a", "group-a", "original-message-id", NotificationTargetKind.MESSAGE),
            parsed,
        )

        val firstPost =
            NotificationFirstPostContent(
                conversationTitle = null,
                senderName = "Alice",
                previewText = null,
                reactedToPreview = "Original message",
                mediaKind = ReplyMediaKind.None,
                recipientAccountSubtext = null,
                isDirectConversation = true,
                tapMessageIdHex = "original-message-id",
            )
        val lateResolvedWithoutTapId =
            NotificationFirstPostContent(
                conversationTitle = "Alice",
                senderName = "Alice (hydrated)",
                previewText = null,
                reactedToPreview = "Original message",
                mediaKind = ReplyMediaKind.None,
                recipientAccountSubtext = null,
                isDirectConversation = false,
                tapMessageIdHex = null,
            )
        val merged = mergeFirstPostNotificationContent(firstPost, lateResolvedWithoutTapId)
        assertEquals("original-message-id", merged.tapMessageIdHex)
        assertTrue(merged.isDirectConversation)
        assertNull(merged.conversationTitle)
    }

    /** Platform key discovery fails closed when NotificationManager is null and protects update cards and shortcuts. */
    @Test
    fun activeProtectedNotificationKeysFailsClosedOnNullManagerAndProtectsUpdateCardsAndShortcuts() {
        val nullManagerContext =
            object : ContextWrapper(context) {
                override fun getSystemService(name: String): Any? {
                    if (name == Context.NOTIFICATION_SERVICE) return null
                    return super.getSystemService(name)
                }
            }
        assertNull(
            "missing NotificationManager must return null so pruning skips",
            NotificationTapTokens.activeProtectedNotificationKeys(nullManagerContext),
        )

        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val updateNotifier = AppUpdateNotifier(context)
        assertTrue(
            updateNotifier.show(
                AppUpdateInfo(
                    installedVersion = "2026.1.0",
                    latestVersion = "2026.2.0",
                    checkedAtMillis = 1L,
                    dismissedVersion = null,
                    releasesBehind = 1,
                ),
            ),
        )
        val protectedKeys = requireNotNull(NotificationTapTokens.activeProtectedNotificationKeys(context))
        assertTrue(
            "active app-update notification must protect its versioned tap key",
            AppUpdateNavigation.tapKey("2026.2.0") in protectedKeys,
        )

        val tokensSource = source("notifications/NotificationTapTokens.kt")
        assertTrue(
            "shortcut discovery must protect dynamic, cached, and pinned shortcuts",
            "FLAG_MATCH_DYNAMIC" in tokensSource &&
                "FLAG_MATCH_CACHED" in tokensSource &&
                "FLAG_MATCH_PINNED" in tokensSource,
        )
    }

    /** Builds a minimal valid [dev.ipf.marmotkit.NotificationUpdateFfi] fixture for binding tests. */
    private fun testNotificationUpdate(
        notificationKey: String,
        messageIdHex: String,
        previewText: String?,
        reactionEmoji: String? = null,
        reactedToPreview: String? = null,
    ) = dev.ipf.marmotkit.NotificationUpdateFfi(
        notificationKey = notificationKey,
        conversationKey = "conversation:account-a",
        trigger = dev.ipf.marmotkit.NotificationTriggerFfi.NEW_MESSAGE,
        trafficClass = dev.ipf.marmotkit.NotificationTrafficClassFfi.STANDARD,
        accountRef = "account-a",
        accountIdHex = "bb".repeat(32),
        groupIdHex = "group-a",
        groupName = null,
        isDm = true,
        isMention = false,
        messageIdHex = messageIdHex,
        sender = dev.ipf.marmotkit.NotificationUserFfi("aa".repeat(32), "Alice", null),
        receiver = dev.ipf.marmotkit.NotificationUserFfi("bb".repeat(32), "Me", null),
        previewText = previewText,
        reactionEmoji = reactionEmoji,
        reactedToPreview = reactedToPreview,
        timestampMs = 1_000L,
        isFromSelf = false,
        sticker = null,
    )

    /** Wraps the test application with an isolated no-backup dir and notifies when purge enters applicationContext. */
    private fun isolatedNoBackupContext(
        dir: File,
        onApplicationContext: () -> Unit = {},
    ): Context =
        object : ContextWrapper(context) {
            override fun getNoBackupFilesDir(): File = dir

            override fun getApplicationContext(): Context {
                onApplicationContext()
                return this
            }
        }

    private fun legacyDirectShareShortcut(id: String): ShortcutInfoCompat =
        ShortcutInfoCompat
            .Builder(context, id)
            .setShortLabel("Pre-upgrade DM")
            .setLongLabel("Pre-upgrade DM")
            .setIntent(Intent(Intent.ACTION_VIEW))
            .setCategories(setOf(CONVERSATION_SHARE_TARGET_CATEGORY))
            .setLongLived(true)
            .build()

    private fun source(path: String) = appModuleSource("src/main/java/dev/ipf/whitenoise/android/$path")

    private fun unsignedIntent(
        target: NotificationTarget,
        key: String,
        token: String,
    ): Intent = Intent().also { NotificationNavigation.applyToIntent(it, target, key, token) }

    private fun parse(
        intent: Intent,
        tokens: NotificationTapTokens,
    ) = NotificationNavigation.parse(intent, isTrustedTapToken = tokens::isValidForTarget)
}
