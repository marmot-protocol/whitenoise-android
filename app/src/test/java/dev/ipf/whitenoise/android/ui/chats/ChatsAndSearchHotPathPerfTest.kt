package dev.ipf.whitenoise.android.ui.chats

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import dev.ipf.whitenoise.android.core.referencesDisplayTitle
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.FolderMode
import dev.ipf.whitenoise.android.state.SmartFolderCodec
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import dev.ipf.whitenoise.android.ui.composableRuns
import dev.ipf.whitenoise.android.ui.conversation.conversationSearchPreset
import dev.ipf.whitenoise.android.ui.conversation.needsConversationSearchFilterOptions
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Behavioral regression tests for #5804: preset-only in-chat search skips option projections, title-only departed
 * folder detection skips non-title rules, empty search-chat lookups short-circuit, and unread snapshots survive
 * folder switches and search round trips without redundant account-wide FFI reads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class ChatsAndSearchHotPathPerfTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val scope = TestScope()
    private val mounted = mutableStateOf(true)
    private var fixture: OffWindowActionFixture? = null

    /** Unmounts the test screen and clears the chat-list controller and native scope. */
    @After
    fun tearDown() {
        rule.runOnIdle { mounted.value = false }
        rule.runOnIdle { fixture?.controller?.onCleared() }
        scope.cancel()
    }

    /** Preset-only in-chat search skips all-chat options until a Chat/Sender picker or extra filter activates. */
    @Test
    fun inChatSearchPresetSkipsOptionsUntilPickerOrExtraFilter() {
        val chatId = "aa".repeat(16)
        val preset = conversationSearchPreset("acct-1", 1, chatId, "General")
        assertFalse(needsConversationSearchFilterOptions(preset, chatId))
        assertTrue(
            needsConversationSearchFilterOptions(
                preset.copy(openFilterCategory = GlobalSearchFilterCategory.Chat),
                chatId,
            ),
        )
        assertTrue(
            needsConversationSearchFilterOptions(
                preset.copy(openFilterCategory = GlobalSearchFilterCategory.Sender),
                chatId,
            ),
        )
        assertTrue(
            needsConversationSearchFilterOptions(
                preset.copy(senderFilters = setOf(GlobalSearchSenderFilter("bb".repeat(32), "Alice"))),
                chatId,
            ),
        )
        assertTrue(
            needsConversationSearchFilterOptions(
                preset.copy(
                    chatFilters = preset.chatFilters + GlobalSearchChatFilter("cc".repeat(16), "Other"),
                ),
                chatId,
            ),
        )
    }

    /** Only keyword rules and smart-filter TITLE conditions require display titles for departed folders. */
    @Test
    fun referencesDisplayTitleDistinguishesTitleAndNonTitleRules() {
        val nullRule: ChatFolderRule? = null
        assertFalse(nullRule.referencesDisplayTitle())
        assertFalse(ChatFolderRule(unreadOnly = true, groupsOnly = true).referencesDisplayTitle())
        assertFalse(ChatFolderRule(includeMemberPubkeys = setOf("ab".repeat(32))).referencesDisplayTitle())
        assertTrue(ChatFolderRule(keyword = "design").referencesDisplayTitle())

        val nonTitleSmart =
            SmartFolderCodec.encode(
                SmartFolderFilter.Group(
                    all = true,
                    children = listOf(SmartFolderFilter.Condition(FolderField.UNREAD, FolderMode.PRESENT)),
                ),
            )
        assertFalse(ChatFolderRule(smartFilter = nonTitleSmart).referencesDisplayTitle())

        val titleSmart =
            SmartFolderCodec.encode(
                SmartFolderFilter.Group(
                    all = true,
                    children =
                        listOf(
                            SmartFolderFilter.Condition(FolderField.UNREAD, FolderMode.PRESENT),
                            SmartFolderFilter.Condition(FolderField.TITLE, FolderMode.CONTAINS, setOf("ops")),
                        ),
                ),
            )
        assertTrue(ChatFolderRule(smartFilter = titleSmart).referencesDisplayTitle())
    }

    /** Empty search chat IDs return emptyList without scanning window rows; non-empty IDs scope to requested chats. */
    @Test
    fun rememberSearchChatsShortCircuitsEmptyAndScopesRequestedIds() {
        val model = OffWindowActionFixture(scope).also { fixture = it }
        val groupIds = mutableStateOf<Set<String>>(emptySet())
        var observed = emptyList<dev.ipf.whitenoise.android.state.ChatListItem>()

        rule.setContent {
            if (mounted.value) {
                observed = rememberSearchChats(model.controller, groupIds.value)
            }
        }
        rule.waitForIdle()
        assertTrue("window fixture must hold at least one chat", model.controller.items.isNotEmpty())
        assertTrue("empty groupIds must return emptyList", observed.isEmpty())

        val firstChat = model.controller.items.first()
        val wantedId = firstChat.group.groupIdHex
        rule.runOnIdle { groupIds.value = setOf(wantedId) }
        rule.waitForIdle()
        assertEquals(listOf(wantedId), observed.map { it.group.groupIdHex })
    }

    /** The first populated Chats frame skips Search options, complete scope, and message results until Search opens. */
    @Test
    fun firstChatsFrameSkipsClosedSearchPresentation() {
        val model = OffWindowActionFixture(scope).also { fixture = it }
        model.controller.applyChatListRow(model.row.get())
        val search = mutableStateOf(GlobalSearchState())
        val searchComposables =
            setOf(
                "rememberChatListSearchFilterOptions",
                "rememberGlobalSearchCompleteScope",
                "globalSearchMessagePresentation",
            )
        val closedRuns =
            composableRuns {
                rule.setContent {
                    if (mounted.value) {
                        WhiteNoiseTheme {
                            ChatsScreen(
                                model.state,
                                model.controller,
                                {},
                                { _, _, _, _ -> },
                                globalSearchState = search.value,
                                onGlobalSearchStateChange = { search.value = it(search.value) },
                            )
                        }
                    }
                }
                rule.onNodeWithTag("chat.row.$ACTION_SURVIVOR").assertIsDisplayed()
                rule.onNodeWithTag("chat.row.$ACTION_TARGET").assertIsDisplayed()
            }
        searchComposables.forEach { name ->
            val runs = closedRuns.count { it == name }
            assertEquals("Closed Search must skip $name on the first populated frame", 0, runs)
        }
        val openedRuns =
            composableRuns {
                rule.runOnIdle { search.value = GlobalSearchTransitions.openSearch(search.value) }
                rule.waitForIdle()
            }
        searchComposables.forEach { name ->
            assertTrue("Opening Search must run $name", openedRuns.count { it == name } > 0)
        }
    }

    /** Switching folders and closing search reuse the prepared account-wide unread snapshot without extra FFI reads. */
    @Test
    fun unreadSnapshotSurvivesFolderSwitchesAndSearchRoundTrip() {
        val rosterReads = AtomicInteger(0)
        val model =
            OffWindowActionFixture(
                scope,
                memberLoader = { _, _ ->
                    rosterReads.incrementAndGet()
                    emptyList()
                },
            ).also { fixture = it }
        val prefs = model.state.chatFolderPreferences
        val groupsFolder = requireNotNull(prefs.createFolder(ACTION_ACCOUNT, "Groups")).id
        prefs.setFolderRule(ACTION_ACCOUNT, groupsFolder, ChatFolderRule(groupsOnly = true))
        val participantFolder = requireNotNull(prefs.createFolder(ACTION_ACCOUNT, "With Alice")).id
        prefs.setFolderRule(
            ACTION_ACCOUNT,
            participantFolder,
            ChatFolderRule(includeMemberPubkeys = setOf("ab".repeat(32))),
        )

        val selectedFolderId = mutableStateOf<String?>(null)
        val searchState = mutableStateOf(GlobalSearchState())

        rule.setContent {
            if (mounted.value) {
                WhiteNoiseTheme {
                    ChatsScreen(
                        model.state,
                        model.controller,
                        {},
                        { _, _, _, _ -> },
                        selectedFolderId = selectedFolderId.value,
                        globalSearchState = searchState.value,
                        onGlobalSearchStateChange = { update -> searchState.value = update(searchState.value) },
                    )
                }
            }
        }
        awaitUntil { model.snapshotReads >= 1 }
        assertEquals(1, model.snapshotReads)

        // Switching to a non-participant folder and back must reuse the prepared snapshot.
        rule.runOnIdle { selectedFolderId.value = groupsFolder }
        settle()
        rule.runOnIdle { selectedFolderId.value = null }
        settle()
        assertEquals("non-participant folder switches must not re-read account-wide list", 1, model.snapshotReads)

        // Opening and closing search must reuse the prepared snapshot.
        rule.runOnIdle { searchState.value = searchState.value.copy(isOpen = true) }
        settle()
        rule.runOnIdle { searchState.value = searchState.value.copy(isOpen = false) }
        settle()
        assertEquals("closing search must not re-read account-wide list", 1, model.snapshotReads)

        // Switching into a participant folder reuses the snapshot and only resolves missing rosters.
        rule.runOnIdle { selectedFolderId.value = participantFolder }
        awaitUntil { rosterReads.get() >= 1 }
        assertEquals("participant folder switch must reuse existing account-wide snapshot", 1, model.snapshotReads)
    }

    /** Switching away from an unresolved participant folder and back re-checks rosters instead of marking it ready. */
    @Test
    fun returningToUnresolvedParticipantFolderReChecksRosters() {
        val rosterAttempts = AtomicInteger(0)
        val model =
            OffWindowActionFixture(
                scope,
                memberLoader = { _, _ ->
                    rosterAttempts.incrementAndGet()
                    error("temporary roster failure")
                },
            ).also { fixture = it }
        val prefs = model.state.chatFolderPreferences
        val participantFolder = requireNotNull(prefs.createFolder(ACTION_ACCOUNT, "Participants")).id
        prefs.setFolderRule(
            ACTION_ACCOUNT,
            participantFolder,
            ChatFolderRule(includeMemberPubkeys = setOf("ab".repeat(32))),
        )
        val groupsFolder = requireNotNull(prefs.createFolder(ACTION_ACCOUNT, "Groups")).id
        prefs.setFolderRule(ACTION_ACCOUNT, groupsFolder, ChatFolderRule(groupsOnly = true))

        val selectedFolderId = mutableStateOf<String?>(participantFolder)
        rule.setContent {
            if (mounted.value) {
                WhiteNoiseTheme {
                    ChatsScreen(
                        model.state,
                        model.controller,
                        {},
                        { _, _, _, _ -> },
                        selectedFolderId = selectedFolderId.value,
                    )
                }
            }
        }
        awaitUntil { model.snapshotReads >= 1 && rosterAttempts.get() >= 1 }
        val attemptsBeforeLeave = rosterAttempts.get()

        rule.runOnIdle { selectedFolderId.value = groupsFolder }
        settle()
        rule.runOnIdle { selectedFolderId.value = participantFolder }
        awaitUntil { rosterAttempts.get() > attemptsBeforeLeave }
        assertEquals("returning to unresolved participant folder must reuse snapshot", 1, model.snapshotReads)
    }

    /** Drives the test scheduler and main looper until [ready] holds, then settles Compose. */
    private fun awaitUntil(ready: () -> Boolean) {
        rule.waitUntil(CHATS_PROGRESS_WAIT_MILLIS) {
            scope.testScheduler.runCurrent()
            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
            ready()
        }
        settle()
    }

    /** Advances the test scheduler, main looper, and Compose idle loop several ticks. */
    private fun settle() {
        repeat(3) {
            scope.testScheduler.runCurrent()
            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
            rule.waitForIdle()
        }
    }
}
