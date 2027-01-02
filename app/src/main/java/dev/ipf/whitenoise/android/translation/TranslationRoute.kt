package dev.ipf.whitenoise.android.translation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.noteOriginTranslationChoiceInvalidated
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationUnsavedEdits
import dev.ipf.whitenoise.android.state.TransientNotice
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val LocalTranslationPreferences = staticCompositionLocalOf<TranslationPreferences?> { null }

@Composable
internal fun rememberTranslationPreferences(): TranslationPreferences {
    val context = LocalContext.current
    return remember(context.applicationContext) { TranslationPreferences(context) }
}

/** Observe the current device provider while its settings or recovery are on screen. */
@Composable
internal fun rememberTranslationProvider(): TranslationProvider {
    val preferences = rememberTranslationPreferences()
    var provider by remember(preferences) { mutableStateOf(preferences.provider()) }
    DisposableEffect(preferences) {
        val stopObserving = preferences.observeProvider { provider = preferences.provider() }
        provider = preferences.provider()
        onDispose(stopObserving)
    }
    return provider
}

/**
 * The conversation's translation session for its account, group and runtime; it also observes the reply. Renditions
 * clear when this chat's effective automatic choice changes, not when another chat's or a source label does.
 */
@Composable
internal fun rememberConversationTranslation(
    appState: WhiteNoiseAppState,
    account: String?,
    controller: ConversationController,
    routeActive: Boolean,
): ConversationTranslationSession {
    val group = controller.group.groupIdHex
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val runtime = appState.runtimeGeneration
    val active by rememberUpdatedState(routeActive)
    val provider by rememberUpdatedState(rememberTranslationProvider())
    val preferences = rememberTranslationPreferences()
    val detector = IncomingLanguageDetector.shared(context.applicationContext.resources)
    val incoming =
        remember(account, group) { derivedStateOf { appState.translationChoiceForChat(account, group, provider) } }
    val session =
        remember(account, group, runtime) {
            ConversationTranslationSession(
                scope,
                { selectedTranslationEngine(context) },
                { active && account != null && appState.translationOwnerCurrent(account, runtime, lifecycle) },
                detectIncoming = { text -> withContext(Dispatchers.Default) { detector.detect(text) } },
                incomingChoice = { incoming.value },
                implicitTarget = { OfflineTranslatorLanguageCatalog.systemTarget(provider) },
                perfectDeadline = {
                    if (preferences.provider() == TranslationProvider.PERFECT_OFFLINE_TRANSLATOR) {
                        PerfectTranslationDeadline()
                    } else {
                        null
                    }
                },
            )
        }
    var ownedNotice by remember(session) { mutableStateOf<TransientNotice?>(null) }
    LaunchedEffect(session, incoming.value, routeActive, appState.appLock.screenVisible) { session.clear() }
    val failureNotice = session.failureNotice
    LaunchedEffect(session, failureNotice) {
        ownedNotice?.let { appState.clearTransientNotice(it) }
        ownedNotice = null
        if (failureNotice != null && account != null) {
            ownedNotice =
                appState.presentConversationTransient(
                    account,
                    group,
                    recoveryNotice(failureNotice.cause, TranslationPreferences(context).provider()),
                    kind = TransientNoticeKind.Information,
                )
        }
    }
    TranslationOwnerResetEffect(session, onReset = session::clear) {
        session.clear()
        ownedNotice?.let { appState.clearTransientNotice(it) }
    }
    TranslationObservationEffect(session, controller)
    return session
}

/**
 * The composer's translation owner for one chat. Like the conversation session, it clears on pause, resume,
 * app lock, runtime or account changes and engine package changes, so no late result reaches another chat. Only a
 * translation changed by hand stays, in [edits] of the same chat.
 */
@Composable
internal fun rememberComposerTranslation(
    appState: WhiteNoiseAppState,
    account: String?,
    group: String?,
    replyId: String? = null,
    edits: ConversationUnsavedEdits = remember(account, group) { ConversationUnsavedEdits() },
): ComposerTranslationState? {
    if (account.isNullOrBlank() || group.isNullOrBlank()) return null
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val preferences = rememberTranslationPreferences()
    val runtime = appState.runtimeGeneration
    val session by rememberUpdatedState(LocalConversationTranslation.current)
    SideEffect { session?.replyLanguage?.select(replyId) }
    val currentReplyId by rememberUpdatedState(replyId)
    val state =
        remember(account, group, runtime, edits) {
            ComposerTranslationState(
                scope = scope,
                engine = { selectedTranslationEngine(context) },
                ownerCurrent = { appState.translationOwnerCurrent(account, runtime, lifecycle) },
                initialTarget = preferences.outgoingTarget(account, group),
                onTargetSaved = { preferences.setOutgoingTarget(account, group, it) },
                noticeAccepted = preferences::providerNoticeAccepted,
                onNoticeAccepted = preferences::acceptProviderNotice,
                suggestedTarget = { session?.suggestedTarget(currentReplyId, provider = preferences.provider()) },
                onChoiceInvalidated = {
                    appState.initializedConversationDictation()?.noteOriginTranslationChoiceInvalidated(account, group)
                },
                edits = edits,
                selectedProvider = preferences::provider,
                providerInstallation = context::translationProviderInstallation,
                providerSelection = preferences::providerSelection,
                loadProviderInstallation = { provider ->
                    withContext(Dispatchers.IO) { context.translationProviderInstallation(provider) }
                },
            )
        }
    LaunchedEffect(state, appState.appLock.screenVisible) { state.invalidate() }
    val editOpen by remember(edits) { derivedStateOf { edits.translation?.open == true } }
    LaunchedEffect(state, editOpen) { if (editOpen) state.showReturnedEdit() }
    ComposerTranslationResetEffect(state)
    return state
}

/** The one-time notice that Offline Translator may log text; nothing is translated until it is accepted. */
@Composable
@Suppress("FunctionNaming")
internal fun ComposerTranslationNotice(state: ComposerTranslationState) {
    if (!state.consenting) return
    val request = state.consentRequestId
    ConfirmDialog(
        title = stringResource(R.string.translation_composer_toggle),
        message = stringResource(rememberTranslationProvider().disclosureResource()),
        confirmLabel = stringResource(R.string.accept),
        ownerKey = state to request,
        onConfirm = { state.acceptNotice(request) },
        onDismiss = { state.declineNotice(request) },
    )
}

/** Keeps the translation in step with the editor; the composer calls this while translate mode is shown. */
@Composable
@Suppress("FunctionNaming")
internal fun ComposerTranslationSync(
    state: ComposerTranslationState,
    text: String,
    dictating: Boolean,
) {
    val latest by rememberUpdatedState(text)
    LaunchedEffect(state, text, state.active, state.target, state.epoch, dictating) {
        if (dictating) state.cancelPreview() else state.update(latest)
    }
}

/** Recheck the mounted composer's provider installation on resume and package changes. */
@Composable
@Suppress("FunctionNaming")
internal fun ComposerTranslationResetEffect(state: ComposerTranslationState) {
    TranslationOwnerResetEffect(
        state,
        onReset = state::refreshProviderInstallation,
        onDispose = { state.close(userInitiated = false) },
        onProviderChanged = state::providerChanged,
    )
}

/** Whether translation work started for [account] in [runtime] may still change what is on screen. */
internal fun WhiteNoiseAppState.translationOwnerCurrent(
    account: String,
    runtime: Int,
    lifecycle: Lifecycle,
): Boolean =
    activeAccountRef == account &&
        runtimeGeneration == runtime &&
        accounts.any { it.label == account && it.signedOut != true } &&
        !isContactRefBeingCleared(account) &&
        !appLock.screenVisible &&
        !appLock.evaluationPending &&
        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

/**
 * Discards [owner]'s translation work when the screen pauses or resumes, a provider package changes, or the user
 * selects another provider. A callback from an earlier request cannot publish into the new session.
 */
@Composable
@Suppress("FunctionNaming")
internal fun TranslationOwnerResetEffect(
    owner: Any,
    onReset: () -> Unit,
    onProviderChanged: () -> Unit = onReset,
    onDispose: () -> Unit = onReset,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val reset by rememberUpdatedState(onReset)
    val providerChanged by rememberUpdatedState(onProviderChanged)
    DisposableEffect(owner, lifecycle, context) {
        val preferences = TranslationPreferences(context)
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_RESUME) reset()
            }
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    if (intent.data?.schemeSpecificPart == preferences.provider().packageName) reset()
                }
            }
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addDataScheme("package")
                TranslationProvider.entries.forEach {
                    addDataSchemeSpecificPart(it.packageName, android.os.PatternMatcher.PATTERN_LITERAL)
                }
            }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        lifecycle.addObserver(observer)
        val stopObservingProvider = preferences.observeProvider { providerChanged() }
        onDispose {
            stopObservingProvider()
            lifecycle.removeObserver(observer)
            context.unregisterReceiver(receiver)
            onDispose.invoke()
        }
    }
}
