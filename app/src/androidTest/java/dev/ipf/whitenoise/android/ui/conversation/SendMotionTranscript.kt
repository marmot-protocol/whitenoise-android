package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList

/** A read window of own messages, with the same stable identifiers for both entry positions. */
internal class SendMotionTranscript(
    draft: String = "",
    private val history: Boolean = false,
    private val reactionRuntime: AppMarmotRuntime? = null,
) : ConversationScrollEvidenceSink {
    private val group = conversationTimelineTestGroup()
    private val members = conversationTimelineMemberSnapshot()
    private val rows =
        (1..60).map { index ->
            val text = "Trail marker $index by the stone bridge"
            timelineRecord(index.toString(16).padStart(64, '0'), index.toULong(), text).copy(
                direction = "sent",
                sender = ConversationTimelineTestIds.ACCOUNT_ID,
                contentTokens = paragraph(text),
            )
        }
    val reactionTarget = rows[rows.lastIndex - 1].messageIdHex
    private val anchor = rows[10].messageIdHex
    private val page = timelinePage(*rows.toTypedArray())
    private val stream = ScriptedConversationTimelineSubscription(page)
    private val live = ScriptedConversationLiveSubscriptions(listOf(stream), group)
    private val state =
        conversationTimelineTestAppState(live.subscriptions, marmotRuntime = reactionRuntime).also {
            if (draft.isNotEmpty()) {
                it.draftStore.set(ConversationTimelineTestIds.ACCOUNT_REF, group.groupIdHex, TextFieldValue(draft))
            }
        }
    private val projection =
        notificationChatListRow().copy(
            lastMessage = null,
            unreadCount = 0uL,
            hasUnread = false,
            firstUnreadMessageIdHex = null,
            lastReadMessageIdHex = rows.last().messageIdHex,
            lastReadTimelineAt = rows.last().timelineAt,
        )
    private val chat = ChatListItem(group, null, null, 1, members, projection = projection)
    private val viewport = MutableStateFlow<ConversationViewportEvidence?>(null)
    val writes = CopyOnWriteArrayList<ConversationScrollWriteEvidence>()
    val published = CopyOnWriteArrayList<String>()
    val surface = ConversationSurfaceState()
    var paintedFlight = false
        private set
    val controller =
        ConversationController(
            state,
            group,
            initialMemberSnapshot = members,
            initialChatListRow = projection,
            groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
            startOnConstruction = reactionRuntime == null,
            markdownParser = { paragraph(it) },
            clockMillis = { 1_672_531_260_000L },
            textPublisher = { _, _, _, text ->
                published.add(text)
                SendSummaryFfi(
                    published = 0u,
                    messageIds = listOf("c3".repeat(32)),
                    acceptDisposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
                    maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                )
            },
        )

    /** Isolated rows need the authoritative page but no native subscriptions. */
    fun seedReactionRows() {
        if (reactionRuntime == null) return
        state.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(0uL, emptyList()),
            accountRef = ConversationTimelineTestIds.ACCOUNT_REF,
        )
        runBlocking { controller.applyTimelinePage(page = page, replaceWindow = true, updatePagination = true) }
        controller.markAuthoritativeTimelinePublishedForTest()
    }

    /** Observe actual flight paint and layout while leaving both clocks under platform control. */
    @Composable
    fun Chat() {
        val restored = if (history) ConversationScrollSnapshot(49, 0, "msg:$anchor", anchor) else null
        CompositionLocalProvider(
            LocalConversationScrollEvidenceSink provides this,
            LocalComposerSendGeometryObserver provides {
                if (it.progress > 0f && it.progress < 1f) paintedFlight = true
            },
        ) {
            ConversationScreen(
                state,
                chat,
                controller,
                onBack = {},
                surfaceState = surface,
                restoredScrollSnapshot = restored,
            )
        }
    }

    /** Track measured visible rows independently of requested scroll targets. */
    override fun onViewport(snapshot: ConversationViewportEvidence) {
        viewport.value = snapshot
    }

    /** Keep scroll requests so a glide across history cannot pass for a snap. */
    override fun onWrite(write: ConversationScrollWriteEvidence) {
        writes.add(write)
    }

    /** Wait until the route has laid out its intended opening position. */
    fun awaitEntry() =
        awaitViewport {
            if (history) {
                it.mode is ConversationScrollMode.ReadingHistory &&
                    it.canScrollBackward &&
                    it.visibleItems.any { row -> row.key == "msg:$anchor" }
            } else {
                it.atTail("msg:${rows.last().messageIdHex}")
            }
        }

    /** Require the accepted row itself in the measured viewport. */
    fun awaitSent(text: String) {
        val key =
            runBlocking {
                withTimeout(5_000L) {
                    snapshotFlow { controller.timeline.singleOrNull { it.record.plaintext == text }?.presentationId }
                        .filterNotNull()
                        .first()
                }
            }
        awaitViewport { it.atTail(key) }
    }

    /** Confirm acceptance cleared the synthetic account's draft. */
    fun draftText() = state.draftStore.get(ConversationTimelineTestIds.ACCOUNT_REF, group.groupIdHex)

    /** Compare selection with the exact visible set before a held pointer started scrolling. */
    fun visibleKeys() = checkNotNull(viewport.value).visibleItems.map { it.key }.toSet()

    /** Wait for a measured layout without advancing Compose time. */
    private fun awaitViewport(ready: (ConversationViewportEvidence) -> Boolean) {
        runBlocking { withTimeout(5_000L) { viewport.filterNotNull().first { ready(it) } } }
    }
}

/** Check both the logical pin and the physical edge. */
private fun ConversationViewportEvidence.atTail(id: String) =
    mode == ConversationScrollMode.FollowingTail && !canScrollBackward && visibleItems.any { it.key == id }

/** Model the plain paragraph and soft breaks returned by the native renderer for this synthetic text. */
private fun paragraph(text: String) =
    MarkdownDocumentFfi(
        truncated = false,
        blocks =
            listOf(
                MarkdownBlockFfi.Paragraph(
                    text.split('\n').flatMapIndexed { index, line ->
                        buildList {
                            if (index > 0) add(MarkdownInlineFfi.SoftBreak)
                            add(MarkdownInlineFfi.Text(line))
                        }
                    },
                ),
            ),
        blankLinesBefore = byteArrayOf(),
    )
