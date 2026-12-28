package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MissingRelayListKindFfi
import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import dev.ipf.marmotkit.RelayListFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.DirectNetworkPolicyRule
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.settings.AccountRelayEditor
import dev.ipf.whitenoise.android.ui.settings.AccountRelayRole
import dev.ipf.whitenoise.android.ui.settings.RelayListSession
import dev.ipf.whitenoise.android.ui.settings.RelayOperationState
import dev.ipf.whitenoise.android.ui.settings.RelayRoleEdit
import dev.ipf.whitenoise.android.ui.settings.relayListSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercises the Settings mutations through their native publication boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccountRelaySettingsEditTest {
    @get:Rule
    val directNetworkPolicyRule = DirectNetworkPolicyRule()

    /** Two quick switches on one list: the second builds on the first one's result and keeps the read-only relay. */
    @Test
    fun queuedSwitchesBuildOnEachOther() =
        runTest {
            val fixture = RelayFixture()
            val gate = RelayOperationState()
            val editor = AccountRelayEditor(fixture.app, ACCOUNT, gate)
            val session = RelayListSession(null).apply { confirmed = fixture.lists }

            /** Queues one Profile switch as the relay page does. */
            fun switch(
                url: String,
                present: Boolean,
            ) = session.enqueue(
                listOf(RelayRoleEdit(AccountRelayRole.Profile, url, present)),
                gate,
                launcher = { launch { it() } },
                mayPublish = { true },
            ) { edit, confirmed -> editor.setQueued(edit, confirmed, session) }
            assertTrue(switch(POSTING, present = false))
            assertTrue(switch(ADDED, present = true))
            testScheduler.advanceUntilIdle()
            coroutineContext.job.children.forEach { it.join() }
            assertEquals(
                listOf(setOf(OTHER_POSTING, READ_ONLY), setOf(OTHER_POSTING, READ_ONLY, ADDED)),
                fixture.nip65Writes,
            )
            assertEquals(listOf(OTHER_POSTING, ADDED), session.projected?.nip65?.relays)
        }

    /**
     * A removal queued behind a failed addition cannot take the last usable relay or fall back to other relays. The
     * refusal is shown on its own account, and never on the one that replaced it.
     */
    @Test
    fun queuedRemovalKeepsTheLastUsableRelay() =
        runTest {
            val fixture = RelayFixture(inbox = listOf(INBOX), activeAccountRef = ACCOUNT)
            val session = fixture.app.relayListSession()
            val removal = RelayRoleEdit(AccountRelayRole.Inbox, INBOX, present = false)
            val editor = AccountRelayEditor(fixture.app, ACCOUNT, RelayOperationState())
            assertNull(editor.setQueued(removal, fixture.lists, session))
            assertEquals(AppText.Resource(R.string.toast_relay_update_failed), fixture.app.toast?.title)
            fixture.app.clearToast()
            fixture.app.accountSession.handoff
                .beginRequest(OTHER_ACCOUNT)
            fixture.app.switchMediaSessionForTest(OTHER_ACCOUNT)
            assertNull(editor.setQueued(removal, fixture.lists, session))
            assertNull(fixture.app.toast)
            assertEquals(emptyList<Set<String>>(), fixture.inboxWrites)
        }

    /** Turning Profile on and quickly off again for a read-only relay leaves its read-only entry published. */
    @Test
    fun queuedRemovalLeavesAReadOnlyRelay() =
        runTest {
            val fixture = RelayFixture()
            val removal = RelayRoleEdit(AccountRelayRole.Profile, READ_ONLY, present = false)
            val editor = AccountRelayEditor(fixture.app, ACCOUNT, RelayOperationState())
            assertEquals(fixture.lists, editor.setQueued(removal, fixture.lists, RelayListSession(null)))
            assertEquals(emptyList<Set<String>>(), fixture.nip65Writes)
        }

    /** Adding a posting relay includes the read-only address in the replacement list. */
    @Test
    fun addingNip65RelayPreservesReadOnlyRelay() =
        runTest {
            val fixture = RelayFixture()
            fixture.app.addAccountRelay(ACCOUNT, RelayListKind.Nip65, ADDED)
            assertEquals(listOf(setOf(POSTING, OTHER_POSTING, READ_ONLY, ADDED)), fixture.nip65Writes)
        }

    /** Removing one of two posting relays still publishes the read-only address. */
    @Test
    fun removingNip65RelayPreservesReadOnlyRelay() =
        runTest {
            val fixture = RelayFixture()
            fixture.app.removeAccountRelay(ACCOUNT, RelayListKind.Nip65, POSTING)
            assertEquals(listOf(setOf(OTHER_POSTING, READ_ONLY)), fixture.nip65Writes)
        }

    /** The Inbox setter uses the Inbox projection, keeps an earlier addition and does not read the NIP-65 union. */
    @Test
    fun inboxEditsUseOnlyInboxRelays() =
        runTest {
            val fixture = RelayFixture(failFullRead = true)
            val localEdits = mutableListOf<RelayListChange>()
            fixture.app.addAccountRelay(ACCOUNT, RelayListKind.Inbox, "$ADDED/", localEdits::add)
            fixture.app.removeAccountRelay(ACCOUNT, RelayListKind.Inbox, INBOX, localEdits::add)
            assertEquals(
                listOf(setOf(INBOX, OTHER_INBOX, "$ADDED/"), setOf(OTHER_INBOX, "$ADDED/")),
                fixture.inboxWrites,
            )
            assertEquals(emptyList<Set<String>>(), fixture.nip65Writes)
            assertEquals(
                listOf(
                    RelayListChange(RelayListKind.Inbox, setOf(ADDED), emptySet()),
                    RelayListChange(RelayListKind.Inbox, emptySet(), setOf(INBOX)),
                ),
                localEdits,
            )
        }

    /** Native URL spelling changes must not claim earlier remote additions as local edits. */
    @Test
    fun inboxEditDoesNotClaimExistingRelaysWithEquivalentUrls() =
        runTest {
            val queriedRelay = "$OTHER_INBOX/?view=1"
            val fixture =
                RelayFixture(
                    inbox = listOf("$INBOX:443", "$OTHER_INBOX:443?view=1"),
                    classifyEndpoint = {
                        when (it) {
                            "$INBOX:443" -> INBOX
                            "$OTHER_INBOX:443?view=1" -> queriedRelay
                            else -> it
                        }
                    },
                )
            val localEdits = mutableListOf<RelayListChange>()
            fixture.app.addAccountRelay(ACCOUNT, RelayListKind.Inbox, ADDED, localEdits::add)

            assertEquals(listOf(setOf(INBOX, queriedRelay, ADDED)), fixture.inboxWrites)
            assertEquals(listOf(RelayListChange(RelayListKind.Inbox, setOf(ADDED), emptySet())), localEdits)
        }

    /** Adding a pair publishes once, and a rejected second address leaves the existing list intact. */
    @Test
    fun addingTwoInboxRelaysRequiresBothBeforePublishing() =
        runTest {
            val second = "wss://8.8.8.8"
            val pair = listOf(ADDED, second)
            val custom = "wss://münchen.example:8443"
            val normalized = "wss://xn--mnchen-3ya.example:8443"
            val allowed =
                RelayFixture(
                    inbox = listOf(INBOX, custom),
                    classifyEndpoint = { if (it == custom) normalized else it },
                )
            val localEdits = mutableListOf<RelayListChange>()
            val published =
                allowed.app.addAccountRelays(
                    ACCOUNT,
                    RelayListKind.Inbox,
                    pair,
                    keepExistingInboxRelays = true,
                    onPublished = localEdits::add,
                )
            assertNotNull(published)
            assertEquals(listOf(RelayListChange(RelayListKind.Inbox, pair.toSet(), emptySet())), localEdits)
            assertEquals(listOf(setOf(INBOX, normalized) + pair), allowed.inboxWrites)
            assertEquals(emptyList<Set<String>>(), allowed.nip65Writes)

            val blocked = RelayFixture(retired = setOf(second))
            val rejected =
                blocked.app.addAccountRelays(
                    ACCOUNT,
                    RelayListKind.Inbox,
                    pair,
                    keepExistingInboxRelays = true,
                ) {
                    error("Unexpected publication")
                }
            assertNull(rejected)
            assertEquals(emptyList<Set<String>>(), blocked.inboxWrites)
            assertEquals(emptyList<Set<String>>(), blocked.nip65Writes)
        }

    /** Recommendations never replace a retired Inbox entry and name it for manual review. */
    @Test
    fun recommendedInboxRelaysDoNotReplaceRetiredPublishedEntries() =
        runTest {
            val retired = "wss://relay.nostr.band"
            val pair = listOf(ADDED, "wss://8.8.8.8")
            val fixture = RelayFixture(inbox = listOf(retired), retired = setOf(retired), activeAccountRef = ACCOUNT)
            val result =
                fixture.app.addAccountRelays(ACCOUNT, RelayListKind.Inbox, pair, keepExistingInboxRelays = true)
            assertNull(result)
            assertEquals(emptyList<Set<String>>(), fixture.inboxWrites)
            assertEquals(emptyList<Set<String>>(), fixture.nip65Writes)
            val context = fixture.app.appContext
            val instruction = context.getString(R.string.error_remove_invalid_relay_urls_first)
            val detail = fixture.app.toast?.detail
            assertEquals("$instruction\n$retired", detail?.resolve(context))
        }

    /** Adding a relay keeps an imported custom port if MarmotKit allows it. */
    @Test
    fun inboxAdditionPreservesOnlyAllowedImportedRelaysOnCustomPorts() =
        runTest {
            val allowed = "wss://münchen.example:8443"
            val normalized = "wss://xn--mnchen-3ya.example:8443"
            val retired = "wss://retired-relay.example:4443"
            val fixture =
                RelayFixture(
                    inbox = listOf(allowed, retired),
                    retired = setOf(retired),
                    classifyEndpoint = { if (it == allowed) normalized else it },
                )
            assertNull(fixture.app.addAccountRelay(ACCOUNT, RelayListKind.Inbox, "wss://new-relay.example:8443"))
            fixture.app.addAccountRelay(ACCOUNT, RelayListKind.Inbox, ADDED)
            assertEquals(listOf(setOf(normalized, ADDED)), fixture.inboxWrites)
            assertEquals(emptyList<Set<String>>(), fixture.nip65Writes)
        }

    /** Removing the last allowed posting relay is refused when the other posting relay is retired. */
    @Test
    fun removalThatLeavesOnlyReadOnlyRelaysIsRefused() =
        runTest {
            val fixture = RelayFixture(posting = listOf(POSTING, RETIRED), retired = setOf(RETIRED))
            val result =
                fixture.app.removeAccountRelay(ACCOUNT, RelayListKind.Nip65, POSTING) {
                    error("Unexpected publication")
                }
            assertNull(result)
            assertEquals(emptyList<Set<String>>(), fixture.nip65Writes)
        }

    /** Removing the retired relay itself still publishes the surviving posting and read-only relays. */
    @Test
    fun removingRetiredRelayKeepsPostingAndReadOnlyRelays() =
        runTest {
            val fixture = RelayFixture(posting = listOf(POSTING, RETIRED), retired = setOf(RETIRED))
            fixture.app.removeAccountRelay(ACCOUNT, RelayListKind.Nip65, RETIRED)
            assertEquals(listOf(setOf(POSTING, READ_ONLY)), fixture.nip65Writes)
        }

    /** A failed full-list read must never publish an incomplete replacement. */
    @Test
    fun nip65EditsDoNotPublishWhenFullListReadFails() =
        runTest {
            val fixture = RelayFixture(failFullRead = true)
            assertNull(fixture.app.addAccountRelay(ACCOUNT, RelayListKind.Nip65, ADDED))
            assertNull(fixture.app.removeAccountRelay(ACCOUNT, RelayListKind.Nip65, POSTING))
            assertEquals(emptyList<Set<String>>(), fixture.nip65Writes)
        }

    /** Switching accounts while restoring default relays suppresses stale success and failure notices. */
    @Test
    fun restoreDefaultRelaysSuppressesStaleNoticesAfterAccountSwitch() =
        runBlocking {
            for (fail in listOf(false, true)) {
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val fixture =
                    RelayFixture(
                        activeAccountRef = ACCOUNT,
                        onPublishRelayLists = {
                            entered.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                            if (fail) error("relay restore failed")
                        },
                    )
                val restore = async(Dispatchers.Default) { fixture.app.restoreDefaultAccountRelays(ACCOUNT) }
                check(entered.await(5, TimeUnit.SECONDS))
                fixture.app.accountSession.handoff
                    .beginRequest(OTHER_ACCOUNT)
                fixture.app.switchMediaSessionForTest(OTHER_ACCOUNT)
                release.countDown()
                restore.await()
                assertNull(
                    "stale restore must not publish transient notice to replacement account",
                    fixture.app.transientNotice,
                )
                assertNull(
                    "stale restore must not publish error toast to replacement account",
                    fixture.app.toast,
                )
            }
        }

    /** Switching accounts during individual relay-list edits suppresses stale success and failure notices. */
    @Test
    fun relayListEditSuppressesStaleNoticesAfterAccountSwitch() =
        runBlocking {
            for (fail in listOf(false, true)) {
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val fixture =
                    RelayFixture(
                        activeAccountRef = ACCOUNT,
                        onSetInbox = {
                            entered.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                            if (fail) error("inbox relay update failed")
                        },
                    )
                val edit =
                    async(Dispatchers.Default) {
                        fixture.app.addAccountRelay(ACCOUNT, RelayListKind.Inbox, ADDED)
                    }
                check(entered.await(5, TimeUnit.SECONDS))
                fixture.app.accountSession.handoff
                    .beginRequest(OTHER_ACCOUNT)
                fixture.app.switchMediaSessionForTest(OTHER_ACCOUNT)
                release.countDown()
                edit.await()
                assertNull(
                    "stale edit must not publish transient notice to replacement account",
                    fixture.app.transientNotice,
                )
                assertNull(
                    "stale edit must not publish error toast to replacement account",
                    fixture.app.toast,
                )
            }
        }

    /** Completing a relay-list edit while still on the initiating account still publishes feedback. */
    @Test
    fun relayListEditPublishesFeedbackWhileInitiatingAccountRemainsActive() =
        runTest {
            val fixture = RelayFixture(activeAccountRef = ACCOUNT)
            assertNotNull(fixture.app.addAccountRelay(ACCOUNT, RelayListKind.Inbox, ADDED))
            assertNotNull(fixture.app.transientNotice)
            assertNull(fixture.app.toast)
        }

    /** Adding to an Inbox list this device never saw reads the published one first and keeps its relays (#3818). */
    @Test
    fun addingToAnUnseenInboxListKeepsItsPublishedRelays() =
        runTest {
            val fixture = RelayFixture(unseen = listOf(MissingRelayListKindFfi.INBOX), onFetch = { true })
            assertNotNull(fixture.app.addAccountRelay(ACCOUNT, RelayListKind.Inbox, ADDED))
            assertEquals(1, fixture.fetches)
            assertEquals(listOf(setOf(INBOX, OTHER_INBOX, ADDED)), fixture.inboxWrites)
        }

    /** Adding to an unseen NIP-65 list keeps its published relays, the read-only one included. */
    @Test
    fun addingToAnUnseenNip65ListKeepsItsPublishedAndReadOnlyRelays() =
        runTest {
            val fixture = RelayFixture(unseen = listOf(MissingRelayListKindFfi.NIP65), onFetch = { true })
            assertNotNull(fixture.app.addAccountRelay(ACCOUNT, RelayListKind.Nip65, ADDED))
            assertEquals(listOf(setOf(POSTING, OTHER_POSTING, READ_ONLY, ADDED)), fixture.nip65Writes)
        }

    /** A read of the published lists that fails publishes nothing to either list. */
    @Test
    fun failedReadOfAnUnseenListPublishesNothing() =
        runTest {
            val unseen = listOf(MissingRelayListKindFfi.NIP65, MissingRelayListKindFfi.INBOX)
            val fixture =
                RelayFixture(unseen = unseen, activeAccountRef = ACCOUNT, onFetch = { error("relays did not answer") })
            assertNull(fixture.app.addAccountRelay(ACCOUNT, RelayListKind.Inbox, ADDED))
            assertNull(fixture.app.addAccountRelay(ACCOUNT, RelayListKind.Nip65, ADDED))
            assertEquals(emptyList<Set<String>>(), fixture.inboxWrites)
            assertEquals(emptyList<Set<String>>(), fixture.nip65Writes)
            assertEquals(AppText.Resource(R.string.relay_list_read_failed_kept), fixture.app.toast?.detail)
        }

    /** A cache that cannot be read stops the edit, even when the edit's own read of it would then succeed. */
    @Test
    fun failedCacheReadBeforeAnUnseenListEditPublishesNothing() =
        runTest {
            for (kind in RelayListKind.entries) {
                val unseen = listOf(MissingRelayListKindFfi.NIP65, MissingRelayListKindFfi.INBOX)
                val fixture = RelayFixture(unseen = unseen, activeAccountRef = ACCOUNT, failedCacheReads = 1) { true }
                assertNull(fixture.app.addAccountRelay(ACCOUNT, kind, ADDED))
                assertEquals(0, fixture.fetches)
                assertEquals(emptyList<Set<String>>(), fixture.inboxWrites + fixture.nip65Writes)
                assertEquals(AppText.Resource(R.string.relay_list_read_failed_kept), fixture.app.toast?.detail)
            }
        }

    /** A read that finds no list publishes nothing for a caller that cannot ask the person first. */
    @Test
    fun unseenListNotFoundIsNotPublishedWithoutConfirmation() =
        runTest {
            val fixture =
                RelayFixture(unseen = listOf(MissingRelayListKindFfi.INBOX), activeAccountRef = ACCOUNT) { false }
            assertNull(fixture.app.addAccountRelay(ACCOUNT, RelayListKind.Inbox, ADDED))
            assertEquals(emptyList<Set<String>>(), fixture.inboxWrites)
            assertEquals(AppText.Resource(R.string.relay_list_not_found_kept), fixture.app.toast?.detail)
        }

    /** A new list the person confirmed is published without another read, holding only the added relay. */
    @Test
    fun confirmedNewListIsPublishedWithoutAnotherRead() =
        runTest {
            val fixture = RelayFixture(unseen = listOf(MissingRelayListKindFfi.INBOX))
            val app = fixture.app
            assertNotNull(app.addAccountRelays(ACCOUNT, RelayListKind.Inbox, listOf(ADDED), newListConfirmed = true))
            assertEquals(0, fixture.fetches)
            assertEquals(listOf(setOf(ADDED)), fixture.inboxWrites)
        }

    /**
     * Switching accounts while the published lists are read shows the replacement account nothing. A list the read
     * finds is still published whole for the account that asked, and a failed read publishes nothing.
     */
    @Test
    fun readOfAnUnseenListSuppressesStaleNoticesAfterAccountSwitch() =
        runBlocking {
            for (found in listOf(true, false)) {
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val unseen = listOf(MissingRelayListKindFfi.INBOX)
                val fixture =
                    RelayFixture(unseen = unseen, activeAccountRef = ACCOUNT) {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        check(found) { "relays did not answer" }
                        true
                    }
                val edit =
                    async(Dispatchers.Default) {
                        fixture.app.addAccountRelay(ACCOUNT, RelayListKind.Inbox, ADDED)
                    }
                check(entered.await(5, TimeUnit.SECONDS))
                fixture.app.accountSession.handoff
                    .beginRequest(OTHER_ACCOUNT)
                fixture.app.switchMediaSessionForTest(OTHER_ACCOUNT)
                release.countDown()
                assertEquals(found, edit.await() != null)
                val writes = if (found) listOf(setOf(INBOX, OTHER_INBOX, ADDED)) else emptyList()
                assertEquals(writes, fixture.inboxWrites)
                assertNull(fixture.app.transientNotice)
                assertNull(fixture.app.toast)
            }
        }

    /**
     * Models the posting projection and the full declared list as separate native return values. Each
     * successful setter call replaces them, the way MarmotKit keeps [READ_ONLY] read-only, and [retired]
     * endpoints classify as RETIRED. The [unseen] lists are published on relays but not cached here, and a relay
     * fetch asks [onFetch] whether the relays return them. Fetching otherwise fails, so a test of a cached list
     * also proves that its edit does not read from relays. The first [failedCacheReads] cache reads fail.
     */
    private class RelayFixture(
        failFullRead: Boolean = false,
        posting: List<String> = listOf(POSTING, OTHER_POSTING),
        inbox: List<String> = listOf(INBOX, OTHER_INBOX),
        retired: Set<String> = emptySet(),
        activeAccountRef: String? = null,
        classifyEndpoint: (String) -> String = { it },
        onPublishRelayLists: () -> Unit = {},
        onSetInbox: () -> Unit = {},
        unseen: List<MissingRelayListKindFfi> = emptyList(),
        private var failedCacheReads: Int = 0,
        onFetch: () -> Boolean = { error("Unexpected relay fetch") },
    ) {
        private val published =
            AccountRelayListsFfi(
                complete = true,
                missing = emptyList(),
                defaultRelays = emptyList(),
                bootstrapRelays = emptyList(),
                nip65 = RelayListFfi(kind = 10_002uL, relays = posting),
                inbox = RelayListFfi(kind = 10_050uL, relays = inbox),
            )
        private val nip65Unseen = MissingRelayListKindFfi.NIP65 in unseen
        private val inboxUnseen = MissingRelayListKindFfi.INBOX in unseen
        private var declared = if (nip65Unseen) emptyList() else posting + READ_ONLY
        var lists =
            published.copy(
                complete = unseen.isEmpty(),
                missing = unseen,
                nip65 = published.nip65.copy(relays = if (nip65Unseen) emptyList() else posting),
                inbox = published.inbox.copy(relays = if (inboxUnseen) emptyList() else inbox),
            )
            private set
        val nip65Writes = mutableListOf<Set<String>>()
        val inboxWrites = mutableListOf<Set<String>>()
        var fetches = 0
            private set

        /** Merges the published lists into the cache, as a relay fetch that finds them does. */
        private fun receivePublished() {
            if (MissingRelayListKindFfi.NIP65 in lists.missing) declared = published.nip65.relays + READ_ONLY
            lists =
                lists.copy(
                    complete = true,
                    missing = emptyList(),
                    nip65 = if (MissingRelayListKindFfi.NIP65 in lists.missing) published.nip65 else lists.nip65,
                    inbox = if (MissingRelayListKindFfi.INBOX in lists.missing) published.inbox else lists.inbox,
                )
        }

        private val native =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "accountRelayLists" -> {
                        check(failedCacheReads-- <= 0) { "Cache unavailable" }
                        lists
                    }
                    "accountNip65Relays" -> {
                        check(!failFullRead) { "Full list unavailable" }
                        declared
                    }
                    "classifyRelayEndpoints" ->
                        (args!![0] as List<*>).map { raw ->
                            val endpoint = raw as String
                            val policy =
                                if (endpoint in retired) {
                                    RelayEndpointPolicyFfi.RETIRED
                                } else {
                                    RelayEndpointPolicyFfi.ALLOWED
                                }
                            RelayEndpointClassificationFfi(endpoint, classifyEndpoint(endpoint), policy)
                        }
                    "setAccountNip65Relays" -> {
                        val written = (args!![1] as List<*>).map { it as String }
                        nip65Writes += written.toSet()
                        declared = written
                        lists =
                            lists.copy(
                                missing = lists.missing - MissingRelayListKindFfi.NIP65,
                                nip65 = lists.nip65.copy(relays = written - READ_ONLY),
                            )
                        lists
                    }
                    "setAccountInboxRelays" -> {
                        onSetInbox()
                        val written = (args!![1] as List<*>).map { it as String }
                        inboxWrites += written.toSet()
                        lists =
                            lists.copy(
                                missing = lists.missing - MissingRelayListKindFfi.INBOX,
                                inbox = lists.inbox.copy(relays = written),
                            )
                        lists
                    }
                    "refreshUserRelayLists" -> {
                        fetches++
                        if (onFetch()) receivePublished()
                        lists
                    }
                    "publishRelayLists" -> {
                        onPublishRelayLists()
                        Unit
                    }
                    else -> error("Unexpected native call: ${method.name}")
                }
            } as MarmotInterface
        val app: WhiteNoiseAppState =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext<Context>(),
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accountIdHexResolver = { null },
                accounts = listOf(UiOtherFixtures.account(ACCOUNT, ACCOUNT_ID)),
                activeAccountRef = activeAccountRef,
                initialMarmotRuntime = AppMarmotRuntime("relay-settings-test", native),
            )
    }

    private companion object {
        const val ACCOUNT = "alice"
        val ACCOUNT_ID = "a1".repeat(32)
        const val OTHER_ACCOUNT = "bob"
        const val POSTING = "wss://posting.example.com"
        const val OTHER_POSTING = "wss://other-posting.example.com"
        const val READ_ONLY = "wss://read-only.example.com"
        const val RETIRED = "wss://retired.example.com"
        const val INBOX = "wss://inbox.example.com"
        const val OTHER_INBOX = "wss://other-inbox.example.com"
        const val ADDED = "wss://1.1.1.1"
    }
}
