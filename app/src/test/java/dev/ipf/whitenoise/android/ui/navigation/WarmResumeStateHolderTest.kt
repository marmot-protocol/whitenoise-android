package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import android.os.Bundle
import android.os.Parcel
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.share.ShareRequest
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.RetainedComposerExpansion
import dev.ipf.whitenoise.android.state.RetainedComposerExpansionMode
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollSnapshot
import dev.ipf.whitenoise.android.ui.conversation.conversationScrollKey
import dev.ipf.whitenoise.android.unsavedShareRoute
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@Suppress("LargeClass") // Warm-resume and process-restore contracts share one holder and local-snapshot fixture.
class WarmResumeStateHolderTest {
    /** Verifies that account replacement cannot replay the cold-process indicator. */
    @Test
    fun onlyTheFirstAccountControllerInAProcessPresentsItsInitialConnectionAttempt() {
        val state = appState()
        val processState = MainShellProcessState(state)

        val coldController = processState.chatsController(ACCOUNT_REF, runtimeGeneration = 4)

        assertTrue(coldController.claimInitialConnectionPresentation())
        val warmController = processState.chatsController("second-account", runtimeGeneration = 4)
        assertFalse(warmController.claimInitialConnectionPresentation())
        processState.release()
    }

    /** Verifies that releasing shell state does not recreate a consumed cold-start claim. */
    @Test
    fun releasingTheShellDoesNotRearmColdConnectionPresentationInTheSameProcess() {
        val state = appState()
        val processState = MainShellProcessState(state)
        val first = processState.chatsController(ACCOUNT_REF, runtimeGeneration = 4)
        assertTrue(first.claimInitialConnectionPresentation())

        processState.release()
        val replacement = processState.chatsController(ACCOUNT_REF, runtimeGeneration = 4)

        assertFalse(replacement.claimInitialConnectionPresentation())
        processState.release()
    }

    @Test
    fun terminalNonAuthenticatedPhaseDropsTheProcessRetainedShell() {
        val state = appState()
        val processState = MainShellProcessState(state)
        val holder = MainShellStateHolder(state, SavedStateHandle(), processState)
        holder.chatsController(ACCOUNT_REF, runtimeGeneration = 4)
        holder.dispatchShellNav(ShellNavEvent.OpenSettings(SettingsDetail.DevicePrivacy))
        val snapshotController =
            ChatsController(
                appState = state,
                initialAccountRef = ACCOUNT_REF,
                initialLocalSnapshot = localSnapshot(),
                memberSnapshotLoader = { _, _ -> emptyList() },
            )
        holder.openForTest(snapshotController.items.single())

        val onboardingFrameReady =
            holder.prepareFirstUsefulFrame(
                phase = AppPhase.Onboarding,
                activeAccountRef = null,
                runtimeGeneration = 4,
                appLockScreenVisible = false,
            )

        assertTrue(onboardingFrameReady)
        assertEquals(MainSection.Chats.name, holder.sectionState.sectionName)
        assertNull(holder.sectionState.settingsDetailName)
        assertNull(holder.selectedChat.value)
        assertFalse(holder.localProjectionAvailable(ACCOUNT_REF, runtimeGeneration = 4))
        snapshotController.onCleared()
    }

    @Test
    fun appLockDoesNotMaterializeTheProtectedLocalProjection() {
        val state = appState()
        val holder = MainShellStateHolder(state, SavedStateHandle())

        val lockFrameReady =
            holder.prepareFirstUsefulFrame(
                phase = AppPhase.Ready,
                activeAccountRef = ACCOUNT_REF,
                runtimeGeneration = 4,
                appLockScreenVisible = true,
            )

        assertTrue(lockFrameReady)
        assertFalse(holder.localProjectionAvailable(ACCOUNT_REF, runtimeGeneration = 4))
        holder.release()
    }

    @Test
    fun unlockCannotRestoreSettingsFromAReplacedAccount() {
        val holder = MainShellStateHolder(appState(), SavedStateHandle())
        try {
            holder.chatsController(ACCOUNT_REF, runtimeGeneration = 4)
            holder.dispatchShellNav(ShellNavEvent.OpenSettings(SettingsDetail.AccountKeys))
            holder.prepareFirstUsefulFrame(
                phase = AppPhase.Ready,
                activeAccountRef = "second-account",
                runtimeGeneration = 4,
                appLockScreenVisible = true,
            )
            assertFalse(holder.localProjectionAvailable("second-account", runtimeGeneration = 4))

            holder.prepareFirstUsefulFrame(
                phase = AppPhase.Ready,
                activeAccountRef = "second-account",
                runtimeGeneration = 4,
                appLockScreenVisible = false,
            )

            assertEquals(MainSection.Chats.name, holder.sectionState.sectionName)
            assertNull(holder.sectionState.settingsDetailName)
        } finally {
            holder.release()
        }
    }

    @Test
    fun freshActivityInSameProcessReusesLoadedControllerAndConversationRoute() {
        val state = appState()
        val processState = MainShellProcessState(state)
        val firstActivityHolder = MainShellStateHolder(state, SavedStateHandle(), processState)
        val loadedController = firstActivityHolder.chatsController(ACCOUNT_REF, runtimeGeneration = 4)
        val snapshotController =
            ChatsController(
                appState = state,
                initialAccountRef = ACCOUNT_REF,
                initialLocalSnapshot = localSnapshot(),
                memberSnapshotLoader = { _, _ -> emptyList() },
            )
        val openedRow = snapshotController.items.single()
        firstActivityHolder.openForTest(openedRow)

        val freshActivityHolder = MainShellStateHolder(state, SavedStateHandle(), processState)

        assertSame(loadedController, freshActivityHolder.chatsController(ACCOUNT_REF, runtimeGeneration = 4))
        assertSame(openedRow, freshActivityHolder.selectedChat.value)
        freshActivityHolder.release()
        snapshotController.onCleared()
    }

    @Test
    fun freshActivityHolderDoesNotInheritAnotherTasksPendingShare() {
        val state = appState()
        val processState = MainShellProcessState(state)
        val firstActivityHolder = MainShellStateHolder(state, SavedStateHandle(), processState)
        val freshActivityHolder = MainShellStateHolder(state, SavedStateHandle(), processState)
        val request =
            ShareRequest(
                payload = SharePayload("pending", emptyList(), "text/plain"),
                shortcutId = null,
                requestId = "pending-share",
            )

        firstActivityHolder.inboundShareRequest.value = request

        assertSame(request, firstActivityHolder.inboundShareRequest.value)
        assertNull(freshActivityHolder.inboundShareRequest.value)
        freshActivityHolder.release()
    }

    /** Promotion keeps one stable visible request while acknowledging its one-shot intent. */
    @Test
    fun inboundSharePromotionKeepsThePickerRouteAndPersistsOnlyItsToken() {
        val savedState = SavedStateHandle()
        val holder = MainShellStateHolder(appState(), savedState)
        val request = shareRequest("pending-share")

        holder.acceptInboundShareRequest(request)
        assertSame(request, holder.visibleShareRequest)

        assertTrue(holder.promoteInboundShareRequest(request, persisted = true))

        assertNull("a saved token restores the share, not the launch intent", holder.unsavedShareRoute)
        assertNull(holder.inboundShareRequest.value)
        assertSame(request, holder.pendingShareRequest.value)
        assertSame(request, holder.visibleShareRequest)
        assertEquals(request.requestId, savedState.get<String>("main_shell_pending_share_request_id"))
        assertFalse(savedState.keys().any { key -> savedState.get<Any>(key) is SharePayload })
        holder.release()
    }

    /** Persistence before Direct Share resolution survives recreation without promoting a picker prematurely. */
    @Test
    fun persistedInboundShareCanRestoreAfterProcessDeathBeforePromotion() {
        val savedState = SavedStateHandle()
        val request = shareRequest("persisted-direct")
        val holder = MainShellStateHolder(appState(), savedState)
        holder.acceptInboundShareRequest(request)
        assertEquals("only the intent can restore a share without a token", request.requestId, holder.unsavedShareRoute)
        holder.acceptInboundShareRequest(request.copy(payload = SharePayload("failed", emptyList(), "text/plain")))
        assertEquals("an updated import keeps the same route", request.requestId, holder.unsavedShareRoute)

        assertTrue(holder.markInboundSharePersisted(request.requestId))
        assertNull("a saved token restores the share, not the launch intent", holder.unsavedShareRoute)
        assertNull(holder.pendingShareRequest.value)
        assertEquals(request.requestId, holder.pendingShareRequestId)

        val restoredHolder =
            MainShellStateHolder(
                appState(),
                SavedStateHandle(mapOf("main_shell_pending_share_request_id" to request.requestId)),
            )
        assertTrue(restoredHolder.restorePendingShareRequest(request.requestId, request))
        assertSame(request, restoredHolder.visibleShareRequest)
        holder.release()
        restoredHolder.release()
    }

    /** An in-memory picker without encrypted persistence never advertises a process-restore token. */
    @Test
    fun unpersistedPickerDoesNotExposeAProcessRestoreToken() {
        val holder = MainShellStateHolder(appState(), SavedStateHandle())
        val request = shareRequest("memory-only")
        holder.acceptInboundShareRequest(request)

        assertTrue(holder.promoteInboundShareRequest(request, persisted = false))

        assertSame(request, holder.visibleShareRequest)
        assertNull(holder.pendingShareRequestId)
        assertEquals("only the intent can restore an unpersisted picker", request.requestId, holder.unsavedShareRoute)
        holder.release()
    }

    /** Process restoration accepts only the request named by the saved encrypted-store token. */
    @Test
    fun processRestorationRejectsMismatchedShareAndRestoresTheExpectedRequestOnce() {
        val expected = shareRequest("expected")
        val holder =
            MainShellStateHolder(
                appState(),
                SavedStateHandle(mapOf("main_shell_pending_share_request_id" to expected.requestId)),
            )

        assertFalse(holder.restorePendingShareRequest(expected.requestId, shareRequest("wrong")))
        assertFalse(holder.hasPendingShareRoute)

        val restoredHolder =
            MainShellStateHolder(
                appState(),
                SavedStateHandle(mapOf("main_shell_pending_share_request_id" to expected.requestId)),
            )
        assertTrue(restoredHolder.restorePendingShareRequest(expected.requestId, expected))
        assertSame(expected, restoredHolder.visibleShareRequest)
        assertFalse(restoredHolder.restorePendingShareRequest(expected.requestId, expected.copy()))
        restoredHolder.clearPendingShareRequest(expected.requestId)
        assertFalse(restoredHolder.hasPendingShareRoute)
        holder.release()
        restoredHolder.release()
    }

    /** A newer system intent replaces picker state without retaining the previous identity. */
    @Test
    fun newerInboundShareSupersedesPromotedRequestAndClearsItsRestoreToken() {
        val savedState = SavedStateHandle()
        val holder = MainShellStateHolder(appState(), savedState)
        val first = shareRequest("first")
        val second = shareRequest("second")
        holder.acceptInboundShareRequest(first)
        assertTrue(holder.promoteInboundShareRequest(first, persisted = true))

        holder.acceptInboundShareRequest(second)

        assertSame(second, holder.visibleShareRequest)
        assertNull(holder.pendingShareRequest.value)
        assertNull(savedState.get<String>("main_shell_pending_share_request_id"))
        holder.release()
    }

    @Test
    fun taskRemovalDropsConversationStateButKeepsTheWarmChatListProjection() {
        val state = appState()
        val processState = MainShellProcessState(state)
        val holder = MainShellStateHolder(state, SavedStateHandle(), processState)
        val loadedChats = holder.chatsController(ACCOUNT_REF, runtimeGeneration = 4)
        val snapshotController =
            ChatsController(
                appState = state,
                initialAccountRef = ACCOUNT_REF,
                initialLocalSnapshot = localSnapshot(),
                memberSnapshotLoader = { _, _ -> emptyList() },
            )
        val selected = snapshotController.items.single()
        holder.openForTest(selected)
        val retainedConversation =
            holder.conversationController(
                chatId = GROUP_ID,
                accountRef = ACCOUNT_REF,
                runtimeGeneration = 4,
                presentationKey = 0,
            ) {
                ConversationController(appState = state, initialGroup = selected.group)
            }

        processState.onTaskRemoved()

        assertNull(holder.selectedChat.value)
        assertSame(loadedChats, holder.chatsController(ACCOUNT_REF, runtimeGeneration = 4))
        val replacementConversation =
            holder.conversationController(
                chatId = GROUP_ID,
                accountRef = ACCOUNT_REF,
                runtimeGeneration = 4,
                presentationKey = 0,
            ) {
                ConversationController(appState = state, initialGroup = selected.group)
            }
        assertNotSame(retainedConversation, replacementConversation)
        holder.release()
        snapshotController.onCleared()
    }

    @Test
    fun replacementRuntimeDropsTheProcessRetainedConversationBeforeControllerPublication() {
        val state = appState()
        val processState = MainShellProcessState(state)
        val holder = MainShellStateHolder(state, SavedStateHandle(), processState)
        holder.chatsController(ACCOUNT_REF, runtimeGeneration = 4)
        val snapshotController =
            ChatsController(
                appState = state,
                initialAccountRef = ACCOUNT_REF,
                initialLocalSnapshot = localSnapshot(),
                memberSnapshotLoader = { _, _ -> emptyList() },
            )
        holder.openForTest(
            snapshotController.items.single(),
            ConversationOpenContext(
                notificationRouteTraceRequestId = 41L,
                pinnedAccountRef = ACCOUNT_REF,
            ),
        )

        holder.chatsController(ACCOUNT_REF, runtimeGeneration = 5)

        assertNull(holder.selectedChat.value)
        assertEquals(ConversationOpenContext(), holder.selectedChatOpenContext.value)
        holder.release()
        snapshotController.onCleared()
    }

    /**
     * The exact early notification route survives its target-account controller
     * replacement, while every prior presentation owner and scroll hint resets.
     */
    @Test
    fun sameRuntimeAccountReplacementRetainsOnlyThePinnedNotificationRoute() {
        val state = appState()
        val processState = MainShellProcessState(state)
        val holder = MainShellStateHolder(state, SavedStateHandle(), processState)
        holder.chatsController(ACCOUNT_REF, runtimeGeneration = 4)
        val snapshotController = snapshotController(state)
        val selected = snapshotController.items.single()
        val routeContext =
            ConversationOpenContext(
                focusMessageId = "notification-message",
                focusMessageRequestId = 17L,
                notificationOpenRequestId = 19L,
                notificationRouteTraceRequestId = 23L,
                pinnedAccountRef = SECOND_ACCOUNT_REF,
            )
        holder.openForTest(selected, routeContext)
        holder.selectedChatJustCreated.value = true
        holder.selectedChatOpenedAsDmHint.value = true
        holder.conversationScrollSnapshots[conversationScrollKey(SECOND_ACCOUNT_REF, GROUP_ID)] =
            ConversationScrollSnapshot(
                firstVisibleItemIndex = 3,
                firstVisibleItemScrollOffset = 11,
                anchorItemId = "message:notification-message",
                anchorMessageIdHex = "notification-message",
            )
        val earlyConversation =
            holder.conversationController(
                chatId = GROUP_ID,
                accountRef = SECOND_ACCOUNT_REF,
                runtimeGeneration = 4,
                presentationKey = 0,
            ) {
                ConversationController(appState = state, initialGroup = selected.group)
            }

        holder.chatsController(SECOND_ACCOUNT_REF, runtimeGeneration = 4)

        assertSame(selected, holder.selectedChat.value)
        assertEquals(routeContext, holder.selectedChatOpenContext.value)
        assertFalse(holder.selectedChatJustCreated.value)
        assertFalse(holder.selectedChatOpenedAsDmHint.value)
        assertTrue(holder.conversationScrollSnapshots.isEmpty())
        val replacementConversation =
            holder.conversationController(
                chatId = GROUP_ID,
                accountRef = SECOND_ACCOUNT_REF,
                runtimeGeneration = 4,
                presentationKey = 0,
            ) {
                ConversationController(appState = state, initialGroup = selected.group)
            }
        assertNotSame(earlyConversation, replacementConversation)
        holder.release()
        snapshotController.onCleared()
    }

    /** An ordinary account change cannot carry a selected conversation into the target account. */
    @Test
    fun sameRuntimeAccountReplacementDropsAnOrdinaryRoute() {
        val state = appState()
        val holder = MainShellStateHolder(state, SavedStateHandle())
        holder.chatsController(ACCOUNT_REF, runtimeGeneration = 4)
        val snapshotController = snapshotController(state)
        holder.openForTest(
            snapshotController.items.single(),
            ConversationOpenContext(pinnedAccountRef = SECOND_ACCOUNT_REF),
        )
        holder.chatsController(SECOND_ACCOUNT_REF, runtimeGeneration = 4)

        assertNull(holder.selectedChat.value)
        assertEquals(ConversationOpenContext(), holder.selectedChatOpenContext.value)
        holder.release()
        snapshotController.onCleared()
    }

    /** A notification trace pinned to another account cannot cross an account-controller boundary. */
    @Test
    fun sameRuntimeAccountReplacementDropsANotificationRoutePinnedElsewhere() {
        val state = appState()
        val holder = MainShellStateHolder(state, SavedStateHandle())
        holder.chatsController(ACCOUNT_REF, runtimeGeneration = 4)
        val snapshotController = snapshotController(state)
        holder.openForTest(
            snapshotController.items.single(),
            ConversationOpenContext(
                notificationRouteTraceRequestId = 23L,
                pinnedAccountRef = "another-account",
            ),
        )

        holder.chatsController(SECOND_ACCOUNT_REF, runtimeGeneration = 4)

        assertNull(holder.selectedChat.value)
        assertEquals(ConversationOpenContext(), holder.selectedChatOpenContext.value)
        holder.release()
        snapshotController.onCleared()
    }

    @Test
    fun activityRecreationReusesTheSameLocalProjectionController() {
        val holder = MainShellStateHolder(appState(), SavedStateHandle())

        val beforeRecreation = holder.chatsController(ACCOUNT_REF, runtimeGeneration = 4)
        val afterRecreation = holder.chatsController(ACCOUNT_REF, runtimeGeneration = 4)

        assertSame(beforeRecreation, afterRecreation)
        holder.release()
    }

    @Test
    fun runtimeReplacementCannotReuseAnotherAccountsDecryptedProjection() {
        val holder = MainShellStateHolder(appState(), SavedStateHandle())

        val firstRuntime = holder.chatsController(ACCOUNT_REF, runtimeGeneration = 4)
        val replacedRuntime = holder.chatsController(ACCOUNT_REF, runtimeGeneration = 5)

        assertNotSame(firstRuntime, replacedRuntime)
        holder.release()
    }

    @Test
    fun processRestorationResolvesOnlyLightweightSavedRouteKeysFromLocalProjection() {
        val state = appState()
        val savedState =
            SavedStateHandle(
                mapOf(
                    "main_shell_selected_account_ref" to ACCOUNT_REF,
                    "main_shell_selected_group_id" to GROUP_ID,
                ),
            )
        val holder = MainShellStateHolder(state, savedState)
        val controller =
            ChatsController(
                appState = state,
                initialAccountRef = ACCOUNT_REF,
                initialLocalSnapshot = localSnapshot(),
                memberSnapshotLoader = { _, _ -> emptyList() },
            )

        holder.restoreConversationIfReady(controller, ACCOUNT_REF)

        assertSame(controller.items.single(), holder.selectedChat.value)
        // A fresh holder's owner is unbound, so the route carries the validated saved account itself.
        assertEquals(ACCOUNT_REF, (holder.shellNavigator.stack.last() as ShellRoute.Conversation).accountRef)
        holder.release()
        controller.onCleared()
    }

    @Test
    fun processRestorationNeverCrossesAccountBoundary() {
        val state = appState()
        val holder =
            MainShellStateHolder(
                state,
                SavedStateHandle(
                    mapOf(
                        "main_shell_selected_account_ref" to "another-account",
                        "main_shell_selected_group_id" to GROUP_ID,
                    ),
                ),
            )
        val controller =
            ChatsController(
                appState = state,
                initialAccountRef = ACCOUNT_REF,
                initialLocalSnapshot = localSnapshot(),
                memberSnapshotLoader = { _, _ -> emptyList() },
            )

        holder.restoreConversationIfReady(controller, ACCOUNT_REF)

        assertNull(holder.selectedChat.value)
        assertFalse(holder.hasSavedConversationRoute)
        holder.release()
        controller.onCleared()
    }

    /**
     * Process restoration carries only the exact bounded geometry schema; the
     * MDK-owned draft body never enters Android saved state.
     */
    @Test
    fun composerExpansionUsesBoundedShellSavedStateAcrossProcessRestoration() {
        val savedState = SavedStateHandle()
        val firstState = appState()
        val holder = MainShellStateHolder(firstState, savedState)
        firstState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(SENSITIVE_DRAFT))
        firstState.composerExpansionStateRetention.update(
            ACCOUNT_REF,
            GROUP_ID,
            RetainedComposerExpansion(RetainedComposerExpansionMode.Manual, manualHeightDp = 240f),
            draftGeneration = firstState.composerDraftGeneration(ACCOUNT_REF, GROUP_ID),
        )
        val savedBundle = checkNotNull(savedState.get<Bundle>("main_shell_composer_expansion"))
        assertEquals(
            setOf("account_refs", "group_ids", "modes", "manual_heights_dp"),
            savedBundle.keySet(),
        )
        assertEquals(arrayListOf(ACCOUNT_REF), savedBundle.getStringArrayList("account_refs"))
        assertEquals(arrayListOf(GROUP_ID), savedBundle.getStringArrayList("group_ids"))
        assertEquals(
            arrayListOf(RetainedComposerExpansionMode.Manual.name),
            savedBundle.getStringArrayList("modes"),
        )
        assertArrayEquals(floatArrayOf(240f), savedBundle.getFloatArray("manual_heights_dp"), 0f)
        assertFalse(
            savedBundle.keySet().any { key ->
                savedBundle.getStringArrayList(key)?.any { it.contains(SENSITIVE_DRAFT) } == true
            },
        )
        holder.release()
        val restoredBundle = savedBundle.parcelRoundTrip()

        val restoredState = appState()
        val restoredHolder =
            MainShellStateHolder(
                restoredState,
                SavedStateHandle(mapOf("main_shell_composer_expansion" to restoredBundle)),
            )

        assertEquals(
            RetainedComposerExpansion(RetainedComposerExpansionMode.Manual, manualHeightDp = 240f),
            restoredState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
        )
        assertNull(restoredState.composerExpansionStateRetention.preferenceFor("other-account", GROUP_ID))
        restoredHolder.release()
    }

    /**
     * Clearing the holder's ViewModel, as the system does when its Activity is finished, stops the process-retained
     * navigator from writing into that Activity's saved state, while the route itself goes on.
     */
    @Test
    fun aClearedHolderNoLongerSavesTheSection() {
        val state = appState()
        val processState = MainShellProcessState(state)
        val saved = SavedStateHandle()
        val store = ViewModelStore()
        val factory =
            object : ViewModelProvider.Factory {
                /** Builds the one holder under test over [saved] and the shared process state. */
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    val built = MainShellStateHolder(state, saved, processState)
                    return built as T
                }
            }
        val holder = ViewModelProvider(store, factory)[MainShellStateHolder::class.java]
        holder.chatsController(ACCOUNT_REF, state.runtimeGeneration)
        holder.dispatchShellNav(ShellNavEvent.OpenSettings(SettingsDetail.Appearance))
        // Saving works before the clear, so its absence afterwards is the clear's doing.
        assertEquals(SettingsDetail.Appearance.name, saved.get<String>(SECTION_DETAIL_KEY))

        store.clear()
        processState.shellNavigator.dispatch(ShellNavEvent.ChangeSettingsDetail(SettingsDetail.Relays))

        assertEquals(SettingsDetail.Relays.name, holder.sectionState.settingsDetailName)
        assertEquals(
            "a cleared holder's saved state is no longer written",
            SettingsDetail.Appearance.name,
            saved.get<String>(SECTION_DETAIL_KEY),
        )
        processState.release()
    }

    /** Recreates a Bundle through Android's parcel wire format before owner restoration. */
    private fun Bundle.parcelRoundTrip(): Bundle {
        val parcel = Parcel.obtain()
        return try {
            writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            Bundle.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private fun appState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext<Context>(),
            draftStore = DraftStore(InMemoryDraftPersistence()),
            accountIdHexResolver = { null },
            accounts = listOf(activeAccount()),
            activeAccountRef = ACCOUNT_REF,
        )

    /** Builds the running, locally signing test account summary. */
    private fun activeAccount() =
        AccountSummaryFfi(
            label = ACCOUNT_REF,
            accountIdHex = "a".repeat(64),
            localSigning = true,
            externalSigning = false,
            signedOut = false,
            running = true,
            unlinked = false,
        )

    /** Builds one isolated local projection controller for retained-route ownership tests. */
    private fun snapshotController(state: WhiteNoiseAppState) =
        ChatsController(
            appState = state,
            initialAccountRef = ACCOUNT_REF,
            initialLocalSnapshot = localSnapshot(),
            memberSnapshotLoader = { _, _ -> emptyList() },
        )

    /** Creates one identity-distinct text request for lifecycle ownership tests. */
    private fun shareRequest(requestId: String) =
        ShareRequest(
            payload = SharePayload("pending", emptyList(), "text/plain"),
            shortcutId = null,
            requestId = requestId,
        )

    private fun localSnapshot() =
        AccountSwitchLocalSnapshot(
            accountRef = ACCOUNT_REF,
            activeAccountIdHex = "a".repeat(64),
            rows = listOf(chatListRow()),
            groups = emptyList(),
            memberIds = emptyList(),
            profiles = emptyList(),
        )

    private fun chatListRow() =
        ChatListRowFfi(
            selfMembership = SelfMembershipFfi.MEMBER,
            unreadMentionCount = 0uL,
            unreadMention = false,
            groupIdHex = GROUP_ID,
            archived = false,
            pendingConfirmation = false,
            title = "Restored conversation",
            groupName = "Restored conversation",
            avatarUrl = null,
            avatar = null,
            lastMessage = null,
            unreadCount = 0uL,
            hasUnread = false,
            firstUnreadMessageIdHex = null,
            lastReadMessageIdHex = null,
            lastReadTimelineAt = null,
            conversationCreatedAt = 1uL,
            activitySortAt = 1uL,
            updatedAt = 1uL,
            leaveRequestPending = false,
            leaveRequestedAtMs = null,
            leaveBlocked = false,
            manuallyMarkedUnread = false,
            conversationKind = ChatConversationKindFfi.GROUP,
            muted = false,
            mutedUntilMs = null,
            pinned = false,
            pinnedPosition = null,
            lifecycleState = GroupLifecycleStateFfi.STABLE,
            disbanding = false,
            disbandRequest = null,
        )

    private class InMemoryDraftPersistence : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    private companion object {
        const val SENSITIVE_DRAFT = "private unsent body must stay out of saved state"
        const val ACCOUNT_REF = "warm-resume-account"
        const val SECOND_ACCOUNT_REF = "second-account"
        val GROUP_ID = "1".repeat(64)
        const val SECTION_DETAIL_KEY = "main_shell_section_detail"
    }
}
