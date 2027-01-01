package dev.ipf.whitenoise.android.maestro

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.SettingLevel
import dev.ipf.whitenoise.android.state.settingChatParent
import dev.ipf.whitenoise.android.state.settingForChat
import dev.ipf.whitenoise.android.state.updateSettingInChat
import dev.ipf.whitenoise.android.translation.ComposerTranslationNotice
import dev.ipf.whitenoise.android.translation.ComposerTranslationPreview
import dev.ipf.whitenoise.android.translation.ComposerTranslationState
import dev.ipf.whitenoise.android.translation.LocalConversationTranslation
import dev.ipf.whitenoise.android.translation.MessageTranslationNotice
import dev.ipf.whitenoise.android.translation.MessageTranslationToggle
import dev.ipf.whitenoise.android.translation.MessageTranslationToggleSlotWidth
import dev.ipf.whitenoise.android.translation.ScopedTranslationSettingsPage
import dev.ipf.whitenoise.android.translation.TRANSLATION_ENABLED
import dev.ipf.whitenoise.android.translation.TRANSLATION_TARGET
import dev.ipf.whitenoise.android.translation.TranslationEngine
import dev.ipf.whitenoise.android.translation.TranslationEngineIdentity
import dev.ipf.whitenoise.android.translation.TranslationTrust
import dev.ipf.whitenoise.android.translation.recoveryNotice
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/** Actual translation UI/session; controlled local engine outputs do not claim Binder or installed language packs. */
@Composable
@Suppress("FunctionNaming")
internal fun MaestroTranslationPresentation(fixture: MaestroPresentationFixture) {
    if (fixture.scenario.startsWith("modal-translation-chat-")) {
        MaestroChatTranslationPresentation(fixture)
    } else if (fixture.scenario == "modal-translation-composer") {
        MaestroComposerTranslationPresentation(fixture)
    } else {
        MaestroMessageTranslationPresentation(fixture)
    }
}

/**
 * The Translate trigger is a fixture stand-in for the long-press menu item: the production action menu needs the
 * whole bubble, while the item only shows the production one-time notice on a fresh install (the default scenario)
 * and then calls `translateMessage` on the real session.
 */
@Composable
@Suppress("FunctionNaming")
private fun MaestroMessageTranslationPresentation(fixture: MaestroPresentationFixture) {
    val scope = rememberCoroutineScope()
    val state = remember(fixture) { MaestroMessageTranslationState(fixture, scope) }
    DisposableEffect(state) { onDispose { state.session.clear() } }
    val rendition = state.translated?.let { state.session.renditions[it] }
    LaunchedEffect(rendition) { state.verifyRendition(rendition) }
    CompositionLocalProvider(LocalConversationTranslation provides state.session) {
        Column {
            if (state.translated == null) {
                Button(onClick = state::requestTranslate, modifier = Modifier.testTag("translation.menu")) {
                    Text("Translate message")
                }
            }
            if (state.noticeOpen) {
                MessageTranslationNotice(onAccept = state::acceptNotice, onDismiss = state::dismissNotice)
            }
            MessageTranslationToggle(
                listOfNotNull(state.translated),
                Modifier.size(MessageTranslationToggleSlotWidth),
            )
            if (state.failure != null && state.session.failure != null) {
                Text(stringResource(recoveryNotice(state.session.failure)))
                Button(onClick = state::finishNotice) { Text("Finish notice check") }
            }
        }
    }
}

/**
 * The scoped Translation page saves for the fixture chat of the active account and stays open until Back.
 * The chosen option must reach exactly that chat's own choice. The inherit case
 * first saves On for the chat so Default has a choice to clear.
 */
@Composable
@Suppress("FunctionNaming")
private fun MaestroChatTranslationPresentation(fixture: MaestroPresentationFixture) {
    val appState = fixture.appState
    val account = checkNotNull(appState.activeAccountRef)
    val group = "fixture-translation-group"
    val key = TRANSLATION_ENABLED.key
    val baseline = remember { appState.settingForChat(key, group, account).explicitValue }
    var dismissed by remember { mutableStateOf(false) }
    // Default must clear a saved choice, so the inherit case starts from a chat that holds its own On.
    val clears = fixture.scenario.endsWith("-inherit")
    var seeded by remember { mutableStateOf(!clears) }
    DisposableEffect(account) { onDispose { appState.updateSettingInChat(key, group, baseline, account) } }
    if (!seeded) {
        LaunchedEffect(Unit) {
            appState.updateSettingInChat(key, group, true, account)
            withTimeout(CHAT_CHOICE_TIMEOUT_MS) {
                snapshotFlow { appState.settingForChat(key, group, account).explicitValue }.first { it == true }
            }
            seeded = true
        }
        return
    }
    if (dismissed) {
        LaunchedEffect(Unit) {
            val expected =
                when (fixture.scenario.substringAfterLast('-')) {
                    "on" -> true
                    "off" -> false
                    "inherit" -> null
                    else -> error("Unregistered translation choice")
                }
            // Saves land off the main thread; the chat's own choice must reach exactly the tapped option.
            withTimeout(CHAT_CHOICE_TIMEOUT_MS) {
                snapshotFlow { appState.settingForChat(key, group, account).explicitValue }.first { it == expected }
            }
            fixture.finish("override-verified")
        }
        return
    }
    val target = TRANSLATION_TARGET.key
    val onDismiss = { dismissed = true }
    ScopedTranslationSettingsPage(
        mode =
            ScopedSettingEditRequest(
                level = SettingLevel.Chat,
                explicit = appState.settingForChat(key, group, account).explicitValue,
                parent = appState.settingChatParent(key, account),
                onDismiss = onDismiss,
                onSelect = { appState.updateSettingInChat(key, group, it, account) },
            ),
        language =
            ScopedSettingEditRequest(
                level = SettingLevel.Chat,
                explicit = appState.settingForChat(target, group, account).explicitValue,
                parent = appState.settingChatParent(target, account),
                onDismiss = onDismiss,
                onSelect = { appState.updateSettingInChat(target, group, it, account) },
            ),
        languageTag = "translation.target",
        onDismiss = onDismiss,
    )
}

private const val CHAT_CHOICE_TIMEOUT_MS = 5_000L

private const val COMPOSER_FIXTURE_DRAFT = "Fixture source text"
private const val COMPOSER_FIXTURE_TRANSLATION = "Fixture translated text"

/**
 * Actual composer Translate line, its one-time privacy notice and its target dialog: the first turn-on asks for the
 * notice before any text reaches the engine, turning the mode on without a saved language opens the picker, and the
 * chosen language must yield exactly the controlled engine's text as Send's outgoing text.
 */
@Composable
@Suppress("FunctionNaming")
private fun MaestroComposerTranslationPresentation(fixture: MaestroPresentationFixture) {
    val scope = rememberCoroutineScope()
    val attempts = remember { mutableListOf<String>() }
    val state =
        remember(fixture) {
            val engine =
                object : TranslationEngine {
                    override val identity = TranslationEngineIdentity("fixture.local", "fixture", 1)
                    override val trust = TranslationTrust.LOCAL

                    /** Returns the fixed fixture translation without any engine I/O. */
                    override suspend fun translate(
                        text: String,
                        source: String,
                        target: String,
                    ): String {
                        check(text == COMPOSER_FIXTURE_DRAFT)
                        attempts += target
                        return COMPOSER_FIXTURE_TRANSLATION
                    }
                }
            ComposerTranslationState(
                scope = scope,
                engine = { engine },
                ownerCurrent = { true },
                initialTarget = null,
                onTargetSaved = { fixture.record("target-selected") },
                noticeAccepted = { false },
                onNoticeAccepted = {
                    check(attempts.isEmpty())
                    fixture.record("notice-accepted")
                },
            ).also { it.toggle() }
        }
    LaunchedEffect(state, state.active, state.target, state.epoch) { state.update(COMPOSER_FIXTURE_DRAFT) }
    val outgoing = state.outgoingFor(COMPOSER_FIXTURE_DRAFT)
    LaunchedEffect(outgoing) {
        if (outgoing == null) return@LaunchedEffect
        check(state.target == "ar" && attempts == listOf("ar") && outgoing == COMPOSER_FIXTURE_TRANSLATION)
        fixture.finish("translated")
    }
    ComposerTranslationNotice(state)
    if (state.active) ComposerTranslationPreview(state, COMPOSER_FIXTURE_DRAFT)
}
