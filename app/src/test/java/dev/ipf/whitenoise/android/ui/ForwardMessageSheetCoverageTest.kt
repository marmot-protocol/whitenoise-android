package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.ui.conversation.messages.confirmForwardTargets
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ForwardMessageSheetCoverageTest {
    @Test
    fun acceptedForwardStartsInAppScopeAndDismissesPickerImmediately() {
        var dismissed = false

        val accepted =
            confirmForwardTargets(
                targets = listOf("one", "two"),
                start = { it == listOf("one", "two") },
                dismiss = { dismissed = true },
            )

        assertTrue(accepted)
        assertTrue(dismissed)
    }

    @Test
    fun rejectedForwardKeepsPickerOpen() {
        var dismissed = false

        val accepted =
            confirmForwardTargets(
                targets = listOf("one"),
                start = { false },
                dismiss = { dismissed = true },
            )

        assertFalse(accepted)
        assertFalse(dismissed)
    }

    /** The forward picker lays out full height with a sticky action and never uses a draggable sheet. */
    @Test
    fun forwardingUsesAFullScreenPickerWithAStickyAction() {
        val source = forwardPickerSource().readText()
        val content = source.functionBody("ForwardMessagePickerContent")

        assertTrue(
            "the picker must use full-height scaffold layout",
            "Scaffold(" in content && ".fillMaxSize()" in content,
        )
        assertTrue("the Forward action must remain visible", "StickyFormActionBar" in content)
        assertFalse("the picker must not compete with a draggable sheet", "ModalBottomSheet(" in source)
    }

    @Test
    fun pickerShowsCountsInsteadOfConcatenatedMessageBodies() {
        val source = forwardPickerSource().readText()
        val summary = source.functionBody("ForwardSelectionSummary")
        val wrapper = messageActionsSource().readText().functionBody("ForwardMessageSheet")

        assertTrue("R.plurals.forward_message_count" in summary)
        assertTrue("R.plurals.forward_attachment_count" in summary)
        assertFalse("the message body must not be forwarded into the recipient picker", "body =" in wrapper)
        assertFalse("the old raw preview must stay removed", "forwardPreviewText" in source)
    }

    /** The picker observes loading, errors and member snapshots, and each destination row exports its selection. */
    @Test
    fun pickerObservesLoadingErrorsAndSelectionAccessibility() {
        val source = forwardPickerSource().readText()
        val content = source.functionBody("ForwardMessagePickerContent")
        val targetList = source.functionBody("ForwardTargetList")

        assertTrue("rememberShareChatPickerDataSource(" in content)
        assertTrue("dataSource.isLoading" in content)
        assertTrue("dataSource.error" in content)
        assertTrue("dataSource.memberSnapshotsRevision" in content)
        assertTrue("remember(dataSource.targets, dataSource.targetsRevision, originGroupIdHex)" in content)
        assertTrue("ErrorContent(" in targetList && "InlineErrorBanner(" in targetList)
        assertTrue("onRetry = retryLoad" in targetList)
        // Forward draws the chat list's own row in selection mode, whose checkbox target exports the selected state.
        assertTrue("ChatPickerRow(" in targetList && "selected = item.group.groupIdHex" in targetList)
        val pickerRow = sourceFile("ui/chats/ChatPickerRow.kt").readText().functionBody("ChatPickerRow")
        assertTrue("ChatRow(" in pickerRow && "selectionMode = selectable" in pickerRow)
        assertTrue("selected = selected && selectable" in pickerRow)
        assertTrue(
            "role = Role.Checkbox" in sourceFile("ui/chats/ChatRowLayout.kt").readText().functionBody("ChatRowLayout"),
        )
    }

    /** Every picker of chats draws the chat list's own row, never a person row. */
    @Test
    fun everyChatPickerDrawsTheChatListRow() {
        val sheet = sourceFile("ui/common/WhiteNoiseEntityPickerSheet.kt").readText()
        assertTrue("picker sheets draw chat items with the chat list row", "ChatPickerRow(" in sheet)
        listOf(
            "ui/share/ShareChatPickerFullScreen.kt",
            "ui/profile/ProfileSheetGroupPickers.kt",
        ).forEach { path ->
            val source = sourceFile(path).readText()
            assertTrue("$path must draw chats with ChatPickerRow", "ChatPickerRow(" in source)
            assertFalse("$path must not draw chats as person rows", "PersonRow(" in source)
        }
        listOf(
            Triple("ui/settings/ChatFolderEditScreen.kt", "chatPickerItem(", 2),
            Triple("ui/settings/NotificationProfileEditScreen.kt", "chatPickerItem(", 1),
            Triple("ui/chats/GlobalSearchExecution.kt", "chat = item,", 1),
        ).forEach { (path, marker, chatLists) ->
            val count = sourceFile(path).readText().windowed(marker.length).count { it == marker }
            assertTrue("$path must hand its chats to the sheet", count == chatLists)
        }
        listOf("ui/settings/ChatFolderEditScreen.kt", "ui/settings/NotificationProfileEditScreen.kt").forEach { path ->
            val sheetCalls = sourceFile(path).readText().split("WhiteNoiseEntityPickerSheet(").drop(1)
            assertTrue(
                "$path must give the sheet the state its chat rows read",
                sheetCalls.any { "appState = appState" in it },
            )
        }
        assertTrue(
            "search chat filters must carry the state their chat rows read",
            "appState = options.appState" in sourceFile("ui/chats/GlobalSearchFilterPicker.kt").readText(),
        )
    }

    /** Groups in common lists chats too, so its rows are the chat list's own row, fed the profile's chat items. */
    @Test
    fun groupsInCommonDrawsTheChatListRow() {
        val content = sourceFile("ui/profile/PersonGroupsInCommonContent.kt").readText()
        assertTrue("ChatRow(" in content.functionBody("SharedGroupChatRow"))
        assertTrue("PersonSharedGroupRow(it.group.groupIdHex," in content && ", it) }" in content)
        assertTrue("toSharedGroupRows(appState" in sourceFile("ui/profile/ProfileSheet.kt").readText())
        assertTrue(
            "appState = appState" in
                sourceFile("ui/profile/PersonGroupsMembershipContent.kt").readText()
                    .functionBody("PersonGroupsMembershipContent"),
        )
    }

    /** Account and chat identifiers must never enter the plain saved-state Bundle. */
    @Test
    fun forwardPickerStateStaysOutOfTheSavedStateBundle() {
        assertFalse("rememberSaveable" in forwardPickerSource().readText())
        val sheet = messageActionsSource().readText().functionBody("ForwardMessageSheet")
        assertFalse("rememberSaveable" in sheet)
    }

    /** Forward rows resolve titles and avatars through the originating owner, including private nicknames. */
    @Test
    fun forwardingTitlesUseTheDestinationOwnersNameResolution() {
        val body = forwardPickerSource().readText().functionBody("ForwardTargetList")

        assertTrue("ownerAccountRef = ownerAccountRef" in body && "ownerAccountIdHex = ownerAccountIdHex" in body)
        val picker = forwardPickerSource().readText()
        assertTrue("val titleOwner = destination.selectedAccountRef" in picker)
        assertTrue("forwardTargetDisplayTitle(it, appState, titleOwner, titleCopy)" in picker)
        assertTrue("title = title" in body)
        val resolver =
            sourceFile("ui/conversation/messages/ForwardTargetPresentation.kt")
                .readText()
                .functionBody("forwardTargetDisplayTitle")
        assertTrue("appState.contactDisplayNameCached(ownerAccountRef, it)" in resolver)
        assertFalse("appState.chatMemberTitleCached(" in body)
    }

    private fun forwardPickerSource(): File = sourceFile("ui/conversation/messages/ForwardMessagePicker.kt")

    private fun messageActionsSource(): File = sourceFile("ui/conversation/messages/MessageActions.kt")

    private fun sourceFile(relativePath: String): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/$relativePath"),
            File("app/src/main/java/dev/ipf/whitenoise/android/$relativePath"),
        ).firstOrNull(File::exists) ?: error("Missing $relativePath")
}
