package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatListRowActionsFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.SelectedChatPreviewFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.ResponsivenessDeviceAcceptance
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/** Mounts the real search route without reading or mutating the device's signed-in accounts. */
@PullRequestDeviceSmoke
@ResponsivenessDeviceAcceptance
@RunWith(AndroidJUnit4::class)
class SearchSourceNavigationAndroidTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** One tap on an older result opens its exact message after a held chat lookup. */
    @Test
    fun firstTapOpensAnOffWindowSourceWhenItsChatArrives() {
        val context = rule.activity.applicationContext
        val preferencesName = "source-navigation-${System.nanoTime()}"
        val reply = CompletableDeferred<Unit>()
        val requests = AtomicInteger()
        val row = sourceRow()
        val message = timelineRecord(MESSAGE, 2uL, "Quarterly report").copy(groupIdHex = row.row.groupIdHex)
        val opens = mutableListOf<Pair<String, String?>>()
        val opened = CompletableDeferred<Unit>()
        val state = fixtureState(context, preferencesName)
        state.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("The test provides the retained rows") },
                openChats = { _, _ -> error("The test provides the retained rows") },
                presentedChatList = { _, _ -> emptyList() },
                presentedRowByGroup = { account, group ->
                    check(account == ACCOUNT && group == row.row.groupIdHex)
                    requests.incrementAndGet()
                    reply.await()
                    row
                },
            )
        try {
            rule.setContent {
                MountedSourceSearch(
                    state = state,
                    message = message,
                    onOpen = { group, target ->
                        opens += group to target
                        opened.complete(Unit)
                    },
                    onDispose = {
                        state.profileScope.cancel()
                        state.mutationsScope.cancel()
                        context.deleteSharedPreferences(preferencesName)
                    },
                )
            }
            rule.waitUntil(5_000) { requests.get() >= 1 }
            rule.onNodeWithTag("global.search.result.${row.row.groupIdHex}:$MESSAGE").assertIsDisplayed().performClick()
            rule.waitUntil(5_000) { requests.get() >= 2 }
            rule.runOnIdle {
                assertTrue(opens.isEmpty())
                assertNull(state.transientNotice)
            }
            reply.complete(Unit)
            rule.waitUntil(5_000) { opened.isCompleted }
            rule.runOnIdle {
                assertEquals(listOf(row.row.groupIdHex to MESSAGE), opens)
                assertNull(state.transientNotice)
            }
        } finally {
            reply.complete(Unit)
        }
    }
}

private const val ACCOUNT = "source-navigation-device-test"
private val MESSAGE = ConversationTimelineTestIds.MESSAGE_B
private val RETAINED = "ac".repeat(32)

/** Uses private preferences and an in-memory draft store. */
private fun fixtureState(
    context: Context,
    preferencesName: String,
): WhiteNoiseAppState {
    val accountId = "a0".repeat(32)
    val drafts =
        object : DraftPersistence {
            override fun read(): Map<String, String> = emptyMap()

            override fun write(
                key: String,
                value: String?,
            ) = Unit
        }
    return WhiteNoiseAppState(
        context = context,
        draftStore = DraftStore(drafts),
        accountIdHexResolver = { accountId },
        accounts = listOf(AccountSummaryFfi(ACCOUNT, accountId, true, false, false, true, false)),
        activeAccountRef = ACCOUNT,
        preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE),
    )
}

/** Supplies a retained chat and an injected search reader to the production Chats screen. */
@Composable
private fun MountedSourceSearch(
    state: WhiteNoiseAppState,
    message: TimelineMessageRecordFfi,
    onOpen: (String, String?) -> Unit,
    onDispose: () -> Unit,
) {
    val controller =
        remember(state) {
            ChatsController(state, ACCOUNT) { _, _ -> emptyList() }.apply {
                applyChatListRow(notificationChatListRow().copy(groupIdHex = RETAINED, title = "Newer chat"))
                recompute(false)
            }
        }
    DisposableEffect(controller) {
        onDispose {
            controller.onCleared()
            onDispose()
        }
    }
    val viewport = rememberGlobalSearchViewport()
    remember(viewport) {
        viewport.messageResults.obtain(ACCOUNT to state.runtimeGeneration) { scope ->
            GlobalSearchResultsController(
                reader = { query -> if (query.search == null) timelinePage() else timelinePage(message) },
                scope = scope,
            )
        }
    }
    WhiteNoiseTheme {
        ChatsScreen(
            appState = state,
            controller = controller,
            onOpenSettings = {},
            onOpenGroup = { item, target, _, _ -> onOpen(item.group.groupIdHex, target) },
            globalSearchState = GlobalSearchState(isOpen = true, query = "report"),
            searchViewport = viewport,
        )
    }
}

/** Produces the native row that the separately held lookup will return. */
private fun sourceRow(): PresentedChatRowFfi {
    val row = notificationChatListRow()
    val fallback = PresentationSourceFfi.GROUP_FALLBACK
    return PresentedChatRowFfi(
        row = row,
        draftVersion = null,
        preview = SelectedChatPreviewFfi.Empty,
        avatarAsset = null,
        presentation =
            ConversationPresentationFfi(
                title = PresentationTextFfi.Literal(row.title),
                avatar = SelectedAvatarFfi.Placeholder(row.groupIdHex, fallback),
                titleSource = fallback,
                avatarSource = fallback,
                peerId = null,
                resolution = PresentationResolutionFfi.FALLBACK,
            ),
        actions =
            ChatListRowActionsFfi(
                canMarkRead = false,
                canMarkUnread = false,
                canPin = false,
                canUnpin = false,
                canMute = false,
                canUnmute = false,
                canArchive = false,
                canRestore = false,
                canStartLeave = false,
                canDeleteLocal = false,
            ),
    )
}
