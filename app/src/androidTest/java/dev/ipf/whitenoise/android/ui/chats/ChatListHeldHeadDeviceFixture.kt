package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListAnchorOutcomeFfi
import dev.ipf.marmotkit.ChatListPageDirectionFfi
import dev.ipf.marmotkit.ChatListRowActionsFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatListWindowSnapshotFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.SelectedChatPreviewFfi
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatListWindowHandle
import dev.ipf.whitenoise.android.state.ChatsSubscriptionHandle
import dev.ipf.whitenoise.android.state.emptyGroupRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation

/** Publishes a projected Chats window one row short of the head, with a controllable Top response. */
internal class ChatListHeldHeadDeviceFixture(
    rows: List<ChatListRowFfi>,
) {
    val requested = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val subscriptions =
        ChatListLiveSubscriptions(
            openChatListWindow = { _, view ->
                HeldHeadWindow(view, if (view == ChatListViewFfi.CHATS) rows else emptyList(), requested, release)
            },
            openChats = { _, _ ->
                object : ChatsSubscriptionHandle {
                    /** Supplies matching local group records for the projected rows. */
                    override fun snapshot(): List<AppGroupRecordFfi> = rows.map(::emptyGroupRecord)

                    /** Holds the stream until the device fixture unmounts. */
                    override suspend fun next(): Nothing = awaitCancellation()

                    override fun close() = Unit
                }
            },
        )
}

private class HeldHeadWindow(
    private val view: ChatListViewFfi,
    private val rows: List<ChatListRowFfi>,
    private val requested: CompletableDeferred<Unit>,
    private val release: CompletableDeferred<Unit>,
) : ChatListWindowHandle {
    private var frame = frame(rows.drop(1), sequence = 0uL, shifted = rows.isNotEmpty())

    /** Opens the retained window at its temporary first row. */
    override fun snapshot() = frame

    /** Holds stream delivery so the return command is the only source of new rows. */
    override suspend fun next(): Nothing = awaitCancellation()

    /** An automatic backward page cannot reach the true head in this fixture. */
    override suspend fun page(
        sequence: ULong,
        direction: ChatListPageDirectionFfi,
        count: UInt,
    ) = frame

    /** A viewport anchor report keeps the same retained rows. */
    override suspend fun setVisibleAnchor(
        sequence: ULong,
        groupIdHex: String,
    ) = frame

    /** Installs the true head only after the test checks the waiting viewport. */
    override suspend fun returnToTop(sequence: ULong): ChatListWindowSnapshotFfi {
        requested.complete(Unit)
        release.await()
        frame = frame(rows, sequence + 1uL, shifted = false)
        return frame
    }

    override fun close() = Unit

    /** Builds a complete native-style replacement for the supplied cursor. */
    private fun frame(
        rows: List<ChatListRowFfi>,
        sequence: ULong,
        shifted: Boolean,
    ) = ChatListWindowSnapshotFfi(
        subscriptionGeneration = "held-head-$view",
        sequence = sequence,
        view = view,
        rows = rows.map(::presentedHeldHeadRow),
        hasMoreBefore = shifted,
        hasMoreAfter = false,
        anchor = ChatListAnchorOutcomeFfi.Top,
    )
}

/** Supplies the literal row title and keeps action and preview state constant through the jump. */
private fun presentedHeldHeadRow(row: ChatListRowFfi) =
    PresentedChatRowFfi(
        draftVersion = null,
        preview = SelectedChatPreviewFfi.Empty,
        actions = NO_HELD_HEAD_ROW_ACTIONS,
        row = row,
        avatarAsset = null,
        presentation =
            ConversationPresentationFfi(
                title = PresentationTextFfi.Literal(row.title),
                avatar = SelectedAvatarFfi.Placeholder(row.groupIdHex, PresentationSourceFfi.GROUP_FALLBACK),
                titleSource = PresentationSourceFfi.GROUP_FALLBACK,
                avatarSource = PresentationSourceFfi.GROUP_FALLBACK,
                peerId = null,
                resolution = PresentationResolutionFfi.FALLBACK,
            ),
    )

private val NO_HELD_HEAD_ROW_ACTIONS =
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
    )
