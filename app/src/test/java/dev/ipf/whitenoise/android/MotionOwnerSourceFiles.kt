package dev.ipf.whitenoise.android

import java.io.File

/** Split owner files and the files their moved declarations now live in. */
private val motionOwnerParts: Map<String, List<String>> =
    mapOf(
        "ProfileEditScreen.kt" to listOf("ProfileImageDrafts.kt"),
        "ConversationScreen.kt" to
            listOf(
                "ConversationNavigationState.kt",
                "ConversationMessageNavigator.kt",
                "ConversationSearchSession.kt",
                "ConversationMessageDragSelection.kt",
                "ConversationReadAloudFollow.kt",
                "ConversationBodyExpansionPosition.kt",
                "ConversationUnreadMentionJump.kt",
                "ConversationSearchMatches.kt",
                "ConversationBatchSelection.kt",
                "ConversationBarInputs.kt",
                "ConversationTopBarSlot.kt",
                "ConversationBottomBarSlot.kt",
                "ConversationTranscriptActions.kt",
                "ConversationTranscriptInputs.kt",
                "ConversationTranscriptContent.kt",
                "ConversationMessageList.kt",
                "ConversationTimelineItem.kt",
            ),
        "ChatsScreen.kt" to
            listOf(
                "ChatListActions.kt",
                "ChatListDragSelection.kt",
                "ChatListNavigation.kt",
                "ChatListUnreadFilter.kt",
                "ChatListWindowPaging.kt",
                "ChatListStateBatch.kt",
                "ChatListRowContent.kt",
                "ChatsTopBarSlot.kt",
                "ChatsBottomBarSlot.kt",
                "ChatListWindowSearch.kt",
            ),
        "GroupDetailsScreen.kt" to
            listOf(
                "GroupDetailsSheets.kt",
                "GroupDetailsReviewDialogs.kt",
                "GroupDetailsOverview.kt",
                "GroupDetailsOverviewActions.kt",
                "GroupDetailsOverviewLifecycle.kt",
                "GroupDetailsOverviewInputs.kt",
                "GroupDetailsMembersPage.kt",
                "GroupDetailsDangerGroup.kt",
                "GroupManagementScreen.kt",
            ),
        "ConversationMediaDraft.kt" to listOf("ConversationMediaDraftHost.kt", "ConversationMediaDraftPhotos.kt"),
        "SettingsScreen.kt" to listOf("SettingsAppUpdates.kt", "SettingsSearchSession.kt"),
        "AccountKeysScreen.kt" to listOf("ProfileKeyClipboard.kt"),
        "DiagnosticsScreen.kt" to listOf("DiagnosticsState.kt"),
        "RelaysScreen.kt" to listOf("RelayDescriptions.kt"),
        "MediaFileBubble.kt" to listOf("AttachmentLifecycle.kt"),
        "TextAttachmentReader.kt" to listOf("TextAttachmentSpeech.kt"),
        "MediaViewer.kt" to listOf("MediaViewerPage.kt"),
        "SettingsPageMorph.kt" to
            listOf(
                "SettingsPageMorphGeometry.kt",
                "SettingsPageMorphRegistration.kt",
                "SettingsPageMorphCapture.kt",
            ),
    )

/** Reads an owner and its moved declarations together for source contract assertions. */
internal fun File.motionOwnerSource(): String {
    val parts = motionOwnerParts[name].orEmpty()
    return (listOf(this) + parts.map { File(parentFile, it) }).joinToString("\n") { it.readText() }
}
