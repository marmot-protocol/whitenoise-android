package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.CachedIdentityProjectionFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import dev.ipf.marmotkit.RelayListFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.DirectNetworkPolicyRule
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.conversation.composer.rememberConversationMentionPickerState
import dev.ipf.whitenoise.android.ui.group.GroupPendingInvite
import dev.ipf.whitenoise.android.ui.group.GroupPendingInviteRow
import dev.ipf.whitenoise.android.ui.group.RosterProfileEffect
import dev.ipf.whitenoise.android.ui.profile.profilePortTestMetadata
import dev.ipf.whitenoise.android.ui.profile.profilePortTestState
import dev.ipf.whitenoise.android.ui.screenshot.setThemedContent
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A profile refresh stays with the account that requested it, also when it starts after an account switch. */
@RunWith(RobolectricTestRunner::class)
class ProfileRefreshOwnerTest {
    @get:Rule
    val directNetworkPolicyRule = DirectNetworkPolicyRule()

    @get:Rule
    val composeRule = createComposeRule()

    private val pages = CopyOnWriteArrayList<List<String>>()
    private var sharedOnly = false
    private var truncated = false
    private var cached = false
    private var cachedOnly = emptySet<String>()
    private var writes = emptyList<String>()

    @Volatile
    private var localProfiles = emptyMap<String, UserProfileMetadataFfi>()

    private var missing = emptySet<String>()
    private val lookups = CopyOnWriteArrayList<Pair<String, List<String>>>()
    private val relayReads = CopyOnWriteArrayList<String>()
    private val heldLookup = CountDownLatch(1)
    private val heldRelayRead = CountDownLatch(1)
    private var holdRelayReads = false
    private val app =
        profilePortTestState(
            ApplicationProvider.getApplicationContext<Context>(),
            ALICE,
            "01".repeat(32),
            engine(),
            additionalAccounts = listOf(UiOtherFixtures.account(BOB, "02".repeat(32))),
            marmotIoDispatcher = Dispatchers.IO,
        )

    /** Lets every held call end. */
    @After
    fun tearDown() {
        heldLookup.countDown()
        heldRelayRead.countDown()
    }

    /** A lookup that waited for its turn across a switch asks no relay, and does not stop the new account's own. */
    @Test
    fun aQueuedLookupAsksNothingAfterASwitch() {
        app.requestProfiles(BUSY)
        await { lookups.size == BUSY.size }
        app.requestProfiles(listOf(ALICES_CONTACT, SHARED_CONTACT))
        switchToBob()
        app.requestProfile(SHARED_CONTACT)
        heldLookup.countDown()
        await { lookups.any { it.first == SHARED_CONTACT } }
        settle()
        assertTrue("$lookups", lookups.none { it.first == ALICES_CONTACT })
        val shared = lookups.single { it.first == SHARED_CONTACT }.second
        assertTrue("$shared", relayOf(BOB) in shared && relayOf(ALICE) !in shared)
    }

    /** A switch while the requesting account's relays are read stops the lookup before anything is sent. */
    @Test
    fun aSwitchDuringTheRelayReadStopsTheLookup() {
        holdRelayReads = true
        app.requestProfile(ALICES_CONTACT)
        await { relayReads.isNotEmpty() }
        switchToBob()
        heldRelayRead.countDown()
        settle()
        assertEquals("the requesting account's relays were read", listOf(ALICE), relayReads.toList())
        assertEquals(emptyList<Any>(), lookups.toList())
        app.requestProfile(ALICES_CONTACT)
        await { lookups.isNotEmpty() }
        assertTrue("$lookups", relayOf(BOB) in lookups.single().second)
    }

    /** Simulate the ordered local projection and a potentially skewed relay reply. */
    private fun projection(
        id: String,
        found: Boolean,
    ) = CachedIdentityProjectionFfi(
        id,
        id,
        if (found) profilePortTestMetadata("Member " + id.takeLast(4)) else null,
        null,
        null,
    )

    /** Duplicate snapshot/view requests and a warm revisit share one batch, including pending invitees. */
    @Test
    fun rosterUsesOneBatchForTwentyFourColdProfiles() {
        sharedOnly = true
        val ids = (1..24).map { it.toString(16).padStart(64, '0') }
        app.requestRosterProfiles(ALICE, ids + ids.first())
        app.requestRosterProfiles(ALICE, ids)
        await { ids.all { app.profiles.cachedPresentation(it)?.displayName == "Member " + it.takeLast(4) } }
        app.requestRosterProfiles(ALICE, ids)
        settle()
        assertEquals(listOf(ids), pages.toList())
        assertTrue(lookups.isEmpty())
    }

    /** Extra safe read routes remain eligible, even when the directory already supplied a profile. */
    @Test
    fun coldHitStillChecksAccountOnlyRoutes() {
        app.requestRosterProfiles(ALICE, listOf(ALICES_CONTACT))
        await { lookups.isNotEmpty() }
        assertEquals(listOf(relayOf(ALICE)), lookups.single().second)
    }

    /** Preloading the mention picker cannot reserve every member for individual refreshes. */
    @Test
    fun conversationThenGroupInfoSharesTheColdRoster() {
        sharedOnly = true
        val ids = (1..24).map { it.toString(16).padStart(64, '0') }
        val controller = ConversationController(app, group("12".repeat(16)))
        controller.members = ids.map { member(it, false) }
        ids.forEach { app.profiles.npubs.put(it, "npub1$it") }
        var candidates = 0
        composeRule.setContent {
            val count = rememberConversationMentionPickerState(controller, app).candidates.size
            SideEffect { candidates = count }
        }
        composeRule.runOnIdle { assertEquals(ids.size, candidates) }
        composeRule.waitUntil(timeoutMillis = 5_000) { pages.isNotEmpty() || lookups.isNotEmpty() }
        app.requestRosterProfiles(ALICE, ids)
        await { ids.all { app.profiles.cachedPresentation(it)?.displayName == "Member " + it.takeLast(4) } }
        assertEquals(listOf(ids), pages.toList())
        assertTrue(lookups.isEmpty())
    }

    /** A cold pending row must wait for its bound account and share the Members batch on activation. */
    @Test
    fun membersRetryColdInviteOnActivation() {
        sharedOnly = true
        val controller = ConversationController(app, group("12".repeat(16)))
        controller.members = listOf(member(ALICES_CONTACT, false))
        val invite = GroupPendingInvite(SHARED_CONTACT, queued = false)
        app.profiles.npubs.put(SHARED_CONTACT, "npub1pending")
        app.replaceActiveAccountForTest(BOB)
        composeRule.setThemedContent {
            RosterProfileEffect(controller, controller.presentedMembers, listOf(invite))
            GroupPendingInviteRow(app, invite, controller, onCopy = {}, onCancel = {})
        }
        composeRule.waitForIdle()
        settle()
        assertTrue(pages.isEmpty())
        assertTrue(lookups.isEmpty())
        composeRule.runOnIdle { app.replaceActiveAccountForTest(ALICE) }
        composeRule.waitForIdle()
        await { pages.isNotEmpty() }
        await { app.profiles.cachedPresentation(SHARED_CONTACT)?.displayName == "Member bbbb" }
        composeRule.onNodeWithText("Member bbbb").assertExists()
        assertEquals(listOf(listOf(ALICES_CONTACT, SHARED_CONTACT)), pages.toList())
        assertTrue(lookups.isEmpty())
    }

    /** Publishing our own profile clears remote names even while the composer stays mounted. */
    @Test
    fun mountedMentionsReadLocalProfilesAfterInvalidation() {
        sharedOnly = true
        val controller = ConversationController(app, group("12".repeat(16)))
        controller.members = listOf(member(ALICES_CONTACT, false))
        app.profiles.npubs.put(ALICES_CONTACT, "npub1member")
        var shown: Pair<String, String?>? = null
        composeRule.setContent {
            val candidate = rememberConversationMentionPickerState(controller, app).candidates.single()
            SideEffect { shown = candidate.displayName to candidate.avatarUrl }
        }
        await { app.profiles.cachedPresentation(ALICES_CONTACT)?.displayName == "Member aaaa" }
        composeRule.runOnIdle { assertEquals("Member aaaa", shown?.first) }
        val picture = "https://example.com/member.jpg"
        localProfiles = mapOf(ALICES_CONTACT to profilePortTestMetadata("Stored member").copy(picture = picture))
        invalidateMountedProfiles()
        composeRule.runOnIdle { assertEquals("Stored member" to picture, shown) }
        assertEquals(listOf(listOf(ALICES_CONTACT)), pages.toList())
        assertTrue(lookups.isEmpty())
    }

    /** The same mounted Members screen must restore both applied and pending profiles from disk. */
    @Test
    fun mountedMembersReadLocalProfilesAfterInvalidation() {
        sharedOnly = true
        val controller = ConversationController(app, group("12".repeat(16)))
        controller.members = listOf(member(ALICES_CONTACT, false))
        val invite = GroupPendingInvite(SHARED_CONTACT, queued = false)
        composeRule.setThemedContent {
            RosterProfileEffect(controller, controller.presentedMembers, listOf(invite))
            GroupPendingInviteRow(app, invite, controller, onCopy = {}, onCancel = {})
        }
        val ids = listOf(ALICES_CONTACT, SHARED_CONTACT)
        await { ids.all { app.profiles.cachedPresentation(it)?.displayName == "Member " + it.takeLast(4) } }
        composeRule.onNodeWithText("Member bbbb").assertExists()
        localProfiles = ids.associateWith { profilePortTestMetadata("Stored " + it.takeLast(4)) }
        invalidateMountedProfiles()
        composeRule.onNodeWithText("Stored bbbb").assertExists()
        assertEquals(listOf(ids), pages.toList())
        assertTrue(lookups.isEmpty())
    }

    /** Use the publication invalidation while preserving the composition, members and refresh cooldown. */
    private fun invalidateMountedProfiles() {
        composeRule.runOnIdle { app.profiles.notifyProfilesChanged() }
        composeRule.waitForIdle()
        await { localProfiles.all { (id, profile) -> app.userProfileCached(id) == profile } }
        composeRule.waitForIdle()
    }

    /** Timeline requests cannot take the roster-only retry, even when they arrive first. */
    @Test
    fun timelineRequestsLeaveEarlyRetryAvailableForTheRoster() {
        sharedOnly = true
        val ids = listOf(ALICES_CONTACT, SHARED_CONTACT)
        val owner = ProfileRefreshOwner(ALICE, app.profiles.profileCacheLifetime.capture())
        val elapsed = System.currentTimeMillis() - ProfileRefreshPolicy.MISSING_PROFILE_BACKOFF_MILLIS.first()
        ids.forEach { app.profiles.profileRefreshGate.deferVerification(it, elapsed, owner) }
        ids.forEach(app::requestProfile)
        app.requestRosterProfiles(ALICE, ids)
        await { pages.isNotEmpty() || lookups.isNotEmpty() }
        assertEquals(listOf(ids), pages.toList())
        assertTrue(lookups.isEmpty())
    }

    /** A due profile may be unchanged. The batch already checked the shared routes for it. */
    @Test
    fun matchingCachedRosterDoesNotRepeatSharedLookups() {
        cached = true
        sharedOnly = true
        val ids = (1..24).map { it.toString(16).padStart(64, '0') }
        app.requestRosterProfiles(ALICE, ids)
        await { ids.all { app.profiles.cachedPresentation(it)?.displayName == "Member " + it.takeLast(4) } }
        settle()
        assertEquals(listOf(ids), pages.toList())
        assertTrue(lookups.isEmpty())
    }

    /** One write route beyond bootstrap must not receive another lookup for every member. */
    @Test
    fun nonBootstrapWriteRelayIsAlreadyInTheBatch() {
        writes = listOf(relayOf(ALICE))
        val ids = (1..24).map { it.toString(16).padStart(64, '0') }
        app.requestRosterProfiles(ALICE, ids)
        await { ids.all { app.profiles.cachedPresentation(it)?.displayName == "Member " + it.takeLast(4) } }
        settle()
        assertEquals(listOf(ids), pages.toList())
        assertTrue(lookups.isEmpty())
    }

    /** A truncated multi-author response still contains the omitted member's old cached projection. */
    @Test
    fun cachedMemberOmittedByRelayGetsAnIndividualLookup() {
        writes = listOf(relayOf(ALICE))
        cachedOnly = setOf(ALICES_CONTACT)
        app.requestRosterProfiles(ALICE, listOf(ALICES_CONTACT, SHARED_CONTACT))
        await { app.profiles.cachedPresentation(ALICES_CONTACT)?.displayName == "Updated" }
        assertEquals(ALICES_CONTACT, lookups.single().first)
        assertTrue(relayOf(ALICE) in lookups.single().second)
    }

    /** A second unchanged answer cannot trigger a loop of short rechecks or advance missing backoff. */
    @Test
    fun ambiguousBatchGetsOneShortRetryWithinTheNormalCooldown() {
        val owner = ProfileRefreshOwner(ALICE, 1L)
        val gate = ProfileRefreshGate(retryCooldownMillis = 100L, hydratedCooldownMillis = 1_000L)
        val readOnly = listOf(relayOf(ALICE))
        assertTrue(gate.tryStart(ALICES_CONTACT, 0L, owner))
        gate.deferVerification(ALICES_CONTACT, 0L, owner, readOnly)
        assertTrue(!gate.tryStart(ALICES_CONTACT, 99L, owner, roster = true))
        assertTrue(!gate.tryStart(ALICES_CONTACT, 100L, owner))
        assertTrue(gate.tryStart(ALICES_CONTACT, 100L, owner, roster = true))
        assertEquals(readOnly, gate.checkedRoutes(ALICES_CONTACT, owner, 100L))
        gate.deferVerification(ALICES_CONTACT, 100L, owner)
        assertTrue(!gate.tryStart(ALICES_CONTACT, 200L, owner, roster = true))
        assertTrue(!gate.tryStart(ALICES_CONTACT, 999L, owner))
        assertTrue(gate.tryStart(ALICES_CONTACT, 1_000L, owner))
        assertTrue(gate.checkedRoutes(ALICES_CONTACT, owner, 1_000L).isEmpty())
    }

    /** A switch preserves the batch retry time without inheriting which relays the first account checked. */
    @Test
    fun rosterRetryAfterSwitchUsesTheNewAccountsRoutes() {
        val alice = ProfileRefreshOwner(ALICE, 1L)
        val bob = ProfileRefreshOwner(BOB, 2L)
        val gate = ProfileRefreshGate(retryCooldownMillis = 100L, hydratedCooldownMillis = 1_000L)
        assertTrue(gate.tryStart(SHARED_CONTACT, 0L, alice, roster = true))
        gate.deferVerification(SHARED_CONTACT, 0L, alice, listOf(relayOf(ALICE)))
        assertTrue(!gate.tryStart(SHARED_CONTACT, 100L, bob))
        assertTrue(gate.tryStart(SHARED_CONTACT, 100L, bob, roster = true))
        assertTrue(gate.checkedRoutes(SHARED_CONTACT, bob, 100L).isEmpty())
    }

    /** Once an early batch retry misses, normal failure backoff takes over for every caller. */
    @Test
    fun failedRosterRetryConsumesTheEarlyWindow() {
        val owner = ProfileRefreshOwner(ALICE, 1L)
        val gate = ProfileRefreshGate(retryCooldownMillis = 100L, hydratedCooldownMillis = 1_000L)
        for ((id, failed) in listOf(ALICES_CONTACT to false, SHARED_CONTACT to true)) {
            assertTrue(gate.tryStart(id, 0L, owner, roster = true))
            gate.deferVerification(id, 0L, owner)
            assertTrue(gate.tryStart(id, 100L, owner, roster = true))
            gate.finish(id, 100L, failed = failed, owner = owner)
            assertTrue(!gate.tryStart(id, 199L, owner, roster = true))
            assertTrue(gate.tryStart(id, 200L, owner, roster = true))
        }
    }

    /** Account-only read routes can still have a newer event than the cached projection. */
    @Test
    fun unchangedProfileChecksOnlyUncoveredRoutes() {
        cached = true
        app.requestRosterProfiles(ALICE, listOf(ALICES_CONTACT))
        await { lookups.isNotEmpty() }
        assertEquals(listOf(relayOf(ALICE)), lookups.single().second)
    }

    /** Six held single lookups must not block either the first page's hits or the next page. */
    @Test
    fun slowMissesDoNotDelayResolvedNamesOrLaterPages() {
        sharedOnly = true
        missing = BUSY.toSet()
        val ids = BUSY + (1..95).map { it.toString(16).padStart(64, '0') }
        app.requestRosterProfiles(ALICE, ids)
        await { lookups.size == BUSY.size }
        await {
            listOf(ids[BUSY.size], ids.last()).all {
                app.profiles.cachedPresentation(it)?.displayName == "Member " + it.takeLast(4)
            }
        }
        assertEquals(listOf(100, 1), pages.map { it.size })
        assertEquals(BUSY.toSet(), lookups.map { it.first }.toSet())
    }

    /** Missing projection rows use the bounded original route, never the next person's result. */
    @Test
    fun truncatedRosterFallsBackAndSplitsAtOneHundred() {
        sharedOnly = true
        truncated = true
        val ids = (1..101).map { it.toString(16).padStart(64, '0') }
        app.requestRosterProfiles(ALICE, ids)
        await { lookups.size == ids.size }
        assertEquals(listOf(100, 1), pages.map { it.size })
        assertEquals(ids.sorted(), lookups.map { it.first }.sorted())
    }

    /** The account captured by the view cannot leak its members into the next owner's lookup. */
    @Test
    fun staleRosterSkipsTheBatchAndReleasesEveryReservation() {
        holdRelayReads = true
        app.requestRosterProfiles(ALICE, listOf(ALICES_CONTACT))
        await { relayReads.isNotEmpty() }
        switchToBob()
        heldRelayRead.countDown()
        app.requestRosterProfiles(ALICE, listOf(ALICES_CONTACT))
        app.requestRosterProfiles(BOB, listOf(ALICES_CONTACT))
        await { pages.isNotEmpty() }
        settle()
        assertEquals(listOf(listOf(ALICES_CONTACT)), pages.toList())
        assertEquals(listOf(ALICE, BOB), relayReads.toList())
    }

    /** Clears the account caches and activates the other account, in the order of an account switch. */
    private fun switchToBob() {
        app.clearCrossAccountCachesForTest()
        app.replaceActiveAccountForTest(BOB)
    }

    /** Lets wrongly started work reach the engine. */
    private fun settle() =
        repeat(SETTLE_ROUNDS) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(POLL_MILLIS)
        }

    /** Runs the main looper until [condition] holds. */
    private fun await(condition: () -> Boolean) {
        repeat(AWAIT_ROUNDS) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(POLL_MILLIS)
        }
        assertTrue("condition did not hold: $lookups", condition())
    }

    /** Return the account routes only after the test allows this lookup to proceed. */
    private fun accountRoutes(account: String): List<String> {
        relayReads += account
        if (holdRelayReads) heldRelayRead.await(HOLD_SECONDS, TimeUnit.SECONDS)
        return if (sharedOnly) emptyList() else listOf(relayOf(account))
    }

    /** Return reversed results to exercise matching by identity rather than position. */
    private fun batchReply(ids: List<String>): List<CachedIdentityProjectionFfi> {
        pages.add(ids)
        return if (truncated) emptyList() else ids.reversed().map { projection(it, it !in missing) }
    }

    /** The relay has newer data for the author omitted from the multi-author response. */
    private fun storedProfile(id: String): UserProfileMetadataFfi? {
        localProfiles[id]?.let { return it }
        val refreshed = id in cachedOnly && lookups.any { it.first == id }
        return if (refreshed) profilePortTestMetadata("Updated") else null
    }

    /** Only cached members have profile data before the batch begins. */
    private fun cachedProjection(id: String) = projection(id, cached || id in cachedOnly)

    /** Records each lookup with its relays, and holds those of [BUSY] until [heldLookup] opens. */
    private fun lookup(
        id: String,
        relays: List<*>,
    ): UserProfileMetadataFfi {
        lookups += id to relays.map { it as String }
        if (id in BUSY) heldLookup.await(HOLD_SECONDS, TimeUnit.SECONDS)
        return profilePortTestMetadata("Person")
    }

    /** Expose the directory operations used by the roster and individual profile paths. */
    private fun engine(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "accountNip65Relays" -> accountRoutes(args!![0] as String)
                "accountRelayLists" ->
                    AccountRelayListsFfi(
                        complete = true,
                        missing = emptyList(),
                        defaultRelays = emptyList(),
                        bootstrapRelays = emptyList(),
                        nip65 = RelayListFfi(10_002uL, writes),
                        inbox = RelayListFfi(10_050uL, emptyList()),
                    )
                "classifyRelayEndpoints" ->
                    (args!![0] as List<*>).map { relay ->
                        RelayEndpointClassificationFfi(relay as String, relay, RelayEndpointPolicyFfi.ALLOWED)
                    }
                "cachedIdentityProjections" ->
                    (args!![0] as List<*>).map { cachedProjection(it as String) }
                "refreshProfiles" -> batchReply((args!![1] as List<*>).map { it as String })
                "refreshProfile" -> lookup(args!![0] as String, args[1] as List<*>)
                "userProfile" -> storedProfile(args!![0] as String)
                "displayName", "npub" -> null
                "defaultProfilePseudonym" -> "Quiet Otter"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "ProfileOwnerTestEngine"
                else -> error("Unexpected native call ${method.name}")
            }
        } as MarmotInterface

    private companion object {
        const val ALICE = "alice"
        const val BOB = "bob"
        const val HOLD_SECONDS = 30L
        const val POLL_MILLIS = 10L
        const val AWAIT_ROUNDS = 500
        const val SETTLE_ROUNDS = 20
        val ALICES_CONTACT = "aa".repeat(32)
        val SHARED_CONTACT = "bb".repeat(32)

        /** As many people as the app looks up at once. */
        val BUSY = (1..6).map { "c$it".repeat(32) }

        /** The one relay [account] published. */
        fun relayOf(account: String) = "wss://$account.example"
    }
}
