package dev.ipf.whitenoise.android.ui.navigation

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.SavedStateHandle
import dev.ipf.whitenoise.android.audio.tts.TtsConversationDestination
import dev.ipf.whitenoise.android.audio.tts.TtsPassage
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.MembershipRemoval
import dev.ipf.whitenoise.android.state.noteMaterializedGroupMembershipChanged
import dev.ipf.whitenoise.android.state.removeChatRow
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.account.ProfileSwitcherSelection
import dev.ipf.whitenoise.android.ui.chats.ChatListAccountSheets
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchSenderFilter
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTransitions
import dev.ipf.whitenoise.android.ui.chats.WelcomeAction
import dev.ipf.whitenoise.android.ui.chats.rememberChatListAccountSheets
import dev.ipf.whitenoise.android.ui.chats.rememberFolderChoice
import dev.ipf.whitenoise.android.ui.chats.welcomeActions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Only the navigation that requested a chat can install its asynchronous exact row. */
@RunWith(RobolectricTestRunner::class)
class OffscreenChatOwnershipTest {
    private val effectJobs = MainLooperEffectJobs()
    private val failure = HeldRouteReads(effectJobs, timeoutMillis = 10_000L)

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>(effectContext = effectJobs)

    /** State left by a previous Activity displaying a conversation. */
    private fun savedRoute(id: String) =
        SavedStateHandle(
            mapOf(
                "main_shell_selected_account_ref" to ConversationTimelineTestIds.ACCOUNT_REF,
                "main_shell_selected_group_id" to id,
            ),
        )

    /** Track the effect that consumes the failure, so paging and remount never race its continuation. */
    private fun failFirstRead(reads: AtomicInteger): ReturnFixture =
        ReturnFixture(beforeChatListRow = {
            if (reads.incrementAndGet() == 1) {
                failure.awaitRelease()
                error("temporary failure")
            }
        })

    /** A temporary read failure leaves restoration to the next mount, even if pagination finds the row. */
    @Test fun failedReadCannotOpenALaterPageUntilRemount() =
        runBlocking {
            val reads = AtomicInteger()
            val fixture = failFirstRead(reads)
            val id = fixture.target.groupIdHex
            val owner = ConversationTimelineTestIds.ACCOUNT_REF
            val saved = savedRoute(id)
            val mounted = mutableStateOf(true)
            fixture.withOffscreenChat(saved) { holder, chats ->
                composeRule.setContent { if (mounted.value) holder.RestoreChatOnLaunch(chats, owner) }
                failure.release.countDown()
                composeRule.waitUntil(timeoutMillis = 5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    failure.completed()
                }
                val original = chats.items
                composeRule.runOnIdle { chats.items = original + chats.projectChatRow(fixture.target) }
                composeRule.runOnIdle {
                    assertNull(holder.selectedChat.value)
                    holder.persistConversationRoute(owner)
                    assertEquals(id, saved.get<String>("main_shell_selected_group_id"))
                    mounted.value = false
                }
                composeRule.runOnIdle {
                    chats.items = original
                    mounted.value = true
                }
                composeRule.waitUntil(timeoutMillis = 5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    holder.selectedChat.value?.id == id
                }
                assertEquals(2, reads.get())
            }
        }

    /** An equal seeded window need not recompose when the first real bind takes over the pending read. */
    @Test fun sameAccountBindDuringStartupRetriesWithoutAChangedWindow() =
        runBlocking {
            val reads = AtomicInteger()
            lateinit var rebind: () -> Unit
            val fixture = ReturnFixture(beforeChatListRow = { if (reads.incrementAndGet() == 1) rebind() })
            val target = fixture.target.groupIdHex
            fixture.withOffscreenChat(savedRoute(target)) { holder, chats ->
                val original = chats.items
                rebind = { chats.bindLifetime.advance() }
                composeRule.setContent { holder.RestoreChatOnLaunch(chats, ConversationTimelineTestIds.ACCOUNT_REF) }
                composeRule.waitUntil(timeoutMillis = 5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    holder.selectedChat.value?.id == target
                }
                assertEquals(original, chats.items)
                assertEquals(2, reads.get())
            }
        }

    /** A directory refresh updates the chip while the saved chat is still outside the loaded window. */
    @Test fun senderRenameDuringSavedLookupKeepsTheRoute() =
        runBlocking {
            val owner = ConversationTimelineTestIds.ACCOUNT_REF
            lateinit var search: MainShellGlobalSearchStateHolder
            var onInput: () -> Unit = {}
            composeRule.setContent {
                val state = rememberMainShellGlobalSearchState(owner, 1, onInput = { onInput() })
                SideEffect { search = state }
            }
            composeRule.runOnIdle {
                search.update { it.copy(isOpen = true, senderFilters = setOf(GlobalSearchSenderFilter("id", "Old"))) }
            }
            val revision = search.navigationRevision()
            val fixture =
                ReturnFixture(beforeChatListRow = {
                    search.update { GlobalSearchTransitions.reconcileLabels(it, emptyMap(), mapOf("id" to "New")) }
                })
            val target = fixture.target.groupIdHex
            fixture.withOffscreenChat(savedRoute(target)) { holder, chats ->
                onInput = holder.listInput::changed
                val id = checkNotNull(holder.restoreConversationIfReady(chats, owner))
                holder.resolveSavedUpgrade(chats, owner, id)
                assertEquals(setOf(GlobalSearchSenderFilter("id", "New")), search.scopedState().senderFilters)
                assertEquals(target, holder.selectedChat.value?.id)
                assertEquals(revision, search.navigationRevision())
            }
        }

    /** A two-pane search can return to a folder that was deleted while the conversation stayed open. */
    @Test fun retiredFolderClearsWithoutCancellingTheOriginRead() =
        runBlocking {
            val started = AtomicInteger()
            val release = CountDownLatch(1)
            val fixture =
                ReturnFixture(beforeChatListRow = {
                    started.incrementAndGet()
                    check(release.await(15, TimeUnit.SECONDS))
                })
            fixture.withOffscreenChat(SavedStateHandle()) { shell, chats ->
                lateinit var search: MainShellGlobalSearchStateHolder
                val folder = mutableStateOf<String?>(null)
                val restored = mutableListOf<String?>()
                val opened = mutableListOf<String>()
                composeRule.setContent {
                    val state = rememberMainShellGlobalSearchState(ConversationTimelineTestIds.ACCOUNT_REF, 1)
                    SideEffect { search = state }
                    rememberFolderChoice(emptyList(), folder.value, shell.listInput::changed) { folder.value = it }
                    shell.ReturnFromChatSearch(chats, state, { 1L }, {
                        restored += it
                        folder.value = it
                    }, { opened += it.id })
                }
                try {
                    composeRule.runOnIdle {
                        val origin = fixture.target.groupIdHex
                        assertTrue(search.beginConversationSearch(origin, search.scopedState(), "gone"))
                    }
                    composeRule.runOnIdle { search.update { it.copy(isOpen = false) } }
                    composeRule.waitUntil(timeoutMillis = 5_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        started.get() == 1 && restored.isNotEmpty() && folder.value == null
                    }
                    assertEquals(listOf("gone"), restored)
                    assertEquals(fixture.target.groupIdHex, shell.listInput.pendingReturn?.groupId)
                } finally {
                    release.countDown()
                }
                composeRule.waitUntil(timeoutMillis = 5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    opened.isNotEmpty()
                }
                assertEquals(listOf(fixture.target.groupIdHex), opened)
                assertNull(folder.value)
            }
        }

    /** Settings owns the next unlock even while the saved chat's exact lookup was outstanding. */
    @Test fun settingsRetiresTheUnresolvedSavedRouteAcrossRemount() =
        runBlocking {
            val fixture = ReturnFixture()
            val saved = savedRoute(fixture.target.groupIdHex)
            val owner = ConversationTimelineTestIds.ACCOUNT_REF
            fixture.withOffscreenChat(saved) { holder, chats ->
                holder.sectionState.bind(owner, fixture.appState.runtimeGeneration)
                assertEquals(fixture.target.groupIdHex, holder.restoreConversationIfReady(chats, owner))
                holder.dispatchShellNav(ShellNavEvent.OpenSettings(null))
                holder.persistConversationRoute(owner)
                assertNull(saved.get<String>("main_shell_selected_group_id"))
                composeRule.setContent { holder.RestoreChatOnLaunch(chats, owner) }
                composeRule.runOnIdle {
                    assertNull(holder.restoreConversationIfReady(chats, owner))
                    assertNull(holder.selectedChat.value)
                }
            }
        }

    /** Removing a row outside the retained window must invalidate an older exact projection too. */
    @Test fun offscreenRemovalDuringTheLookupWins() =
        runTest {
            lateinit var remove: () -> Unit
            val fixture = ReturnFixture(beforeChatListRow = { remove() })
            val id = fixture.target.groupIdHex
            fixture.withOffscreenChat(savedRoute(id)) { holder, chats ->
                val owner = ConversationTimelineTestIds.ACCOUNT_REF
                remove = { chats.removeChatRow(id, removal = MembershipRemoval.LocalDeletion) }
                val missing = checkNotNull(holder.restoreConversationIfReady(chats, owner))
                holder.resolveSavedUpgrade(chats, owner, missing)
                assertNull(holder.selectedChat.value)
            }
        }

    /** A projection can identify the successor for the first time after the separate upgrade lookup. */
    @Test fun deletionOfTheReturnedSuccessorAlsoWins() =
        runTest {
            val previous = "ff".repeat(16)
            val successor = ConversationTimelineTestIds.GROUP_ID
            lateinit var remove: () -> Unit
            var requested: String? = null
            val fixture =
                ReturnFixture(
                    distinctGroupsPerRow = true,
                    exactSuccessorId = successor,
                    beforeChatListRow = { id ->
                        requested = id
                        remove()
                    },
                )
            fixture.withOffscreenChat(savedRoute(previous)) { holder, chats ->
                val owner = ConversationTimelineTestIds.ACCOUNT_REF
                remove = { chats.removeChatRow(successor, removal = MembershipRemoval.LocalDeletion) }
                val missing = checkNotNull(holder.restoreConversationIfReady(chats, owner))
                holder.resolveSavedUpgrade(chats, owner, missing)
                assertEquals(previous, requested)
                assertTrue(chats.locallyDeletedGroupIdsSince(0).contains(successor))
                assertNull(holder.selectedChat.value)
            }
        }

    /** Filling the seeded list or evicting another chat must not consume the saved return. */
    @Test fun unrelatedChangesKeepTheRequestedChat() =
        runTest {
            for (removal in MembershipRemoval.entries) {
                val reads = AtomicInteger()
                lateinit var change: () -> Unit
                val fixture = ReturnFixture(beforeChatListRow = { if (reads.incrementAndGet() == 1) change() })
                val id = fixture.target.groupIdHex
                fixture.withOffscreenChat(savedRoute(id)) { holder, chats ->
                    val owner = ConversationTimelineTestIds.ACCOUNT_REF
                    change = { chats.noteMaterializedGroupMembershipChanged(removal, "other") }
                    val missing = checkNotNull(holder.restoreConversationIfReady(chats, owner))
                    holder.resolveSavedUpgrade(chats, owner, missing)
                    assertEquals(id, holder.selectedChat.value?.id)
                    assertEquals(if (removal == MembershipRemoval.Ambiguous) 2 else 1, reads.get())
                }
            }
        }

    /** Back remembers the folder even when the first read failed and App Lock recreated the entire list. */
    @Test fun failedOriginReadRetriesWithItsFolderAfterUnlock() =
        runBlocking {
            val reads = AtomicInteger()
            val fixture = failFirstRead(reads)
            fixture.withOffscreenChat(SavedStateHandle()) { shell, chats ->
                val mounted = mutableStateOf(true)
                var search: MainShellGlobalSearchStateHolder? = null
                var folder: String? = null
                val opened = mutableListOf<String>()
                composeRule.setContent {
                    if (mounted.value) {
                        val state = rememberMainShellGlobalSearchState(ConversationTimelineTestIds.ACCOUNT_REF, 1)
                        SideEffect { search = state }
                        shell.ReturnFromChatSearch(chats, state, { 1L }, { folder = it }, { opened += it.id })
                    }
                }
                composeRule.runOnIdle {
                    val state = checkNotNull(search)
                    assertTrue(state.beginConversationSearch(fixture.target.groupIdHex, state.scopedState(), "family"))
                }
                composeRule.runOnIdle { checkNotNull(search).update { it.copy(isOpen = false) } }
                failure.release.countDown()
                composeRule.waitUntil(timeoutMillis = 5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    failure.completed()
                }
                composeRule.runOnIdle {
                    assertEquals("family", folder)
                    assertTrue(opened.isEmpty())
                    mounted.value = false
                }
                composeRule.runOnIdle {
                    folder = null
                    mounted.value = true
                }
                composeRule.waitUntil(timeoutMillis = 5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    opened.isNotEmpty()
                }
                assertEquals("family", folder)
                assertEquals(listOf(fixture.target.groupIdHex), opened)
                assertEquals(2, reads.get())
            }
        }

    /** The playback lookup starts during the read. Even if it never opens a chat, the old return has ended. */
    @Test fun playbackTapRetiresTheInFlightSearchReturn() =
        runBlocking {
            val owner = ConversationTimelineTestIds.ACCOUNT_REF
            val source = TtsConversationDestination(owner, "source", 9L, TtsPassage("message", sentenceIndex = 0))
            var request: TtsDestinationNavigationRequest? = null
            lateinit var tap: () -> Unit
            val fixture = ReturnFixture(beforeChatListRow = { tap() })
            fixture.withOffscreenChat(SavedStateHandle()) { shell, chats ->
                var search: MainShellGlobalSearchStateHolder? = null
                composeRule.setContent {
                    val state = rememberMainShellGlobalSearchState(owner, 1)
                    SideEffect { search = state }
                }
                val state = composeRule.runOnIdle { checkNotNull(search) }
                val id = fixture.target.groupIdHex
                shell.listInput.pendingReturn = PendingSearchReturn(id, owner, 1, shell.shellNavigator.revision, "work")
                tap = { request = shell.listInput.openPlaybackSource(3L, source) }
                shell.reopenSearchOrigin(chats, id, state, { 1L }) { error("stale search opened") }
                assertEquals(TtsDestinationNavigationRequest(3L, owner, "source", 9L), request)
                assertNull(shell.listInput.pendingReturn)
            }
        }

    /** The picker and both Add Identity entries must retire a pending lookup before the next frame. */
    @Test fun accountSheetsRetireOffscreenReturns() =
        runBlocking {
            val owner = ConversationTimelineTestIds.ACCOUNT_REF
            lateinit var tap: () -> Unit
            val fixture = ReturnFixture(beforeChatListRow = { tap() })
            fixture.withOffscreenChat(SavedStateHandle()) { shell, chats ->
                lateinit var sheets: ChatListAccountSheets
                lateinit var search: MainShellGlobalSearchStateHolder
                composeRule.setContent {
                    val current = rememberChatListAccountSheets(1, shell.listInput::changed) {}
                    val state = rememberMainShellGlobalSearchState(owner, 1)
                    SideEffect {
                        sheets = current
                        search = state
                    }
                }
                composeRule.waitForIdle()
                val id = fixture.target.groupIdHex

                suspend fun checkTap(action: () -> Unit) {
                    shell.listInput.pendingReturn =
                        PendingSearchReturn(id, owner, 1, shell.shellNavigator.revision, null)
                    tap = action
                    shell.reopenSearchOrigin(chats, id, search, { 1L }) { error("chat opened behind account sheet") }
                    assertNull(shell.listInput.pendingReturn)
                    assertTrue(sheets.isOpen)
                }

                checkTap { sheets.openSelector(fixture.appState) }
                checkTap { sheets.openAddIdentity() }
                assertTrue(sheets.addIdentityOpen && !sheets.addIdentitySignsIn && !sheets.selectorOpen)
                sheets.addIdentityOpen = false
                checkTap { sheets.welcomeActions { error("unexpected route") }(WelcomeAction.SignIn) }
                assertTrue(sheets.addIdentityOpen && sheets.addIdentitySignsIn)
            }
        }

    /** Release the origin lookup before the accepted profile tap can dispatch its preload on Main. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun acceptedProfileTapRetiresTheReturnBeforePreload() =
        runBlocking {
            val owner = ConversationTimelineTestIds.ACCOUNT_REF
            lateinit var tap: () -> Unit
            val fixture =
                ReturnFixture(
                    additionalAccounts = listOf(UiOtherFixtures.account("next", "83".repeat(32))),
                    beforeChatListRow = { tap() },
                )
            fixture.withOffscreenChat(SavedStateHandle()) { shell, chats ->
                var search: MainShellGlobalSearchStateHolder? = null
                lateinit var picker: ProfileSwitcherSelection
                composeRule.setContent {
                    val state = rememberMainShellGlobalSearchState(owner, 1)
                    val sheets = rememberChatListAccountSheets(1, shell.listInput::changed) {}
                    SideEffect {
                        search = state
                        picker = ProfileSwitcherSelection(sheets.onNavigation)
                    }
                }
                val state = composeRule.runOnIdle { checkNotNull(search) }
                val id = fixture.target.groupIdHex
                shell.listInput.pendingReturn = PendingSearchReturn(id, owner, 1, shell.shellNavigator.revision, "work")
                val main = StandardTestDispatcher()
                Dispatchers.setMain(main)
                try {
                    tap = { picker.select(fixture.appState, "next") { error("preload ran early") } }
                    shell.reopenSearchOrigin(chats, id, state, { 1L }) { error("opened during profile switch") }
                    assertEquals("next", picker.pendingLabel)
                    assertEquals(owner, fixture.appState.activeAccountRef)
                    assertNull(shell.listInput.pendingReturn)
                } finally {
                    picker.close()
                    main.scheduler.runCurrent()
                    Dispatchers.resetMain()
                }
            }
        }

    /** The old account is still active throughout preload. A late success cannot claim that interval. */
    @Test fun acceptedSwitchRetiresPendingReturnBeforeActivation() =
        runBlocking {
            val owner = ConversationTimelineTestIds.ACCOUNT_REF
            lateinit var startSwitch: () -> Unit
            val fixture = ReturnFixture(beforeChatListRow = { startSwitch() })
            fixture.withOffscreenChat(SavedStateHandle()) { shell, chats ->
                var search: MainShellGlobalSearchStateHolder? = null
                composeRule.setContent {
                    val state = rememberMainShellGlobalSearchState(owner, 1)
                    SideEffect { search = state }
                }
                val state = composeRule.runOnIdle { checkNotNull(search) }
                val id = fixture.target.groupIdHex
                shell.listInput.pendingReturn = PendingSearchReturn(id, owner, 1, shell.shellNavigator.revision, "work")
                startSwitch = { shell.claimAccountTransition(1L, owner, "next") }
                shell.reopenSearchOrigin(chats, id, state, { 1L }) { error("opened during preload") }
                assertEquals(owner, fixture.appState.activeAccountRef)
                assertNull(shell.listInput.pendingReturn)
            }
        }
}
