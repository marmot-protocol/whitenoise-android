package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.adoptActivatedMediaUploadSessionEpoch
import dev.ipf.whitenoise.android.state.bindBlockListMirror
import dev.ipf.whitenoise.android.ui.conversation.conversationScrollKey
import dev.ipf.whitenoise.android.ui.conversation.media.PendingCameraCaptureFiles
import dev.ipf.whitenoise.android.ui.settings.StartupDiagnosticsCloseOwner

/**
 * Process-owned presentation state for the one active shell.
 *
 * This transfers the existing live controller across a fresh Activity; it is
 * not a second protocol cache. Account/runtime mismatches close the old
 * controller, and process death still restores from MDK's local projection.
 */
internal class MainShellProcessState(
    private val appState: WhiteNoiseAppState,
) {
    val startupDiagnosticsPrompt = StartupDiagnosticsCloseOwner()

    val pendingCameraCaptureFiles = PendingCameraCaptureFiles()

    /** The single route owner. Process-retained, so the open route survives Activity recreation and app lock. */
    val shellNavigator = ShellNavigator()

    /** The open conversation's row, read from [shellNavigator]. */
    val selectedChat: State<ChatListItem?> = shellNavigator.selectedChat

    /** The open conversation's open context, read from [shellNavigator]. */
    val selectedChatOpenContext: State<ConversationOpenContext> = shellNavigator.selectedChatOpenContext
    val selectedChatJustCreated = mutableStateOf(false)
    val selectedChatOpenedAsDmHint = mutableStateOf(false)
    val conversationScrollSnapshots = ConversationScrollSnapshots()

    /** First-frame priority of the notification-routed conversation, which must outlive any shell unmount (#586). */
    val notificationFirstFrame =
        NotificationFirstFramePriority(
            runtimeGeneration = { appState.runtimeGeneration },
            onReleased = appState.notificationOpenPriority::releaseRoute,
            activeRequestId = { selectedChatOpenContext.value.notificationRouteTraceRequestId },
        )

    private var chatsEntry by mutableStateOf<RetainedChatsController?>(null)
    private var initialConnectionPresentationAvailable = true
    private val conversationControllers = linkedMapOf<ConversationControllerKey, ConversationController>()
    private var conversationMediaUploadEpoch = appState.mediaUploadSessionEpoch()
    private var pendingActivationMediaEpochPreservation: PendingActivationMediaEpochPreservation? = null
    private val chatListHosts =
        ChatListHostStarts { started ->
            chatsEntry?.controller?.setChatListHostStarted(started)
            conversationControllers.values.forEach { it.setConversationHostStarted(started) }
        }

    /** The account the retained route owner is bound to, which a conversation without a pinned account belongs to. */
    val routeOwnerAccountRef: String?
        get() = chatsEntry?.accountRef

    /**
     * Returns the retained controller for [accountRef] and [runtimeGeneration], or replaces it
     * while carrying the process-scoped cold-start presentation claim forward. A live same-process
     * replacement also transfers account-scoped optimistic state before the new owner is exposed.
     */
    fun chatsController(
        accountRef: String?,
        runtimeGeneration: Int,
    ): ChatsController {
        val current = chatsEntry
        if (current != null && current.accountRef == accountRef && current.runtimeGeneration == runtimeGeneration) {
            return current.controller
        }
        // Only an exact notification-owned route survives a same-runtime account replacement, see the reducer.
        val navEvent = ownerChangeEvent(current?.accountRef, current?.runtimeGeneration, accountRef, runtimeGeneration)
        shellNavigator.dispatch(navEvent)
        val survivingRoute = survivingEarlyOpenConversation(shellNavigator.stack, accountRef)
        clearRetainedRoute(survivingRoute?.let { conversationScrollKey(it.accountRef, it.groupIdHex) })
        val keepController: ConversationControllerKeep? =
            survivingRoute?.let { surviving ->
                { key, controller ->
                    matchesSurvivingConversation(key, surviving, runtimeGeneration) &&
                        controller.boundAccountRef == surviving.accountRef
                }
            }
        clearConversationControllers(keepController)
        pendingActivationMediaEpochPreservation =
            buildActivationMediaEpochPreservation(
                current?.accountRef,
                accountRef,
                runtimeGeneration,
                survivingRoute,
                appState.mediaUploadSessionEpoch(),
                conversationMediaUploadEpoch,
            )
        val controller =
            ChatsController(
                appState = appState,
                initialConnectionAttemptClaim = {
                    if (!initialConnectionPresentationAvailable) {
                        false
                    } else {
                        initialConnectionPresentationAvailable = false
                        true
                    }
                },
            )
        chatListHosts.anyStarted?.let(controller::setChatListHostStarted)
        chatsEntry =
            RetainedChatsController(
                accountRef = accountRef,
                runtimeGeneration = runtimeGeneration,
                controller = controller,
            )
        if (current == null) {
            appState.attachChatsController(controller)
        } else {
            appState.replaceChatsController(current.controller, controller)
            current.controller.onCleared()
        }
        // The block list is account-scoped like the chats controller, so it follows the same replacement.
        appState.bindBlockListMirror(accountRef)
        return controller
    }

    /** Pauses the retained chat list's visible publication while no shell Activity is started. */
    fun observeChatListHost(lifecycle: Lifecycle) = chatListHosts.observe(lifecycle)

    /**
     * Reuses a conversation only within its captured media session, retaining its route and scroll hints. A new
     * [presentationKey], as after a language change, replaces the controller, which continues its unsaved edits.
     */
    fun conversationController(
        chatId: String,
        accountRef: String,
        runtimeGeneration: Int,
        presentationKey: Int,
        create: () -> ConversationController,
    ): ConversationController {
        val mediaUploadEpoch = appState.mediaUploadSessionEpoch()
        if (conversationMediaUploadEpoch != mediaUploadEpoch) {
            val previousMediaUploadEpoch = conversationMediaUploadEpoch
            val pending = pendingActivationMediaEpochPreservation
            pendingActivationMediaEpochPreservation = null
            val survivingRoute =
                pending
                    ?.takeIf { it.expectedEpoch == mediaUploadEpoch }
                    ?.let { token ->
                        survivingEarlyOpenConversation(shellNavigator.stack, accountRef)?.takeIf {
                            token.matches(it, runtimeGeneration)
                        }
                    }
            clearConversationControllers(
                keep =
                    survivingRoute?.let { surviving ->
                        { key, controller ->
                            matchesSurvivingConversation(key, surviving, runtimeGeneration) &&
                                controller.boundAccountRef == surviving.accountRef &&
                                controller.adoptActivatedMediaUploadSessionEpoch(
                                    expectedPreviousEpoch = previousMediaUploadEpoch,
                                    activatedEpoch = mediaUploadEpoch,
                                )
                        }
                    },
            )
            conversationMediaUploadEpoch = mediaUploadEpoch
        }
        val key = ConversationControllerKey(chatId, accountRef, runtimeGeneration, presentationKey)
        return conversationControllers.getOrPut(key) {
            val replaced =
                conversationControllers.entries.lastOrNull { it.key.copy(presentationKey = presentationKey) == key }
            create().also { controller ->
                chatListHosts.anyStarted?.let(controller::setConversationHostStarted)
                replaced?.let { controller.unsavedEdits.continueFrom(it.value.unsavedEdits) }
            }
        }
    }

    /**
     * Drop controllers after their navigation/animation owners are gone. This
     * is called from a committed composition, never from composition disposal,
     * so Activity recreation cannot destroy the warm first-frame projection.
     */
    fun retainConversationControllers(controllers: Collection<ConversationController>) {
        val retained = controllers.toSet()
        val iterator = conversationControllers.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value !in retained) {
                val retiredGroupId = entry.value.group.groupIdHex
                val keepsOrigin =
                    retained.any {
                        it.boundAccountRef == entry.key.accountRef && it.group.groupIdHex == retiredGroupId
                    }
                if (!keepsOrigin) pendingCameraCaptureFiles.releaseOrigin("${entry.key.accountRef}:$retiredGroupId")
                appState.detachConversationController(entry.value)
                entry.value.onCleared()
                iterator.remove()
            }
        }
    }

    fun localProjectionAvailable(
        activeAccountRef: String?,
        runtimeGeneration: Int,
    ): Boolean {
        val entry = chatsEntry ?: return false
        return entry.accountRef == activeAccountRef &&
            entry.runtimeGeneration == runtimeGeneration &&
            entry.controller.boundAccountRef == activeAccountRef &&
            entry.controller.hasLoadedLocalSnapshot
    }

    /** Returns the already-bound chats controller when its local snapshot is loaded; never rebinds. */
    fun retainedChatsController(
        accountRef: String?,
        runtimeGeneration: Int,
    ): ChatsController? {
        val entry = chatsEntry ?: return null
        val ownerMatches =
            accountRef != null && entry.accountRef == accountRef && entry.runtimeGeneration == runtimeGeneration
        return entry.controller.takeIf {
            ownerMatches && it.boundAccountRef == accountRef && it.hasLoadedLocalSnapshot
        }
    }

    /** Returns only the current account/runtime's unfinished projection owner for startup recovery. */
    fun startupRecoveryController(
        activeAccountRef: String?,
        runtimeGeneration: Int,
    ): ChatsController? {
        val entry = chatsEntry ?: return null
        return entry.controller.takeIf {
            entry.accountRef == activeAccountRef &&
                entry.runtimeGeneration == runtimeGeneration &&
                it.boundAccountRef == activeAccountRef &&
                !it.hasLoadedLocalSnapshot
        }
    }

    /**
     * A removed Android task is a navigation boundary even when Keep Connected
     * retains this process. Drop conversation-only state so a later launcher
     * Activity starts at the warm chat list instead of reopening private content.
     */
    fun onTaskRemoved() {
        notificationFirstFrame.release()
        pendingActivationMediaEpochPreservation = null
        clearConversationControllers()
        clearRetainedRoute()
        shellNavigator.dispatch(ShellNavEvent.TaskRemoved)
    }

    /** Releases the first-frame priority, every retained controller and the retained route of this process state. */
    fun release() {
        notificationFirstFrame.release()
        pendingActivationMediaEpochPreservation = null
        clearConversationControllers()
        clearRetainedRoute()
        shellNavigator.dispatch(ShellNavEvent.ShellReleased)
        val controller = chatsEntry?.controller
        chatsEntry = null
        appState.runtimeMirrors.blocks.stop()
        appState.runtimeMirrors.trustedFetch.stop()
        if (controller != null) {
            appState.attachChatsController(null)
            controller.onCleared()
        }
    }

    /** Detaches and clears retained conversation controllers, optionally preserving controllers matching [keep]. */
    private fun clearConversationControllers(keep: ConversationControllerKeep? = null) {
        if (keep == null) {
            pendingCameraCaptureFiles.releaseAll()
            conversationControllers.values.forEach { controller ->
                appState.detachConversationController(controller)
                controller.onCleared()
            }
            conversationControllers.clear()
            return
        }
        val iterator = conversationControllers.iterator()
        val keptOrigins = mutableSetOf<String>()
        val retiredOrigins = mutableSetOf<String>()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val origin = "${entry.key.accountRef}:${entry.value.group.groupIdHex}"
            if (keep(entry.key, entry.value)) {
                keptOrigins += origin
            } else {
                retiredOrigins += origin
                appState.detachConversationController(entry.value)
                entry.value.onCleared()
                iterator.remove()
            }
        }
        if (keptOrigins.isEmpty()) {
            pendingCameraCaptureFiles.releaseAll()
        } else {
            retiredOrigins.filterNot { it in keptOrigins }.forEach(pendingCameraCaptureFiles::releaseOrigin)
        }
    }

    /** Clears the open-time flags and scroll hints that belong to routes the navigator is dropping. */
    private fun clearRetainedRoute(preserveScrollKey: String? = null) {
        selectedChatJustCreated.value = false
        selectedChatOpenedAsDmHint.value = false
        val preservedScroll = preserveScrollKey?.let { conversationScrollSnapshots[it] }
        conversationScrollSnapshots.clear()
        if (preserveScrollKey != null && preservedScroll != null) {
            conversationScrollSnapshots[preserveScrollKey] = preservedScroll
        }
    }

    private data class RetainedChatsController(
        val accountRef: String?,
        val runtimeGeneration: Int,
        val controller: ChatsController,
    )
}

private typealias ConversationControllerKeep = (ConversationControllerKey, ConversationController) -> Boolean

private data class ConversationControllerKey(
    val chatId: String,
    val accountRef: String,
    val runtimeGeneration: Int,
    val presentationKey: Int,
)

/** Maps a chats-controller owner change to its navigator boundary event. */
private fun ownerChangeEvent(
    previousAccountRef: String?,
    previousRuntimeGeneration: Int?,
    accountRef: String?,
    runtimeGeneration: Int,
): ShellNavEvent =
    if (accountRef == null) {
        ShellNavEvent.OwnerLost(runtimeGeneration)
    } else {
        ShellNavEvent.OwnerReplaced(
            previousAccountRef = previousAccountRef,
            previousRuntimeGeneration = previousRuntimeGeneration,
            accountRef = accountRef,
            runtimeGeneration = runtimeGeneration,
        )
    }

/**
 * Builds the one-shot activation handoff token only when [chatsController] replaces one non-null
 * account with another, keeps an exact early-opened notification route, and sees exactly the
 * single activation media-session epoch advance (`capturedMediaEpoch + 1L`).
 */
@Suppress("LongParameterList") // Carries the exact transition boundary values without extra holder types.
private fun buildActivationMediaEpochPreservation(
    previousAccountRef: String?,
    nextAccountRef: String?,
    runtimeGeneration: Int,
    survivingRoute: ShellRoute.Conversation?,
    currentMediaEpoch: Long,
    capturedMediaEpoch: Long,
): PendingActivationMediaEpochPreservation? =
    survivingRoute
        ?.takeIf {
            previousAccountRef != null &&
                previousAccountRef != nextAccountRef &&
                currentMediaEpoch == capturedMediaEpoch + 1L
        }?.let { surviving ->
            PendingActivationMediaEpochPreservation(
                accountRef = surviving.accountRef,
                groupIdHex = surviving.groupIdHex,
                runtimeGeneration = runtimeGeneration,
                requestId = checkNotNull(surviving.open.notificationRouteTraceRequestId),
                expectedEpoch = currentMediaEpoch,
            )
        }

/**
 * One-shot activation handoff armed by [MainShellProcessState.chatsController] when an account
 * owner replacement keeps an early-opened notification route, allowing only that exact activation's
 * media-session epoch advance to preserve the controller.
 */
private data class PendingActivationMediaEpochPreservation(
    val accountRef: String,
    val groupIdHex: String,
    val runtimeGeneration: Int,
    val requestId: Long,
    val expectedEpoch: Long,
) {
    /** Whether [route] on [generation] matches this one-shot activation handoff. */
    fun matches(
        route: ShellRoute.Conversation,
        generation: Int,
    ): Boolean =
        generation == runtimeGeneration &&
            route.accountRef == accountRef &&
            route.groupIdHex.equals(groupIdHex, ignoreCase = true) &&
            route.open.notificationRouteTraceRequestId == requestId
}

/**
 * Returns the notification-pinned conversation currently retained by [stack] for [accountRef],
 * or null when no surviving early-open route matches.
 */
private fun survivingEarlyOpenConversation(
    stack: List<ShellRoute>,
    accountRef: String?,
): ShellRoute.Conversation? =
    accountRef?.let { ref ->
        conversationRoot(stack)?.takeIf {
            it.accountRef == ref &&
                it.open.pinnedAccountRef == ref &&
                it.open.notificationRouteTraceRequestId != null
        }
    }

/** Whether [key] belongs to the surviving early-opened [route] on [runtimeGeneration]. */
private fun matchesSurvivingConversation(
    key: ConversationControllerKey,
    route: ShellRoute.Conversation,
    runtimeGeneration: Int,
): Boolean =
    key.accountRef == route.accountRef &&
        key.runtimeGeneration == runtimeGeneration &&
        key.chatId.equals(route.groupIdHex, ignoreCase = true)

/**
 * Counts started shell Activities for the process-owned chat list, which otherwise stays visible to navigation and
 * keeps sorting, publishing and enriching rows on Main while the app is in the background. A finishing Activity can
 * stop after its replacement starts, so each host contributes its own transitions. Activity ON_START precedes window
 * attachment, so a started host flushes before its first composition.
 */
internal class ChatListHostStarts(
    private val apply: (Boolean) -> Unit,
) {
    private var startedHosts: Int? = null

    /** Null until a host registers, so a shell without an Activity host keeps publishing as before. */
    val anyStarted: Boolean?
        get() = startedHosts?.let { it > 0 }

    /** Observes [lifecycle] for its whole life; its ON_DESTROY reports a stop if one is still owed. */
    fun observe(lifecycle: Lifecycle) {
        var started = false
        if (startedHosts == null) {
            startedHosts = 0
            apply(false)
        }
        lifecycle.addObserver(
            LifecycleEventObserver { source, _ ->
                val now = source.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                if (now != started) {
                    started = now
                    val count = (startedHosts ?: 0) + if (now) 1 else -1
                    startedHosts = count
                    apply(count > 0)
                }
            },
        )
    }
}
