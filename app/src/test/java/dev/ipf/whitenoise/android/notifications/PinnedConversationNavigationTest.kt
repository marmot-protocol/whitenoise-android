package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.PinnedShortcutLockDecision
import dev.ipf.whitenoise.android.state.pinnedShortcutLockDecision
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import javax.crypto.spec.SecretKeySpec

/** Exercises the actual launcher intent codec and durable revocation checks, without a second routing table. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PinnedConversationNavigationTest {
    /**
     * Runs production encrypted persistence with a deterministic test key instead of an unavailable Android
     * Keystore.
     */
    @Before fun installTestKey() {
        setPinnedConversationTestKey(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))
    }

    /** Prevents the fixture's key from leaking into another sandbox or provider-failure scenario. */
    @After fun releaseTestKey() {
        setPinnedConversationTestKey(null)
    }

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val tokens get() = PinnedConversationTokens.create(context)

    /** A launcher tap carries its exact non-active account; a currently active same-ID group cannot replace it. */
    @Test
    fun intentRetainsExactAccountAndUsesExistingMissingAccountResolution() {
        val capability = requireNotNull(tokens.issue("account-b", GROUP))
        val intent = PinnedConversationNavigation.intent(context, capability)
        val target = requireNotNull(PinnedConversationNavigation.target(context, intent, "account-a", false))
        assertEquals("account-b", target.accountRef)
        assertEquals(GROUP, target.groupIdHex)
        assertEquals(NotificationTargetKind.MESSAGE, target.kind)
        assertNotNull(target.shortcutCapability)
        assertEquals(
            NotificationNavStep.MissingAccount,
            resolveNotificationNav(
                target = target,
                knownAccountRefs = setOf("account-a"),
                activeAccountRef = "account-a",
                chatListReady = true,
                availableGroupIds = setOf(GROUP),
            ),
        )
    }

    /** A newer accepted route supersedes a cold-start pin, while harmless recreation preserves the newest tap. */
    @Test
    fun heldPinCannotOverwriteANewerRouteWhenLockEvaluationSettles() {
        var decision = PinnedShortcutLockDecision.WAIT
        val gate = PinnedShortcutTapGate({ decision }, { "account-a" }, { decision == PinnedShortcutLockDecision.WAIT })
        val first = PinnedConversationNavigation.intent(context, requireNotNull(tokens.issue("account-a", GROUP)))
        assertTrue(gate.hold(first))
        assertFalse(gate.hold(Intent(Intent.ACTION_MAIN)))
        gate.supersedeForRoute(false, false, null)
        val routes =
            listOf(
                Triple(true, false, null),
                Triple(false, true, null),
                Triple(false, false, "whitenoise:peer"),
            )
        for ((target, share, data) in routes) {
            decision = PinnedShortcutLockDecision.WAIT
            assertTrue(gate.hold(first))
            gate.supersedeForRoute(target, share, data)
            decision = PinnedShortcutLockDecision.OPEN
            assertNull(gate.release())
        }
        decision = PinnedShortcutLockDecision.WAIT
        assertTrue(gate.hold(first))
        val newest = PinnedConversationNavigation.intent(context, requireNotNull(tokens.issue("account-b", GROUP)))
        assertTrue(gate.hold(newest))
        assertFalse(gate.hold(Intent(Intent.ACTION_MAIN)))
        decision = PinnedShortcutLockDecision.OPEN
        assertTrue(newest.filterEquals(requireNotNull(gate.release())))
        assertNull(gate.release())
    }

    /** A second pin with a decided lock immediately replaces an older unresolved tap. */
    @Test
    fun readyPinDiscardsAnOlderHeldTap() {
        var decision = PinnedShortcutLockDecision.WAIT
        val gate = PinnedShortcutTapGate({ decision }, { "account-a" }, { decision == PinnedShortcutLockDecision.WAIT })
        val first = PinnedConversationNavigation.intent(context, requireNotNull(tokens.issue("account-a", GROUP)))
        assertTrue(gate.hold(first))
        decision = PinnedShortcutLockDecision.OPEN
        assertFalse(gate.hold(first))
        assertNull(gate.release())
    }

    /** Activity recreation keeps the unresolved capability in its retained task owner and consumes it only once. */
    @Test
    fun recreatedGateRetainsPendingTapUntilLockDecisionSettles() {
        val store = ViewModelStore()
        var decision = PinnedShortcutLockDecision.WAIT
        val first = gate({ decision }, retainedPinState(store))
        val intent = PinnedConversationNavigation.intent(context, requireNotNull(tokens.issue("account-a", GROUP)))
        assertTrue(first.hold(intent))
        val recreated = gate({ decision }, retainedPinState(store))
        assertFalse(recreated.hold(Intent(Intent.ACTION_MAIN)))
        decision = PinnedShortcutLockDecision.OPEN
        val replayed = requireNotNull(recreated.release())
        assertEquals(intent.data, replayed.data)
        assertEquals(GROUP, recreated.target(context, replayed)?.groupIdHex)
        assertNull(gate({ decision }, retainedPinState(store)).release())
        store.clear()
    }

    /** A newer route after recreation clears the retained tap; separate and finished tasks cannot inherit it. */
    @Test
    fun recreatedGateSupersessionAndTaskSeparationRetainOneShotOwnership() {
        val store = ViewModelStore()
        val decision = { PinnedShortcutLockDecision.WAIT }
        val first = gate(decision, retainedPinState(store))
        val intent = PinnedConversationNavigation.intent(context, requireNotNull(tokens.issue("account-a", GROUP)))
        assertTrue(first.hold(intent))
        val otherStore = ViewModelStore()
        assertNull(gate(decision, retainedPinState(otherStore)).release())
        val recreated = gate(decision, retainedPinState(store))
        recreated.supersedeForRoute(true, false, null)
        assertNull(gate(decision, retainedPinState(store)).release())
        assertTrue(recreated.hold(intent))
        val state = retainedPinState(store)
        store.clear()
        assertNull(state.held)
        otherStore.clear()
    }

    /** Recreates the Activity's actual ViewModel lookup while retaining its task store. */
    private fun retainedPinState(store: ViewModelStore): PinnedShortcutTapState =
        ViewModelProvider(
            object : ViewModelStoreOwner {
                override val viewModelStore: ViewModelStore = store
            },
            ViewModelProvider.NewInstanceFactory(),
        )[PinnedShortcutTapState::class.java]

    /** Rebinds ephemeral lock callbacks to the retained pending-tap owner, as a replacement Activity does. */
    private fun gate(
        decision: () -> PinnedShortcutLockDecision,
        state: PinnedShortcutTapState,
    ): PinnedShortcutTapGate =
        PinnedShortcutTapGate(
            lockDecision = decision,
            activeAccount = { "account-a" },
            evaluationPending = { decision() == PinnedShortcutLockDecision.WAIT },
            pending = state,
        )

    /** Changing an account while retaining a valid pair of tokens invalidates both the URI identity and credentials. */
    @Test
    fun mismatchedAccountOpensSafeRoot() {
        val capability = requireNotNull(tokens.issue("account-a", GROUP))
        val forged = PinnedConversationCapability("account-b", GROUP, capability.accountToken, capability.groupToken)
        val target =
            PinnedConversationNavigation.target(
                context,
                PinnedConversationNavigation.intent(context, forged),
                "account-a",
                false,
            )
        assertEquals(NotificationTargetKind.CHAT_LIST, target?.kind)
        assertEquals("account-a", target?.accountRef)
        assertEquals("", target?.groupIdHex)
    }

    /** Lock evaluation never queues a conversation to open silently after a later unlock. */
    @Test
    fun lockedTapReturnsToRoot() {
        val capability = requireNotNull(tokens.issue("account-a", GROUP))
        val target =
            PinnedConversationNavigation.target(
                context,
                PinnedConversationNavigation.intent(context, capability),
                "account-a",
                true,
            )
        assertEquals(NotificationTargetKind.CHAT_LIST, target?.kind)
        assertNull(target?.shortcutCapability)
    }

    /** A cold-start tap keeps its capability while the lock decision loads; only a decided lock drops it. */
    @Test
    fun pendingLockEvaluationKeepsTheCapabilityUntilTheDecision() {
        assertEquals(PinnedShortcutLockDecision.WAIT, pinnedShortcutLockDecision(true, true))
        assertEquals(PinnedShortcutLockDecision.WAIT, pinnedShortcutLockDecision(false, true))
        assertEquals(PinnedShortcutLockDecision.LOCKED, pinnedShortcutLockDecision(true, false))
        assertEquals(PinnedShortcutLockDecision.OPEN, pinnedShortcutLockDecision(false, false))
        val capability = requireNotNull(tokens.issue("account-a", GROUP))
        val intent = PinnedConversationNavigation.intent(context, capability)
        val locked = pinnedShortcutLockDecision(true, true) == PinnedShortcutLockDecision.LOCKED
        val held = requireNotNull(PinnedConversationNavigation.target(context, intent, "account-a", locked))
        assertEquals(NotificationTargetKind.MESSAGE, held.kind)
        assertNotNull(held.shortcutCapability)
        // The held target still fails closed once the lock is decided and showing.
        assertFalse(PinnedConversationNavigation.isCurrent(context, held, setOf("account-a"), locked = true))
        assertTrue(PinnedConversationNavigation.isCurrent(context, held, setOf("account-a"), locked = false))
    }

    /** The queued target loses authority after group removal even if the same ID is recreated before routing. */
    @Test
    fun queuedTargetCannotInheritRecreatedGroup() {
        val capability = requireNotNull(tokens.issue("account-a", GROUP))
        val target =
            requireNotNull(
                PinnedConversationNavigation.target(
                    context,
                    PinnedConversationNavigation.intent(context, capability),
                    "account-a",
                    false,
                ),
            )
        assertTrue(PinnedConversationNavigation.isCurrent(context, target, setOf("account-a"), false))
        tokens.revokeGroup("account-a", GROUP)
        assertNotNull(tokens.issue("account-a", GROUP))
        assertFalse(PinnedConversationNavigation.isCurrent(context, target, setOf("account-a"), false))
    }

    /** Process recreation reads the same durable authority; sign-out and a reused label revoke the old intent. */
    @Test
    fun recreatedProcessValidatesCredentialsAndReusedAccountLabelDoesNot() {
        val capability = requireNotNull(tokens.issue("account-a", GROUP))
        val intent = PinnedConversationNavigation.intent(context, capability)
        assertEquals(
            NotificationTargetKind.MESSAGE,
            PinnedConversationNavigation.target(context, Intent(intent), "account-b", false)?.kind,
        )
        PinnedConversationTokens.create(context).revokeAccount("account-a")
        tokens.issue("account-a", GROUP)
        assertEquals(
            NotificationTargetKind.CHAT_LIST,
            PinnedConversationNavigation.target(context, Intent(intent), "account-b", false)?.kind,
        )
    }

    /** Accounts and lock state are checked again at the final route boundary. */
    @Test
    fun queuedTargetRejectsSignedOutOwnerAndLaterLock() {
        val capability = requireNotNull(tokens.issue("account-a", GROUP))
        val target =
            requireNotNull(
                PinnedConversationNavigation.target(
                    context,
                    PinnedConversationNavigation.intent(context, capability),
                    "account-b",
                    false,
                ),
            )
        assertFalse(PinnedConversationNavigation.isCurrent(context, target, setOf("account-b"), false))
        assertFalse(PinnedConversationNavigation.isCurrent(context, target, setOf("account-a"), true))
    }

    /** Bare or malformed pinned actions are ignored; structurally valid revoked or locked pins still route to root. */
    @Test
    fun bareAndMalformedPinIntentsAreIgnoredWhileOrdinaryIntentIsUntouched() {
        val bare = Intent(PinnedConversationNavigation.ACTION_OPEN)
        val uri = Uri.parse("whitenoise-pinned://conversation/bad")
        val malformed = Intent(PinnedConversationNavigation.ACTION_OPEN, uri)
        val gate = PinnedShortcutTapGate({ PinnedShortcutLockDecision.WAIT }, { "account-a" }, { true })

        assertNull(PinnedConversationNavigation.target(context, bare, "account-a", false))
        assertNull(PinnedConversationNavigation.target(context, malformed, "account-a", false))
        assertFalse(gate.hold(bare))
        assertFalse(gate.hold(malformed))
        assertNull(PinnedConversationNavigation.target(context, Intent(Intent.ACTION_MAIN), "account-a", false))
    }

    /** Forged legacy unkeyed pin URIs cannot hold or redirect; genuine still-valid legacy pins still route (#5135). */
    @Test
    fun forgedLegacyPinUriIsRejectedWhileValidLegacyPinStillRoutes() {
        val gate =
            PinnedShortcutTapGate(
                lockDecision = { PinnedShortcutLockDecision.WAIT },
                activeAccount = { "account-a" },
                evaluationPending = { true },
                appContext = context,
            )
        val validCap = requireNotNull(tokens.issue("account-a", GROUP))
        val validLegacyIntent = legacyPinIntent(validCap)
        assertTrue(gate.hold(validLegacyIntent))
        val held = requireNotNull(gate.release())
        assertEquals(GROUP, PinnedConversationNavigation.target(context, held, "account-a", locked = false)?.groupIdHex)
        assertEquals(
            NotificationTargetKind.CHAT_LIST,
            PinnedConversationNavigation.target(context, held, "account-a", locked = true)?.kind,
        )

        val forgedCap = PinnedConversationCapability("account-a", GROUP, "forged-account-token", "forged-group-token")
        val forgedLegacyIntent = legacyPinIntent(forgedCap)
        assertTrue(gate.hold(validLegacyIntent))
        assertFalse(gate.hold(forgedLegacyIntent))
        assertEquals(validLegacyIntent.data, gate.release()?.data)
        assertNull(PinnedConversationNavigation.target(context, forgedLegacyIntent, "account-a", locked = false))
    }

    /** Deleting a group redacts and disables pre-upgrade unkeyed launcher pins after revoking credentials (#5135). */
    @Test
    fun removeGroupRedactsAndDisablesPreUpgradeLegacyPinnedShortcut() {
        val capability = requireNotNull(tokens.issue("account-a", GROUP))
        val legacyPin =
            ShortcutInfoCompat
                .Builder(context, capability.legacyShortcutId)
                .setShortLabel("Secret Group")
                .setLongLabel("Secret Group")
                .setIntent(legacyPinIntent(capability))
                .build()
        val updated = mutableListOf<ShortcutInfoCompat>()
        val disabled = mutableListOf<String>()
        val platform =
            object : PinnedShortcutPlatform {
                override fun supported(): Boolean = true

                override fun shortcuts(): List<ShortcutInfoCompat> = listOf(legacyPin)

                override fun request(
                    shortcut: ShortcutInfoCompat,
                    callback: IntentSender,
                ): Boolean = true

                override fun update(shortcuts: List<ShortcutInfoCompat>): Boolean {
                    updated += shortcuts
                    return true
                }

                override fun disable(ids: List<String>) {
                    disabled += ids
                }
            }

        PinnedConversationShortcuts(context, platform, tokens).removeGroup("account-a", GROUP)

        assertFalse(tokens.isValid(capability))
        val redacted = updated.single()
        assertEquals(capability.legacyShortcutId, redacted.id)
        assertEquals(context.getString(R.string.app_name), redacted.longLabel)
        assertEquals(listOf(capability.legacyShortcutId), disabled)
    }

    /** Pre-upgrade legacy pins stay recognized by request() and preserve their platform ID on refresh (#5135). */
    @Test
    fun legacyPinnedShortcutMatchesRequestAndPreservesPlatformIdOnRefresh() {
        val capability = requireNotNull(tokens.issue("account-a", GROUP))
        val legacyPin =
            ShortcutInfoCompat
                .Builder(context, capability.legacyShortcutId)
                .setShortLabel("Old Title")
                .setLongLabel("Old Title")
                .setIntent(legacyPinIntent(capability))
                .build()
        val platform = PinnedShortcutTestPlatform(context)
        platform.approve(legacyPin)
        val shortcuts = PinnedConversationShortcuts(context, platform, tokens)

        val requestResult = shortcuts.request(capability, "Updated Title", null) { true }
        assertEquals(ConversationPinResult.ALREADY_PINNED, requestResult)
        assertTrue("existing legacy pin must not request a duplicate pin", platform.requests.isEmpty())
        val updatedAfterRequest =
            platform.updates
                .last()
                .single()
        assertEquals(capability.legacyShortcutId, updatedAfterRequest.id)
        assertEquals("Updated Title", updatedAfterRequest.longLabel)

        assertTrue(
            shortcuts.refresh(
                "account-a",
                mapOf(GROUP to PinnedConversationPresentation(title = "Refreshed Title")),
            ),
        )
        val updatedAfterRefresh =
            platform.updates
                .last()
                .single()
        assertEquals(capability.legacyShortcutId, updatedAfterRefresh.id)
        assertEquals("Refreshed Title", updatedAfterRefresh.longLabel)
    }

    @Test
    fun approvedScrubsPinnedKeyedPinEvenWhenUnpinnedLegacyEntryAppearsFirst() =
        runBlocking {
            val tokens = PinnedConversationTokens.create(context)
            val capability = checkNotNull(tokens.issue("account-a", GROUP))
            val keyedId = checkNotNull(capability.keyedShortcutIdOrNull(context))
            val unpinnedLegacy =
                ShortcutInfoCompat
                    .Builder(context, capability.legacyShortcutId)
                    .setShortLabel("Cached Legacy")
                    .setLongLabel("Cached Legacy")
                    .setIntent(legacyPinIntent(capability))
                    .build()
            val pinnedKeyed =
                ShortcutInfoCompat
                    .Builder(context, keyedId)
                    .setShortLabel("Secret Chat")
                    .setLongLabel("Secret Chat")
                    .setIntent(PinnedConversationNavigation.intent(context, capability))
                    .build()
            val platform = PinnedShortcutTestPlatform(context)
            platform.approve(pinnedKeyed)
            val approvedPinnedKeyed = platform.inventory.single { it.id == keyedId }
            platform.inventory = listOf(unpinnedLegacy, approvedPinnedKeyed)
            NotificationPreviewPreferences.setEnabled(context, false) { true }
            try {
                val shortcuts = PinnedConversationShortcuts(context, platform, tokens)

                shortcuts.approved(capability)

                val updatedIds = platform.updates.last().map { it.id }
                assertTrue(
                    "pinned keyed shortcut must be scrubbed even when unpinned legacy entry appears first",
                    keyedId in updatedIds,
                )
            } finally {
                NotificationPreviewPreferences.setEnabled(context, true) { true }
            }
        }

    /**
     * If local deletion revokes a pre-upgrade pin before native deletion fails, the next launcher refresh must still
     * recognize the app-owned legacy entry, redact its title/icon, and disable it while Activity taps stay rejected.
     */
    @Test
    fun refreshRedactsAndDisablesRevokedLegacyPinAfterFailedDeleteWhileActivityTapStaysRejected() {
        val capability = requireNotNull(tokens.issue("account-a", GROUP))
        val legacyIntent = legacyPinIntent(capability)
        val legacyPin =
            ShortcutInfoCompat
                .Builder(context, capability.legacyShortcutId)
                .setShortLabel("Secret Group")
                .setLongLabel("Secret Group")
                .setIntent(legacyIntent)
                .build()
        val platform = PinnedShortcutTestPlatform(context)
        platform.approve(legacyPin)
        val shortcuts = PinnedConversationShortcuts(context, platform, tokens)

        // Revoke the group token without removing the launcher pin (simulating a failed native delete).
        tokens.revokeGroup("account-a", GROUP)
        assertFalse(tokens.isValid(capability))

        // Activity taps still require live credential validation for pre-upgrade legacy paths.
        assertNull(PinnedConversationNavigation.capability(legacyIntent, context))
        assertNull(PinnedConversationNavigation.target(context, legacyIntent, "account-a", locked = false))

        assertTrue(shortcuts.hasPinnedConversations("account-a"))
        assertTrue(
            shortcuts.refresh(
                "account-a",
                mapOf(GROUP to PinnedConversationPresentation(title = "Secret Group")),
            ),
        )
        val redacted = platform.updates.last().single()
        assertEquals(capability.legacyShortcutId, redacted.id)
        assertEquals(context.getString(R.string.app_name), redacted.longLabel)
        assertTrue(capability.legacyShortcutId in platform.disabled)
    }

    /**
     * An in-place refresh of a pre-upgrade pin keeps its legacy launcher ID while storing a keyed intent URI.
     * Later refreshes must still recognize that pair so revocation after a failed delete redacts and disables it.
     */
    @Test
    fun updatedLegacyPinWithKeyedIntentUriIsRedactedAndDisabledAfterRevocation() {
        val capability = requireNotNull(tokens.issue("account-a", GROUP))
        val keyedId = requireNotNull(capability.keyedShortcutIdOrNull(context))
        val legacyPin =
            ShortcutInfoCompat
                .Builder(context, capability.legacyShortcutId)
                .setShortLabel("Old Title")
                .setLongLabel("Old Title")
                .setIntent(legacyPinIntent(capability))
                .build()
        val platform = PinnedShortcutTestPlatform(context)
        platform.approve(legacyPin)
        val shortcuts = PinnedConversationShortcuts(context, platform, tokens)

        // First in-place refresh keeps legacyShortcutId on the launcher while upgrading the stored URI to keyedId.
        assertTrue(
            shortcuts.refresh(
                "account-a",
                mapOf(GROUP to PinnedConversationPresentation(title = "Updated Title")),
            ),
        )
        val firstUpdate = platform.updates.last().single()
        assertEquals(capability.legacyShortcutId, firstUpdate.id)
        assertEquals("/$keyedId", firstUpdate.intent.data?.path)
        platform.approve(firstUpdate)
        val storedUpdated = platform.inventory.single { it.id == capability.legacyShortcutId }
        assertTrue(storedUpdated.isPinned)
        assertEquals("/$keyedId", storedUpdated.intent.data?.path)

        // Revoke without removing the launcher pin (failed native delete), then verify the next refresh cleans it up.
        tokens.revokeGroup("account-a", GROUP)
        assertTrue(shortcuts.hasPinnedConversations("account-a"))
        assertTrue(
            shortcuts.refresh(
                "account-a",
                mapOf(GROUP to PinnedConversationPresentation(title = "Updated Title")),
            ),
        )
        val redacted = platform.updates.last().single()
        assertEquals(capability.legacyShortcutId, redacted.id)
        assertEquals(context.getString(R.string.app_name), redacted.longLabel)
        assertTrue(capability.legacyShortcutId in platform.disabled)
    }

    /** Malformed pin intents with blank query fields are ignored without crashing MainActivity (#5135). */
    @Test
    fun malformedPinIntentWithBlankFieldsIsIgnoredByTapGateAndTargetParser() {
        val gate =
            PinnedShortcutTapGate(
                lockDecision = { PinnedShortcutLockDecision.WAIT },
                activeAccount = { "account-a" },
                evaluationPending = { true },
                appContext = context,
            )
        val malformedIntents =
            listOf(
                pinIntentWithFields(account = "", group = GROUP, accountToken = "at", groupToken = "gt"),
                pinIntentWithFields(account = "   ", group = GROUP, accountToken = "at", groupToken = "gt"),
                pinIntentWithFields(account = "account-a", group = "", accountToken = "at", groupToken = "gt"),
                pinIntentWithFields(account = "account-a", group = GROUP, accountToken = "", groupToken = "gt"),
                pinIntentWithFields(account = "account-a", group = GROUP, accountToken = "at", groupToken = " "),
            )
        for (intent in malformedIntents) {
            assertNull(PinnedConversationNavigation.capability(intent, context))
            assertNull(PinnedConversationNavigation.target(context, intent, "account-a", locked = false))
            assertFalse(gate.hold(intent))
        }
    }

    private fun pinIntentWithFields(
        account: String,
        group: String,
        accountToken: String,
        groupToken: String,
    ): Intent =
        Intent(
            PinnedConversationNavigation.ACTION_OPEN,
            Uri
                .Builder()
                .scheme("whitenoise-pinned")
                .authority("conversation")
                .appendPath("wn-conv-any-pin-1234")
                .appendQueryParameter("account", account)
                .appendQueryParameter("group", group)
                .appendQueryParameter("account_token", accountToken)
                .appendQueryParameter("group_token", groupToken)
                .build(),
        )

    private fun legacyPinIntent(capability: PinnedConversationCapability): Intent =
        Intent(
            PinnedConversationNavigation.ACTION_OPEN,
            Uri
                .Builder()
                .scheme("whitenoise-pinned")
                .authority("conversation")
                .appendPath(capability.legacyShortcutId)
                .appendQueryParameter("account", capability.accountRef)
                .appendQueryParameter("group", capability.groupIdHex)
                .appendQueryParameter("account_token", capability.accountToken)
                .appendQueryParameter("group_token", capability.groupToken)
                .build(),
        )

    private companion object {
        /** The 32-hex shape MDK emits for a 16-byte group ID. */
        val GROUP = "ab".repeat(16)
    }
}
