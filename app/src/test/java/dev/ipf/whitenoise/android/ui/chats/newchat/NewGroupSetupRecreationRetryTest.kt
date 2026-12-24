package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.CreateGroupOptionsFfi
import dev.ipf.marmotkit.CreatedGroupFfi
import dev.ipf.marmotkit.DetailedGroupCreationResultFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MemberResolutionOutcomeFfi
import dev.ipf.marmotkit.MemberResolutionStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.CATCH_UP_WITH_ID_METHOD
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cachedNpub
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Verifies group setup preserves the committed retry ID across recreation during off-main key lookup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class NewGroupSetupRecreationRetryTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Recreating setup while skipped-member key lookup is suspended retries the committed group with one create. */
    @Test
    fun recreationDuringSkippedMemberKeyLookupRetriesCommittedGroupOnce() {
        val lookupStarted = CompletableDeferred<Unit>()
        val releaseLookup = CompletableDeferred<Unit>()
        val createCalls = AtomicInteger()
        val detailsCalls = AtomicInteger()
        val opened = CopyOnWriteArrayList<ChatListItem>()
        val state =
            appState(
                native = nativeRuntime(createCalls, detailsCalls),
                npubReader = gatedNpubReader(createCalls, lookupStarted, releaseLookup),
            )
        seedLocalDuplicateAlex(state)
        val candidates =
            listOf(
                RecipientSearch.Candidate(PEER_A, "Alex", ""),
                RecipientSearch.Candidate(PEER_B, "Alex", ""),
            )
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            WhiteNoiseTheme {
                NewGroupSetupScreen(
                    appState = state,
                    members = candidates,
                    onBack = {},
                    onCreateCompletedOpen = { item, _ -> opened += item },
                )
            }
        }
        composeRule.onNodeWithTag("group_setup.name").performTextReplacement("Weekend Crew")
        composeRule.onNodeWithTag("group_setup.create").performClick()
        waitUntilMainIdle { lookupStarted.isCompleted }
        assertEquals(1, createCalls.get())
        assertTrue(opened.isEmpty())

        restoration.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithTag("group_setup.create").assertIsDisplayed()
        composeRule
            .onNodeWithTag("group_setup.create")
            .assertTextContains(context.getString(R.string.new_message_open_chat))
        releaseLookup.complete(Unit)
        composeRule.runOnIdle { ShadowLooper.idleMainLooper() }
        assertTrue(opened.isEmpty())

        composeRule.onNodeWithTag("group_setup.create").performClick()
        waitUntilMainIdle { opened.isNotEmpty() }
        assertEquals(listOf(GROUP_ID), opened.map { it.group.groupIdHex })
        assertEquals(1, createCalls.get())
        assertEquals(1, detailsCalls.get())
    }

    /** Toggled co-admins cross the native create boundary, survive partial resolution, and lock on canonical retry. */
    @Test
    fun toggledInitialAdminsCrossNativeCreateAndLockAfterCanonicalRecreation() {
        val lookupStarted = CompletableDeferred<Unit>()
        val releaseLookup = CompletableDeferred<Unit>()
        val createCalls = AtomicInteger()
        val detailsCalls = AtomicInteger()
        val capturedAdmins = CopyOnWriteArrayList<List<String>>()
        val opened = CopyOnWriteArrayList<ChatListItem>()
        val state =
            appState(
                native = nativeRuntime(createCalls, detailsCalls, capturedAdmins),
                npubReader = gatedNpubReader(createCalls, lookupStarted, releaseLookup),
            )
        seedLocalDuplicateAlex(state)
        val candidates =
            listOf(
                RecipientSearch.Candidate(PEER_A, "Alex", ""),
                RecipientSearch.Candidate(PEER_B, "Alex", ""),
            )
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            WhiteNoiseTheme {
                NewGroupSetupScreen(
                    appState = state,
                    members = candidates,
                    onBack = {},
                    onCreateCompletedOpen = { item, _ -> opened += item },
                )
            }
        }
        composeRule.onNodeWithTag("group_setup.name").performTextReplacement("Co-Admin Crew")
        composeRule.onNodeWithTag("group_setup.admin.$PEER_A", useUnmergedTree = true).performClick()
        composeRule.onNodeWithTag("group_setup.create").performClick()
        val openChat = context.getString(R.string.new_message_open_chat)
        waitUntilMainIdle {
            lookupStarted.isCompleted &&
                composeRule.onAllNodesWithText(openChat).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf(listOf(PEER_A)), capturedAdmins.toList())

        restoration.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithTag("group_setup.create").assertTextContains(openChat)
        composeRule
            .onAllNodes(hasContentDescription("${context.getString(R.string.admin)}, Alex"))[0]
            .assertIsOn()
            .assertIsNotEnabled()
        releaseLookup.complete(Unit)
        composeRule.runOnIdle { ShadowLooper.idleMainLooper() }
        composeRule.onNodeWithTag("group_setup.create").performClick()
        waitUntilMainIdle { opened.isNotEmpty() }

        assertEquals(listOf(GROUP_ID), opened.map { it.group.groupIdHex })
        assertEquals(1, createCalls.get())
        assertEquals(1, detailsCalls.get())
    }

    /** Drains the Robolectric main looper while waiting for off-main continuations to resume UI state. */
    private fun waitUntilMainIdle(condition: () -> Boolean) {
        composeRule.waitUntil(5_000) {
            ShadowLooper.idleMainLooper()
            condition()
        }
    }

    /** Leaves the cache cold before creation, then suspends post-commit key lookup until released. */
    private fun gatedNpubReader(
        createCalls: AtomicInteger,
        lookupStarted: CompletableDeferred<Unit>,
        releaseLookup: CompletableDeferred<Unit>,
    ): suspend (String) -> String? =
        { hex ->
            if (createCalls.get() == 0) {
                null
            } else {
                lookupStarted.complete(Unit)
                releaseLookup.await()
                when (hex) {
                    PEER_A -> NPUB_A
                    PEER_B -> NPUB_B
                    else -> null
                }
            }
        }

    /** Seeds two locally named duplicate contacts while keeping the npub presentation cache cold. */
    private fun seedLocalDuplicateAlex(state: WhiteNoiseAppState) =
        runBlocking {
            assertTrue(state.saveContactPrivateDetails(ACCOUNT, PEER_A, "Alex", "", ContactPictureChange.Keep) { true })
            assertTrue(state.saveContactPrivateDetails(ACCOUNT, PEER_B, "Alex", "", ContactPictureChange.Keep) { true })
            assertNull(state.profiles.cachedNpub(PEER_A))
            assertNull(state.profiles.cachedNpub(PEER_B))
        }

    /** Builds an app state with an injected Marmot runtime and controllable off-main npub reader. */
    private fun appState(
        native: MarmotInterface,
        npubReader: suspend (String) -> String?,
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { ref -> if (ref == ACCOUNT) SELF else ref },
            accounts = listOf(AccountSummaryFfi(ACCOUNT, SELF, true, false, false, true, false)),
            activeAccountRef = ACCOUNT,
            profileReader = { null },
            profileDisplayNameReader = { null },
            profileRefreshRequest = {},
            npubPresentationReader = npubReader,
            initialMarmotRuntime = AppMarmotRuntime("new-group-recreate-test", native),
            marmotIoDispatcher = Dispatchers.IO,
            marmotTransferDispatcher = Dispatchers.IO,
        )

    /** Returns a fake runtime that commits once with skipped duplicate contacts and serves details on retry. */
    private fun nativeRuntime(
        createCalls: AtomicInteger,
        detailsCalls: AtomicInteger,
        capturedAdmins: CopyOnWriteArrayList<List<String>> = CopyOnWriteArrayList(),
    ): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { _, method, args ->
            when (method.name) {
                "createGroupWithOptionsDetailed" -> {
                    createCalls.incrementAndGet()
                    capturedAdmins += (args!![3] as CreateGroupOptionsFfi).initialAdmins
                    DetailedGroupCreationResultFfi(
                        created =
                            CreatedGroupFfi(
                                groupIdHex = GROUP_ID,
                                chatListRow =
                                    StateRecords.chatListRow(
                                        groupIdHex = GROUP_ID,
                                        title = "Weekend Crew",
                                        groupName = "Weekend Crew",
                                        updatedAt = 0uL,
                                    ),
                            ),
                        memberOutcomes =
                            listOf(
                                MemberResolutionOutcomeFfi(PEER_A, MemberResolutionStatusFfi.MISSING_INBOX_ROUTE, 0u),
                                MemberResolutionOutcomeFfi(PEER_B, MemberResolutionStatusFfi.OBSOLETE_KEY_PACKAGE, 0u),
                            ),
                    )
                }
                "groupDetails" -> {
                    assertEquals(GROUP_ID, args!![1])
                    detailsCalls.incrementAndGet()
                    committedGroupDetails()
                }
                "listMedia" -> emptyList<Any>()
                "catchUpAccounts", CATCH_UP_WITH_ID_METHOD, "catchUpAccountsWithId" -> 0UL
                "toString" -> "NewGroupSetupRecreationNative"
                "hashCode" -> 1
                "equals" -> false
                else -> error("Unexpected native call ${method.name}")
            }
        } as MarmotInterface

    /** Returns authoritative details for the committed group when the restored screen retries opening it. */
    private fun committedGroupDetails(): GroupDetailsFfi =
        GroupDetailsFfi(
            mlsState =
                AppGroupMlsStateFfi(
                    groupIdHex = GROUP_ID,
                    protocolProfile = AppProtocolProfileFfi.CURRENT,
                    lifecycleState = GroupLifecycleStateFfi.STABLE,
                    epoch = 0uL,
                    memberCount = 1u,
                    unrecoverable = false,
                    requiredAppComponents = emptyList(),
                    disbandingEnabled = false,
                    disbanding = false,
                    disbandingBlockers = emptyList(),
                    disbandRequest = null,
                    encryptionStatus = GroupEncryptionStatusFfi.UNAVAILABLE,
                ),
            group =
                StateRecords.groupRecord(
                    groupIdHex = GROUP_ID,
                    endpoint = "endpoint",
                    name = "Weekend Crew",
                    description = "",
                    relays = listOf("wss://relay.example"),
                    nostrGroupIdHex = "nostr-group",
                ),
            members =
                listOf(
                    GroupMemberDetailsFfi(
                        memberIdHex = SELF,
                        account = ACCOUNT,
                        local = true,
                        isAdmin = true,
                        isSelf = true,
                        npub = "npub-self",
                        displayName = "Alice",
                    ),
                ),
        )

    private companion object {
        const val ACCOUNT = "alice"
        const val GROUP_ID = "created-group-1"
        val SELF = "aa".repeat(32)
        val PEER_A = "cc".repeat(32)
        val PEER_B = "dd".repeat(32)
        const val NPUB_A = "npub1aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa1111"
        const val NPUB_B = "npub1bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb2222"
    }
}
