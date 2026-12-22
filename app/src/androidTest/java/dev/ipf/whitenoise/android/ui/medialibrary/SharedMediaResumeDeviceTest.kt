package dev.ipf.whitenoise.android.ui.medialibrary

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.AttachmentHistoryChangeFfi
import dev.ipf.marmotkit.AttachmentHistoryCursor
import dev.ipf.marmotkit.AttachmentHistoryVersion
import dev.ipf.marmotkit.AttachmentPageFfi
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.AttachmentRoleFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.whitenoise.android.ResponsivenessDeviceAcceptance
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds.ACCOUNT_ID
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds.GROUP_ID
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy
import java.util.UUID

/** Real activity stop and resume with the production media pager, tile projection, grid and paging controls. */
@ResponsivenessDeviceAcceptance
@RunWith(AndroidJUnit4::class)
class SharedMediaResumeDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    /** New arrivals while stopped do not evict the previous tail or move the visible tile. */
    @Test
    @Suppress("LongMethod") // One activity retains the grid and the paging extent for the entire regression.
    fun keepsTheDeepMediaGridAnchorAfterActivityResume() {
        val context = compose.activity.applicationContext
        MarmotAndroid.initialize(context)
        val fixture = ResumeHistory("media-resume-${UUID.randomUUID()}")
        val app = compose.runOnIdle { fixture.appState(context) }
        val controller =
            compose.runOnIdle {
                ConversationController(app, conversationTimelineTestGroup(), startOnConstruction = false)
            }
        var mounted by mutableStateOf(true)
        var visiblePager by mutableStateOf<GroupAttachmentPager?>(null)
        lateinit var grid: LazyGridState
        try {
            compose.setContent {
                WhiteNoiseTheme {
                    if (mounted) {
                        val pager = rememberGroupAttachmentPager(controller, app)
                        val state = pager?.state ?: GroupAttachmentState()
                        val projection by key(pager) { rememberGroupAttachmentTiles(state, ACCOUNT_ID) }
                        val tiles = projection.tiles
                        val scope = rememberCoroutineScope()
                        val gridState = rememberLazyGridState()
                        SideEffect {
                            visiblePager = pager
                            grid = gridState
                        }
                        Column {
                            Box(Modifier.weight(1f)) {
                                if (!tiles.isLoading) {
                                    MediaTileGrid(tiles.visualSections, gridState, "No media") { Text(it.messageIdHex) }
                                }
                            }
                            AttachmentLibraryFooter(state) { scope.launch { pager?.loadMore() } }
                        }
                    }
                }
            }
            compose.waitUntil(WAIT_MS) { visiblePager?.state?.entries?.size == 100 }
            for (count in listOf(200, 300)) {
                compose.onNodeWithTag("shared.history.more").assertIsDisplayed().performTouchInput { click() }
                compose.waitUntil(WAIT_MS) { visiblePager?.state?.entries?.size == count }
            }
            compose.waitUntil(WAIT_MS) { grid.layoutInfo.totalItemsCount >= 300 }
            compose.onNodeWithTag("shared.media.grid").performScrollToIndex(246)
            val (anchorKey, anchorTop) =
                compose.runOnIdle {
                    assertTrue("Anchor must be close to the prior tail", grid.firstVisibleItemIndex > 220)
                    val tile = grid.layoutInfo.visibleItemsInfo.first { it.index == grid.firstVisibleItemIndex }
                    tile.key to tile.offset.y
                }
            val label = anchorKey.toString().substringBefore('#')
            compose.onNodeWithText(label).assertIsDisplayed()
            val originalPager = compose.runOnIdle { checkNotNull(visiblePager) }
            val previouslyLoaded = originalPager.state.entries

            val scenario = compose.activityRule.scenario
            scenario.moveToState(Lifecycle.State.CREATED)
            assertTrue("Stop releases the old page state", originalPager.state.entries.isEmpty())
            fixture.addRowsWhileStopped()
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(WAIT_MS) { fixture.fourthPageStarted.isCompleted }
            compose.onNodeWithTag("shared.media.grid").assertDoesNotExist()
            fixture.releaseFourthPage.complete(Unit)

            compose.waitUntil(WAIT_MS) { visiblePager?.state?.entries?.size == 400 }
            compose.waitUntil(WAIT_MS) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(label).assertIsDisplayed()
            compose.runOnIdle {
                assertNotSame(originalPager, visiblePager)
                assertTrue(checkNotNull(visiblePager).state.entries.containsAll(previouslyLoaded))
                val restored = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.key == anchorKey }
                assertEquals(anchorTop, restored?.offset?.y)
            }
        } finally {
            fixture.releaseFourthPage.complete(Unit)
            compose.runOnIdle {
                mounted = false
                controller.onCleared()
            }
            compose.waitForIdle()
            context.deleteSharedPreferences(fixture.account)
        }
    }
}

private const val WAIT_MS = 8_000L

/** Supplies local rows at the native adapter boundary while all rendering and lifecycle code remains real. */
private class ResumeHistory(
    val account: String,
) {
    private var rows = (400 downTo 1).map(::mediaRow)
    private var holdFourthPage = false
    val fourthPageStarted = CompletableDeferred<Unit>()
    val releaseFourthPage = CompletableDeferred<Unit>()

    /** Adds enough rows to push the previous visible tile beyond a count-only restore. */
    fun addRowsWhileStopped() {
        rows = (480 downTo 401).map(::mediaRow) + rows
        holdFourthPage = true
    }

    /** Keeps account settings, drafts and history separate from the installed app's accounts. */
    fun appState(context: Context) =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts = listOf(AccountSummaryFfi(account, ACCOUNT_ID, true, false, false, true, false)),
            activeAccountRef = account,
            profileReader = { null },
            profileRefreshRequest = {},
            preferences = context.getSharedPreferences(account, Context.MODE_PRIVATE),
            schedulePushWakeRecovery = { false },
            marmotRuntimeFactory = { error("Media resume fixture must stay offline") },
            initialMarmotRuntime = AppMarmotRuntime(account, runtime()),
        )

    /** Implements only the history reads used by the production screen owner. */
    private fun runtime(): MarmotInterface {
        val unused =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, _ ->
                error("Unexpected media resume fixture call ${method.name}")
            } as MarmotInterface
        return object : MarmotInterface by unused {
            /** Allows the test to pause revalidation at the final page. */
            override suspend fun attachmentHistoryPage(
                account: String,
                groupIdHex: String,
                limit: UInt,
                cursor: AttachmentHistoryCursor?,
            ): AttachmentPageReadFfi {
                check(account == this@ResumeHistory.account && groupIdHex == GROUP_ID && limit == 100u)
                val start = (cursor as Cursor?)?.start ?: 0
                if (start == 300 && holdFourthPage) {
                    fourthPageStarted.complete(Unit)
                    releaseFourthPage.await()
                }
                val end = (start + limit.toInt()).coerceAtMost(rows.size)
                val next = if (end < rows.size) Cursor(end) else null
                val page = AttachmentPageFfi(rows.subList(start, end), Version(), next, next != null)
                return AttachmentPageReadFfi.Page(page)
            }

            /** Each mounted session sees a stable native history version. */
            override suspend fun attachmentHistoryVersion(
                account: String,
                groupIdHex: String,
            ): AttachmentHistoryVersion = Version()
        }
    }

    private class Cursor(
        val start: Int,
    ) : AttachmentHistoryCursor(NoPointer)

    private class Version : AttachmentHistoryVersion(NoPointer) {
        /** The pager compares two synthetic markers without passing them through native code. */
        override fun changeSince(previous: AttachmentHistoryVersion): AttachmentHistoryChangeFfi {
            check(previous is Version)
            return AttachmentHistoryChangeFfi.UNCHANGED
        }
    }
}

/** Stable synthetic slot identities rendered by the test without loading any attachment bytes. */
private fun mediaRow(index: Int) =
    AttachmentEntryFfi(
        "photo-$index",
        "source-$index",
        ACCOUNT_ID,
        1_700_000_000u,
        1_700_000_000u,
        1u,
        AttachmentCategoryFfi.IMAGE,
        AttachmentRoleFfi.SHARED,
        MediaAttachmentOutcomeFfi.Accepted(
            0u,
            MediaAttachmentReferenceFfi(
                emptyList(),
                "11".repeat(32),
                "22".repeat(32),
                "33".repeat(12),
                "photo-$index.png",
                "image/png",
                EncryptedMediaVersionFfi.V2,
                1u,
                null,
                null,
                null,
            ),
        ),
    )
