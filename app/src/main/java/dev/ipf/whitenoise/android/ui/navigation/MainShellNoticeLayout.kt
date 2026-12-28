package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.state.TransientNotice
import dev.ipf.whitenoise.android.ui.ShellTransientNoticeLayout
import dev.ipf.whitenoise.android.ui.common.ControlMorphSurface
import dev.ipf.whitenoise.android.ui.common.LocalFinishControlMorph
import dev.ipf.whitenoise.android.ui.common.MeasuredControlHandoffHost
import dev.ipf.whitenoise.android.ui.common.accountActionColors
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlHandoff
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.LocalShellPlaybackHost
import dev.ipf.whitenoise.android.ui.conversation.ShellPlaybackHost
import dev.ipf.whitenoise.android.ui.conversation.composer.ConversationDictationNotificationNotice
import dev.ipf.whitenoise.android.ui.conversation.composer.ConversationDictationPersistentControl
import dev.ipf.whitenoise.android.ui.qr.ProvideProfileQrTracking

/** The shell's single notice layout, using control ownership from this same navigation composition. */
@Composable
@Suppress("FunctionNaming", "LongParameterList", "LongMethod") // One shell layout owns notice and control slots.
internal fun MainShellNoticeLayout(
    notice: TransientNotice?,
    dictationController: ConversationDictationController,
    dictationComposerRoute: ConversationDictationComposerRoute,
    appLockScreenVisible: Boolean,
    persistentTopContent: @Composable () -> Unit = {},
    persistentTopContentConsumesStatusBars: Boolean = false,
    playbackHost: ShellPlaybackHost? = null,
    handoffOwner: Any? = null,
    handoffDestination: ComposerFabEndpoint? = null,
    content: @Composable (ConversationDictationControlOwner) -> Unit,
) {
    val dictationControlOwner =
        conversationDictationControlOwner(
            state = dictationController.state,
            route = dictationComposerRoute,
            appLockScreenVisible = appLockScreenVisible,
            recoveryHandedToComposer = dictationController.recoveryHandedToComposer,
        )
    val anchor = remember(handoffOwner, dictationController.state.sessionId) { FloatingDictationAnchor() }
    val launcherOrigin = remember(handoffOwner) { DictationLauncherOrigin() }
    val dictationDestination = dictationControlOwner.takeUnless { it == ConversationDictationControlOwner.Hidden }
    val dictationMotion =
        rememberMeasuredControlHandoff(
            handoffOwner to dictationController.state.sessionId to appLockScreenVisible,
            dictationDestination,
            morphSurface = true,
            followMovingTarget = true,
        )
    SideEffect {
        dictationDestination?.let { owner ->
            dictationMotion.reportSurface(
                owner,
                ControlMorphSurface(
                    Color.Transparent,
                    null,
                    0f,
                    0f,
                    if (owner == ConversationDictationControlOwner.Persistent) 1f else 0f,
                ),
            )
        }
    }
    val dictationMotionAllowed = rememberSystemAnimationsEnabled() && !appLockScreenVisible
    val persistentContainer =
        handoffDestination.takeIf { dictationDestination == ConversationDictationControlOwner.Persistent }
    val dictationRequest =
        remember(dictationMotion, dictationDestination, dictationMotionAllowed, persistentContainer) {
            // A rapid inline -> Chats -> another chat change restarts the existing command clock
            // from its current pixels alongside the new container motion. A settled floating owner
            // still follows the painted edge directly, without starting a second animation.
            dictationMotion.prepare(
                dictationDestination,
                dictationMotionAllowed,
                continueActiveMotion = persistentContainer != null,
                entranceOrigin =
                    launcherOrigin.takeEntrance(
                        sessionId = dictationController.state.sessionId,
                        eligible =
                            canUseDictationLauncherOrigin(
                                dictationMotionAllowed,
                                dictationDestination,
                                dictationController,
                                dictationComposerRoute,
                            ),
                    ),
            )
        }
    LaunchedEffect(dictationMotion, dictationRequest) { dictationMotion.animatePrepared(dictationRequest) }
    val handoff = rememberComposerFabHandoff(handoffOwner to appLockScreenVisible, handoffDestination)
    val shell: @Composable () -> Unit = {
        FloatingDictationLayout(
            anchor = anchor,
            content = {
                // Composer chrome bridges above the route body but below the one live dictation action set.
                MeasuredControlHandoffHost(
                    state = handoff,
                    destination = handoffDestination,
                    modifier = Modifier.composerFabPenDecoration(handoff),
                    allowed = !appLockScreenVisible && handoffDestination != null,
                ) {
                    ShellTransientNoticeLayout(
                        notice = notice,
                        persistentTopContent = persistentTopContent,
                        persistentTopContentConsumesStatusBars = persistentTopContentConsumesStatusBars,
                        content = { ProvideProfileQrTracking { content(dictationControlOwner) } },
                    )
                }
            },
            control = {
                DictationControlExit(
                    owner = dictationControlOwner,
                    state = dictationController.state,
                    facts = dictationController.controlFacts(dictationComposerRoute),
                    motionAllowed = dictationMotionAllowed,
                    morphActive = { dictationMotion.active },
                ) { renderedState, renderedFacts, exitModifier ->
                    // Only a floating capsule exits; Hidden here is that capsule's frozen final frame.
                    val capsuleOwner =
                        dictationControlOwner.takeUnless { it == ConversationDictationControlOwner.Hidden }
                            ?: ConversationDictationControlOwner.Persistent
                    ConversationDictationPersistentControl(
                        state = renderedState,
                        modifier =
                            exitModifier.graphicsLayer {
                                alpha =
                                    if (dictationMotion.entranceActive) {
                                        dictationMotion.renderedDecorationAlpha
                                    } else {
                                        1f
                                    }
                            },
                        controller = dictationController,
                        facts = renderedFacts,
                        embedded = capsuleOwner == ConversationDictationControlOwner.Composer,
                        movingChromeSize = {
                            dictationMotion.renderedBounds?.size.takeIf { dictationMotion.active }
                        },
                        chromeVisibility = {
                            if (dictationMotion.active) {
                                dictationMotion.renderedDecorationAlpha
                            } else if (capsuleOwner == ConversationDictationControlOwner.Persistent) {
                                1f
                            } else {
                                0f
                            }
                        },
                        actionColors =
                            if (capsuleOwner ==
                                ConversationDictationControlOwner.Composer
                            ) {
                                anchor.composerControlColors ?: accountActionColors(null)
                            } else {
                                accountActionColors(null)
                            },
                    )
                }
            },
            inlineControl = dictationControlOwner == ConversationDictationControlOwner.Composer,
            controlMotion = dictationMotion,
            composerFabMotion = handoff,
        )
    }
    CompositionLocalProvider(
        LocalShellPlaybackHost provides playbackHost,
        LocalFloatingDictationAnchor provides anchor,
        LocalShellDictationControls provides anchor,
        LocalDictationLauncherOrigin provides launcherOrigin,
        LocalDictationControlHandoff provides dictationMotion,
        LocalComposerFabHandoff provides handoff,
        LocalFinishControlMorph provides {
            handoff.finish()
            dictationMotion.finish()
        },
    ) {
        val showNotice =
            !appLockScreenVisible &&
                dictationController.hasDurableSession &&
                dictationController.completionControlsRequired
        DictationNoticeRegion(showNotice, shell)
    }
}

// Keep at least two thirds of a short window for the capture controls and the current destination.
private const val NOTICE_HEIGHT_DIVISOR = 3

/** Measure the capsule and actions together in the space left above the scrollable notification notice. */
@Composable
@Suppress("FunctionNaming")
internal fun DictationNoticeRegion(
    showNotice: Boolean,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) { content() }
        if (showNotice) {
            BoxWithConstraints {
                ConversationDictationNotificationNotice(
                    modifier = Modifier.heightIn(max = maxHeight / NOTICE_HEIGHT_DIVISOR).fadingVerticalScroll(),
                )
            }
        }
    }
}

/** Reads session route state only after the existing motion and persistent-owner exclusions pass. */
private fun canUseDictationLauncherOrigin(
    motionAllowed: Boolean,
    destination: ConversationDictationControlOwner?,
    controller: ConversationDictationController,
    route: ConversationDictationComposerRoute,
): Boolean =
    motionAllowed &&
        destination == ConversationDictationControlOwner.Persistent &&
        conversationDictationOriginComposerVisible(controller.state, route)

/** A composer reserves geometry only. The shell owns the single real dictation action set. */
internal val LocalShellDictationControls = staticCompositionLocalOf<FloatingDictationAnchor?> { null }
