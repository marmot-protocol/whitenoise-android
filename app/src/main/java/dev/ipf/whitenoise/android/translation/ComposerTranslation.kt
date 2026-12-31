@file:Suppress("FunctionNaming") // Unit-returning Compose controls use the established PascalCase convention.

package dev.ipf.whitenoise.android.translation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslation
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslationChoice
import dev.ipf.whitenoise.android.audio.noteOriginTranslationChoiceInvalidated
import dev.ipf.whitenoise.android.state.ConversationUnsavedEdits
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One finished translation, valid only while the editor still holds exactly [source] and [target] is chosen. */
internal data class ComposerTranslationResult(
    val source: String,
    val target: String,
    val text: String,
)

/**
 * Transient translate-as-you-type state for one mounted account/group/runtime composer. Nothing here is
 * persisted except the chosen outgoing language. A translation changed by hand lives in [edits], in memory with
 * the chat's draft, so it outlasts this state when the app lock or leaving the chat takes the screen away. Every
 * request detects the source language, waits for typing to settle, replaces the previous request, and is dropped if
 * the editor, language or owner changed meanwhile.
 */
@Suppress("TooManyFunctions", "LongParameterList")
internal class ComposerTranslationState(
    private val scope: CoroutineScope,
    private val engine: suspend () -> TranslationEngine,
    private val ownerCurrent: () -> Boolean,
    initialTarget: String?,
    private val onTargetSaved: (String) -> Unit = {},
    private val settleMillis: Long = TYPING_SETTLE_MS,
    private val noticeAccepted: () -> Boolean = { true },
    private val onNoticeAccepted: () -> Unit = {},
    private val suggestedTarget: () -> String? = { null },
    private val onChoiceInvalidated: () -> Unit = {},
    private val edits: ConversationUnsavedEdits = ConversationUnsavedEdits(),
) {
    /** True while the translation line is shown and Send delivers only its current translation. */
    var active by mutableStateOf(edits.translation?.open == true)
        private set

    /** The translation the person changed by hand, which Send delivers in place of the engine's text. */
    val edit: ComposerTranslationEdit? get() = edits.translation?.takeIf { active }

    /** True while the one-time provider privacy notice waits for the person to accept or decline. */
    var consenting by mutableStateOf(false)
        private set

    /** Identifies the displayed consent request, including a reopen for the same provider. */
    var consentRequestId by mutableLongStateOf(0L)
        private set

    private var savedTarget = initialTarget?.takeIf(OfflineTranslatorLanguageCatalog::supportsTarget)

    /** The selected or suggested outgoing language for the current compose session. */
    var target by mutableStateOf(savedTarget ?: edit?.target)
        private set

    /** The latest translation, which Send may use only while it still matches the editor and target. */
    var result by mutableStateOf<ComposerTranslationResult?>(null)
        private set

    /** True from a request's start until its translation, failure or cancellation. */
    var pending by mutableStateOf(false)
        private set

    /** Why the latest request produced no translation, or null. */
    var failure by mutableStateOf<TranslationFailure?>(null)
        private set

    /** Bumped by every external reset so the composer asks for its current text again. */
    var epoch by mutableLongStateOf(0L)
        private set
    private var job: Job? = null
    private var generation = 0L

    /** Turns translate mode on or off; the first turn-on asks for the privacy notice instead of translating. */
    fun toggle() {
        when {
            active -> close()
            noticeAccepted() -> open()
            else -> {
                consentRequestId += 1
                consenting = true
            }
        }
    }

    /** Records the accepted notice once, then opens translate mode. */
    fun acceptNotice(expectedRequest: Long = consentRequestId) {
        if (!consenting || expectedRequest != consentRequestId) return
        consenting = false
        if (!ownerCurrent()) return
        onNoticeAccepted()
        open()
    }

    /** Leaves translate mode off; no text has been sent to the engine. */
    fun declineNotice(expectedRequest: Long = consentRequestId) {
        if (expectedRequest != consentRequestId) return
        consenting = false
    }

    /**
     * Leaves translate mode, for example when editing takes over the composer. An edited translation is set aside
     * until its draft changes. A close the person did not ask for leaves it open for the next composer of this chat.
     */
    fun close(userInitiated: Boolean = true) {
        consenting = false
        if (!active) return
        active = false
        if (userInitiated) {
            edits.translations.setOpen(false)
            onChoiceInvalidated()
        }
        invalidate()
    }

    /** Saves [code] as this chat's outgoing language and retranslates the current text. */
    fun selectTarget(code: String) {
        if (!OfflineTranslatorLanguageCatalog.supportsTarget(code) || code == savedTarget) return
        savedTarget = code
        onTargetSaved(code)
        if (code == target) return
        target = code
        if (active) onChoiceInvalidated()
        invalidate()
    }

    /** Drops pending work and any shown translation; the composer then requests its current text again. */
    fun invalidate() {
        cancelPreview()
        result = null
        epoch += 1
    }

    /**
     * Requests [text] once typing settles, unless the shown translation already matches it. An edited translation is
     * never replaced from here, and one set aside is dropped once its draft changes.
     */
    fun update(text: String) {
        // Any newer text replaces the previous request, including typing back to the text already translated.
        cancelPreview()
        val chosen = target
        edits.translations.dropSetAsideUnless(text)
        val translates = active && edit == null && text.isNotBlank()
        if (!translates || chosen == null) {
            result = null
        } else if (result?.let { it.source == text && it.target == chosen } != true) {
            pending = true
            val requestGeneration = generation
            job = scope.launch { perform(text, chosen, requestGeneration, settleMillis) }
        }
    }

    /**
     * Keeps [text] as the outgoing translation of the draft and language it was made for. The first change cancels
     * any request still running, so a late result cannot replace it.
     */
    fun changeTranslation(text: String) {
        val current = edit ?: result?.let { ComposerTranslationEdit(it.source, it.target, it.text) }
        if (!active || current == null || text == current.text) return
        cancelPreview()
        edits.changeTranslation(current.copy(text = text))
    }

    /** True while an edited translation belongs to another draft or language than [text] and the chosen one. */
    fun editOutdated(text: String): Boolean = edit?.matches(text, target) == false

    /** Accepts the edited translation as it stands for [text] and the chosen language. */
    fun keepEdit(text: String) {
        val current = edit ?: return
        val chosen = target ?: return
        cancelPreview()
        edits.changeTranslation(current.copy(source = text, target = chosen, retryFailure = null))
    }

    /** Translates [text] again. The edit it replaces stays until the new translation arrives, so a failure keeps it. */
    fun translateAgain(text: String) {
        val chosen = target
        if (!active || chosen == null) return
        cancelPreview()
        if (text.isBlank()) {
            edits.changeTranslation(null)
            return
        }
        pending = true
        val requestGeneration = generation
        job = scope.launch { perform(text, chosen, requestGeneration, settle = 0L) }
    }

    /**
     * What Send delivers for exactly [text]: the text itself outside translate mode, otherwise its current
     * translation, or null while that is missing, pending or stale. An edited translation goes out exactly as shown,
     * and nothing does while it is empty, outdated or a retry failed. A blank caption still lets an attachment go.
     */
    fun outgoingFor(text: String): String? {
        val edited = edit
        return when {
            !active -> text
            edited != null ->
                edited.text.takeIf {
                    !pending && edited.retryFailure == null && it.isNotBlank() && edited.matches(text, target)
                }
            text.isBlank() -> text
            else -> result?.takeIf { !pending && failure == null && it.source == text && it.target == target }?.text
        }
    }

    /** Captures the current choice for one dictation before its final text is available. */
    fun dictationTranslation(originCurrent: () -> Boolean): ConversationDictationTranslation? {
        if (!active) return null
        val chosen = target
        return ConversationDictationTranslation(
            choice = ConversationDictationTranslationChoice(chosen, edited = edit != null),
            currentEpoch = {
                epoch.takeIf { active && target == chosen && noticeAccepted() && ownerCurrent() && originCurrent() }
            },
            translate = { text -> chosen?.let { translateWithPrivacyGate(engine(), text, "", it) } },
        )
    }

    /** Turns translate mode on for an edit that came back after this state was created, such as a refused send's. */
    fun showReturnedEdit() {
        if (!active && edits.translation?.open == true) open()
    }

    /** Turns translate mode on and asks the composer for its current text. */
    private fun open() {
        edits.translations.setOpen(true)
        target =
            savedTarget
                ?: edits.translation?.target
                ?: suggestedTarget()?.takeIf(OfflineTranslatorLanguageCatalog::supportsTarget)
        active = true
        invalidate()
    }

    /** Stops the current request and forgets its failure; a shown result stays until the caller drops it. */
    fun cancelPreview() {
        generation += 1
        job?.cancel()
        job = null
        pending = false
        failure = null
    }

    /** True while [requestGeneration] is still the latest request and its chat still owns the composer. */
    private fun current(requestGeneration: Long) = requestGeneration == generation && ownerCurrent()

    /** Waits [settle], translates [text] into [chosen], and keeps the outcome only if still current. */
    private suspend fun perform(
        text: String,
        chosen: String,
        requestGeneration: Long,
        settle: Long,
    ) {
        try {
            delay(settle)
            if (!current(requestGeneration)) return
            val translated = translateWithPrivacyGate(engine(), text, "", chosen)
            if (current(requestGeneration)) {
                result = ComposerTranslationResult(text, chosen, translated)
                if (edits.translation != null) edits.changeTranslation(null)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: TranslationException) {
            if (current(requestGeneration)) failure = error.failure
        } catch (_: Exception) {
            if (current(requestGeneration)) failure = TranslationFailure.CONNECTION
        } finally {
            if (requestGeneration == generation) {
                val edited = edit
                val retryFailure = failure
                if (edited != null && retryFailure != null && edited.retryFailure != retryFailure) {
                    edits.changeTranslation(edited.copy(retryFailure = retryFailure))
                }
                pending = false
            }
        }
    }

    private companion object {
        const val TYPING_SETTLE_MS = 400L
    }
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
            )
        }
    LaunchedEffect(state, appState.appLock.screenVisible) { state.invalidate() }
    val editOpen by remember(edits) { derivedStateOf { edits.translation?.open == true } }
    LaunchedEffect(state, editOpen) { if (editOpen) state.showReturnedEdit() }
    TranslationOwnerResetEffect(state, onReset = state::invalidate, onDispose = { state.close(userInitiated = false) })
    return state
}

/** The one-time notice that Offline Translator may log text; nothing is translated until it is accepted. */
@Composable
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

/**
 * The top line: a compact language chip, then the text Send will deliver, which the person can change in place.
 * Changing it leaves the draft in the editor below as it is. [onFocused] runs when this text takes the cursor.
 */
@Composable
internal fun ComposerTranslationPreview(
    state: ComposerTranslationState,
    text: String,
    modifier: Modifier = Modifier,
    dictating: Boolean = false,
    onFocused: () -> Unit = {},
) {
    val context = LocalContext.current
    val choices = rememberTranslationLanguageChoices(allowDetection = false)
    var choosing by remember(state) { mutableStateOf(false) }
    val target = state.target
    LaunchedEffect(state, state.active, target, dictating) {
        if (!dictating && state.active && target == null) choosing = true
    }
    val title = stringResource(R.string.translation_target_language)
    ComposerTranslationBar(
        targetLabel = choices.label(target.orEmpty()),
        // A blank draft has nothing to send yet, so the line keeps showing where its translation will appear.
        outgoing = if (dictating) null else state.outgoingFor(text)?.takeIf(String::isNotBlank),
        pending = !dictating && state.pending,
        failure = (state.failure ?: state.edit?.retryFailure).takeUnless { dictating || state.pending },
        onChooseLanguage = { choosing = true },
        onRetry = state::invalidate,
        onOpenEngine = { openOfflineTranslator(context) },
        modifier = modifier,
        canChooseLanguage = !dictating,
        editing =
            ComposerTranslationEditing(
                text = state.edit?.text,
                outdated = state.editOutdated(text),
                enabled = !dictating,
                onChange = state::changeTranslation,
                onFocused = onFocused,
                onTranslateAgain = { state.translateAgain(text) },
                onKeep = { state.keepEdit(text) },
            ),
    )
    if (choosing && !dictating) {
        TranslationLanguagePickerSheet(
            title = title,
            choices = choices,
            selected = target,
            onDismiss = {
                choosing = false
                if (state.target == null) state.close()
            },
            onSelect = {
                state.selectTarget(it)
                choosing = false
            },
        )
    }
}

/** Stateless top line, so screenshots and previews can render every state without an engine. */
@Suppress("LongParameterList")
@Composable
internal fun ComposerTranslationBar(
    targetLabel: String,
    outgoing: String?,
    pending: Boolean,
    failure: TranslationFailure?,
    onChooseLanguage: () -> Unit,
    onRetry: () -> Unit,
    onOpenEngine: () -> Boolean,
    modifier: Modifier = Modifier,
    canChooseLanguage: Boolean = true,
    editing: ComposerTranslationEditing = ComposerTranslationEditing(),
) {
    Column(modifier.fillMaxWidth().testTag("composer.translation")) {
        // Top-aligned with no button frame, so the line starts as close to the composer edge as typed text does.
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                // Capped so a long language name cannot squeeze out the outgoing text.
                Modifier
                    .widthIn(max = LANGUAGE_SELECTOR_MAX_WIDTH)
                    .clickable(enabled = canChooseLanguage, role = Role.Button, onClick = onChooseLanguage)
                    .testTag("composer.translation.language"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    targetLabel,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (canChooseLanguage) {
                    Icon(
                        painterResource(R.drawable.ic_expand_more),
                        null,
                        Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            ComposerTranslationLine(outgoing, pending, failure, onRetry, editing, Modifier.weight(1f))
        }
        ComposerTranslationEditNotice(editing, pending, failure)
        failure?.takeIf(::needsEngine)?.let { OfflineTranslatorEngineAction(onOpen = onOpenEngine) }
    }
}

/** The outgoing text as an editable field, or while there is none its placeholder, progress or failure. */
@Suppress("LongParameterList")
@Composable
private fun ComposerTranslationLine(
    outgoing: String?,
    pending: Boolean,
    failure: TranslationFailure?,
    onRetry: () -> Unit,
    editing: ComposerTranslationEditing,
    modifier: Modifier,
) {
    Column(modifier.padding(end = 8.dp)) {
        // One call for the engine's text and for an edit of it, so the first change keeps the cursor and keyboard.
        val shown = editing.text ?: outgoing?.takeIf { failure == null }
        if (shown != null) {
            ComposerTranslationField(shown, sendable = outgoing != null, editing = editing)
        } else {
            ComposerTranslationContent(pending, failure, onRetry)
        }
    }
}

/** The line without any text to send: a progress or placeholder hint, or the failure, which retries when tapped. */
@Composable
private fun ComposerTranslationContent(
    pending: Boolean,
    failure: TranslationFailure?,
    onRetry: () -> Unit,
) {
    val lineModifier =
        Modifier
            .semantics { liveRegion = LiveRegionMode.Polite }
            .testTag("composer.translation.text")
    if (failure != null) {
        Text(
            stringResource(composerFailureResource(failure, rememberTranslationProvider())),
            modifier = lineModifier.clickable(onClick = onRetry),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
        )
    } else {
        Text(
            stringResource(
                if (pending) R.string.translation_loading else R.string.translation_composer_placeholder,
            ),
            modifier = lineModifier,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Composer status identifies the problem beside the relevant recovery action. */
internal fun composerFailureResource(
    failure: TranslationFailure,
    provider: TranslationProvider,
): Int =
    when (failure) {
        TranslationFailure.DETECTION -> R.string.translation_composer_detection_failed
        TranslationFailure.MISSING_ENGINE ->
            if (provider == TranslationProvider.OFFLINE_TRANSLATOR) {
                R.string.translation_composer_missing_engine
            } else {
                R.string.translation_install_perfect
            }
        else -> translationFailureResource(failure, provider)
    }

/** Failures that opening or updating Offline Translator can fix, unlike a dropped connection or bad text. */
private fun needsEngine(failure: TranslationFailure): Boolean =
    when (failure) {
        TranslationFailure.MISSING_ENGINE,
        TranslationFailure.UNVERIFIED_ENGINE,
        TranslationFailure.INCOMPATIBLE_ENGINE,
        TranslationFailure.SOURCE_MODEL,
        TranslationFailure.MODEL_MISSING,
        TranslationFailure.ENGINE,
        TranslationFailure.ENGINE_UPDATE_REQUIRED,
        -> true
        else -> false
    }

private val LANGUAGE_SELECTOR_MAX_WIDTH = 160.dp
