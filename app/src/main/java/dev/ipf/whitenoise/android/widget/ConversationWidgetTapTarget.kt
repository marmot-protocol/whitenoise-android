package dev.ipf.whitenoise.android.widget

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.notifications.NotificationNavigation
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The main-screen intent a widget row tap starts. [runningState] supplies the app state, waiting for a cold process to
 * start, and the widget's saved choice is read only after that, so a widget reconfigured or removed meanwhile is
 * judged as it now stands. The chat goes along, with a tap token bound to its account, only while the device and App
 * Lock are unlocked, the choice still covers the account and the account and chat still exist. Otherwise the intent
 * opens the app root.
 */
internal suspend fun widgetTapIntent(
    context: Context,
    row: Intent,
    keyguard: KeyguardManager?,
    readTimeoutMs: Long = WIDGET_READ_TIMEOUT_MS,
    runningState: suspend () -> WhiteNoiseAppState?,
): Intent {
    val root =
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    val state = runningState()
    val request = state?.let { tapRequest(context, row) }
    if (state != null && request != null && canOpenWidget(request, state, keyguard)) {
        val generation = state.runtimeGeneration
        val resolvedGroupId = resolveNativeTargetGroupId(request, state, readTimeoutMs)
        if (resolvedGroupId != null && targetStillCurrent(context, request, state, keyguard, generation)) {
            val key = "widget:${request.widget}:${request.account}:$resolvedGroupId"
            NotificationNavigation.applyToIntent(
                root,
                NotificationTarget(request.account, resolvedGroupId, null, NotificationTargetKind.MESSAGE),
                key,
                NotificationTapTokens.create(context).tokenFor(key, request.account),
            )
        }
    }
    return root
}

/** The tapped [row]'s account and chat with its widget's saved choice, or null when either is missing. */
private suspend fun tapRequest(
    context: Context,
    row: Intent,
): WidgetTapRequest? {
    val account = row.getStringExtra("account").orEmpty()
    val group = row.getStringExtra("group").orEmpty()
    val widget = row.getIntExtra("widget", 0)
    val choice = ConversationWidgetConfiguration(context).read(widget)
    if (account.isEmpty() || group.isEmpty() || choice == null) return null
    return WidgetTapRequest(account, group, widget, choice)
}

/** True when the device and App Lock are unlocked and the widget's choice covers the tapped account. */
private fun canOpenWidget(
    request: WidgetTapRequest,
    state: WhiteNoiseAppState,
    keyguard: KeyguardManager?,
): Boolean {
    val configuredAccount = request.choice.allAccounts || request.account == request.choice.account
    return widgetUnlocked(state, keyguard) && configuredAccount
}

/**
 * Returns the verified group id (including an authenticated ReInit successor) when account and chat still exist.
 * While native start is still opening account workers, [groupDetails] waits for that lock, so the check keeps the
 * combined startup-plus-read budget instead of dropping to a single [readTimeoutMs].
 */
private suspend fun resolveNativeTargetGroupId(
    request: WidgetTapRequest,
    state: WhiteNoiseAppState,
    readTimeoutMs: Long = WIDGET_READ_TIMEOUT_MS,
): String? =
    try {
        // The check's own deadline yields null, an enclosing deadline or cancellation still propagates.
        val timeoutMs = if (state.nativeStart.isFinished()) readTimeoutMs else readTimeoutMs * 2
        withTimeoutOrNull(timeoutMs) {
            state.marmotIo {
                if (listAccounts().none { it.label == request.account && !it.signedOut }) {
                    null
                } else {
                    groupDetails(request.account, request.group).group.groupIdHex.takeIf { it.isNotBlank() }
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

/**
 * True when the runtime, the lock state and the widget's saved choice are all unchanged since the check and the
 * launcher still shows the widget. A removed widget's choice is cleared only later, off the broadcast thread, so the
 * choice alone would still match while that cleanup waits.
 */
private suspend fun targetStillCurrent(
    context: Context,
    request: WidgetTapRequest,
    state: WhiteNoiseAppState,
    keyguard: KeyguardManager?,
    generation: Int,
): Boolean {
    // Read first, so the placement, runtime and lock checks run after the read's suspension, right before the hand-off.
    val sameChoice = ConversationWidgetConfiguration(context).read(request.widget) == request.choice
    val placed = request.widget in placedWidgetIds(context)
    return sameChoice && placed && state.runtimeGeneration == generation && canOpenWidget(request, state, keyguard)
}

private data class WidgetTapRequest(
    val account: String,
    val group: String,
    val widget: Int,
    val choice: ConversationWidgetChoice,
)
