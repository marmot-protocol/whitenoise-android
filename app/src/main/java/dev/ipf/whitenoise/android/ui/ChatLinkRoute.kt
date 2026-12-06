package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ChatLink
import dev.ipf.whitenoise.android.core.ChatLinkDestination
import dev.ipf.whitenoise.android.core.ChatLinkParse
import dev.ipf.whitenoise.android.core.resolveChatLinkDestination
import dev.ipf.whitenoise.android.notifications.InboundRouteGenerations
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.ChoiceDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Opens a `marmot://` link tapped inside the app, and names the chats such links point at (#3658).
 *
 * Message text reaches this instead of the system so no other app can claim the tap, and it opens without
 * the external-link dialog because it only ever reaches the viewer's own chats or a profile sheet.
 */
internal class InAppLinkHandler(
    val open: (link: String) -> Unit,
    val chatTitle: (groupIdHex: String) -> String?,
)

internal val LocalInAppLinkHandler = staticCompositionLocalOf<InAppLinkHandler?> { null }

/**
 * The root's handler for links tapped inside the app (#3658). A chat link resolves through [lookups], so a newer tap or
 * route wins (#4186), and [showOutcome] shows its chooser or notice; an opened chat routes through [onOpen]. Nothing
 * opens while the app is locked, and an outcome that arrives after it locked is dropped.
 */
internal fun rootInAppLinkHandler(
    appState: WhiteNoiseAppState,
    lookups: InAppChatLinkLookups,
    showOutcome: (ChatLinkOutcome) -> Unit,
    onOpen: (NotificationTarget) -> Unit,
): InAppLinkHandler =
    InAppLinkHandler(
        open = open@{ link ->
            if (appState.appLock.screenVisible || appState.appLock.evaluationPending) return@open
            val chatLink = ChatLink.parse(link)
            if (chatLink == ChatLinkParse.NotChatLink) {
                // An opened profile is a newer navigation, so no older chat-link lookup may show its result after it.
                if (appState.presentProfilePayload(link)) lookups.supersede()
                return@open
            }
            lookups.launch(resolve = { resolveChatLinkOutcome(chatLink, appState) }) { outcome ->
                // The app may have locked while the accounts holding the chat were read.
                if (appState.appLock.screenVisible || appState.appLock.evaluationPending) return@launch
                showOutcome(outcome)
                (outcome as? ChatLinkOutcome.Open)?.let { onOpen(it.target) }
            }
        },
        chatTitle = { groupIdHex -> appState.activeAccountRef?.let { appState.chatTitle(it, groupIdHex) } },
    )

/**
 * A chat link held only by inactive signed-in accounts, waiting for the user to pick one. A link from another app
 * offers even a single holder here, so it cannot switch the active account silently.
 * [routeGeneration] is the inbound route generation the chooser was offered under (#4186).
 */
internal data class ChatLinkAccountChoice(
    val groupIdHex: String,
    val accountRefs: List<String>,
    val routeGeneration: Long = 0L,
)

/** What the app root does with an inbound `marmot://chat/<group-id>` link once it is resolved. */
internal sealed interface ChatLinkOutcome {
    data class Open(
        val target: NotificationTarget,
    ) : ChatLinkOutcome

    data class Choose(
        val choice: ChatLinkAccountChoice,
    ) : ChatLinkOutcome

    data class Notice(
        val messageRes: Int,
    ) : ChatLinkOutcome
}

/** The conversation target a chat link opens: the chat itself, with no message to land on. */
internal fun chatLinkTarget(
    accountRef: String,
    groupIdHex: String,
): NotificationTarget =
    NotificationTarget(
        accountRef = accountRef,
        groupIdHex = groupIdHex,
        messageIdHex = null,
        kind = NotificationTargetKind.MESSAGE,
    )

/**
 * Resolves a parsed inbound link as a chat link (#3658). Returns null when the payload is not a chat link, so the
 * caller keeps its profile-link handling. A malformed or unknown id never produces an [ChatLinkOutcome.Open].
 */
internal suspend fun resolveChatLinkOutcome(
    link: ChatLinkParse,
    appState: WhiteNoiseAppState,
    confirmAccountSwitch: Boolean = false,
): ChatLinkOutcome? =
    when (link) {
        ChatLinkParse.NotChatLink -> null
        ChatLinkParse.Malformed -> ChatLinkOutcome.Notice(R.string.chat_link_invalid)
        is ChatLinkParse.Valid ->
            chatLinkOutcome(
                link.groupIdHex,
                appState.accountsHoldingChat(link.groupIdHex),
                appState.activeAccountRef,
                confirmAccountSwitch,
            )
    }

/**
 * Maps the accounts holding a linked chat to what the root shows; null holders means the lookup failed. With
 * [confirmAccountSwitch], a chat held only by an inactive account asks before switching to it, so a link from another
 * app cannot change the active account silently.
 */
internal fun chatLinkOutcome(
    groupIdHex: String,
    holders: List<String>?,
    activeAccountRef: String?,
    confirmAccountSwitch: Boolean = false,
): ChatLinkOutcome {
    holders ?: return ChatLinkOutcome.Notice(R.string.error_try_again)
    return when (val destination = resolveChatLinkDestination(holders, activeAccountRef)) {
        ChatLinkDestination.NotFound -> ChatLinkOutcome.Notice(R.string.chat_link_not_found)
        is ChatLinkDestination.Open ->
            if (confirmAccountSwitch && destination.accountRef != activeAccountRef) {
                ChatLinkOutcome.Choose(ChatLinkAccountChoice(groupIdHex, listOf(destination.accountRef)))
            } else {
                ChatLinkOutcome.Open(chatLinkTarget(destination.accountRef, groupIdHex))
            }
        is ChatLinkDestination.Choose ->
            ChatLinkOutcome.Choose(ChatLinkAccountChoice(groupIdHex, destination.accountRefs))
    }
}

/**
 * Runs the chat lookups of links tapped inside the app, latest first (#4186). Each tap advances the shared
 * [generations] when it is accepted, so an older lookup, in-app or from another app, drops its result. A newer tap
 * also cancels an older in-app lookup, and a lookup that finishes after a notification tap or another route arrived
 * drops its result, so the newer navigation keeps the screen.
 */
internal class InAppChatLinkLookups(
    private val scope: CoroutineScope,
    private val generations: () -> InboundRouteGenerations?,
) {
    private var current: Job? = null

    /** Resolves one tapped link with [resolve] and hands a still-current outcome to [apply]. */
    fun launch(
        resolve: suspend () -> ChatLinkOutcome?,
        apply: (ChatLinkOutcome) -> Unit,
    ) {
        supersede()
        val startedAt = generations()?.routeGeneration
        current =
            scope.launch {
                val outcome = resolve()
                outcome.ifStillCurrent(generations(), startedAt)?.let(apply)
            }
    }

    /**
     * Records a newer navigation from inside the app: cancels the in-app lookup and advances [generations], so neither
     * it nor an older lookup of a link from another app applies its result.
     */
    fun supersede() {
        current?.cancel()
        generations()?.supersede()
    }
}

/** This choice, stamped with the route generation it is offered under so a newer route closes it (#4186). */
internal fun ChatLinkAccountChoice.offeredUnder(generations: InboundRouteGenerations?): ChatLinkAccountChoice =
    copy(routeGeneration = generations?.routeGeneration ?: 0L)

/** This outcome, unless a newer route or link advanced [generations] past [acceptedAt] while it resolved (#4186). */
internal fun ChatLinkOutcome?.ifStillCurrent(
    generations: InboundRouteGenerations?,
    acceptedAt: Long?,
): ChatLinkOutcome? = takeIf { generations?.routeGeneration == acceptedAt }

/**
 * Clears a pending chat-link account [choice] with [clear] once the inbound route generation has moved past the one
 * it was offered under (#4186). The generation is saved with the choice, so a chooser restored after recreation
 * closes when a newer route was accepted before the root first composed.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ChatLinkChoiceSupersededEffect(
    choice: ChatLinkAccountChoice?,
    routeGeneration: Long,
    clear: () -> Unit,
) {
    val currentClear by rememberUpdatedState(clear)
    LaunchedEffect(choice, routeGeneration) {
        if (choice != null && choice.routeGeneration != routeGeneration) currentClear()
    }
}

/** Keeps a pending account choice across activity recreation, after the link intent itself has been consumed. */
internal val ChatLinkAccountChoiceSaver: Saver<ChatLinkAccountChoice?, ArrayList<String>> =
    Saver(
        save = { choice ->
            choice?.let { arrayListOf(it.routeGeneration.toString(), it.groupIdHex).apply { addAll(it.accountRefs) } }
        },
        restore = { saved -> ChatLinkAccountChoice(saved[1], saved.drop(2), saved[0].toLong()) },
    )

/** Asks which account should open a chat that several signed-in accounts hold. */
@Suppress("FunctionNaming")
@Composable
internal fun ChatLinkAccountChooserDialog(
    choice: ChatLinkAccountChoice,
    accountLabel: (String) -> String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    ChoiceDialog(
        title = stringResource(R.string.chat_link_choose_account_title),
        values = choice.accountRefs,
        selected = null,
        label = accountLabel,
        onDismiss = onDismiss,
        onSelect = onSelect,
    )
}
