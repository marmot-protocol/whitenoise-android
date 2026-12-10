package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.ui.common.LocalNativePageBody
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeScope
import dev.ipf.whitenoise.android.ui.common.NativePageBody
import dev.ipf.whitenoise.android.ui.common.drawAtAlpha
import dev.ipf.whitenoise.android.ui.common.drawMeasuredPage
import dev.ipf.whitenoise.android.ui.common.drawNativePage
import dev.ipf.whitenoise.android.ui.common.measuredPageBounds
import dev.ipf.whitenoise.android.ui.common.motionBoundsOnScreen
import dev.ipf.whitenoise.android.ui.common.nativePageBodyPresence
import dev.ipf.whitenoise.android.ui.common.surfaceMorphCardAlpha
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.design.rememberPopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.settings.LocalSettingsCardMorph
import dev.ipf.whitenoise.android.ui.settings.SettingsCardMorph
import dev.ipf.whitenoise.android.ui.settings.SettingsContour

private const val MEASURED_DIALOG_CORNER_DP = 20
private const val MEASURED_DIALOG_CHROME_FADE_END = 0.35f

/** Opt-in page presentation; thumbnail viewers keep their existing gesture owner. No page is captured. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun MeasuredPlaybackDialog(
    origin: Rect?,
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    onSourceDismiss: (() -> Unit)? = onDismissRequest,
    ownerKey: Any? = LocalSettingsCardMorph.current,
    onDismissStart: () -> Unit = {},
    dismissEnabled: () -> Boolean = { true },
    sourceContour: SettingsContour? = null,
    penMotion: MeasuredPenDialogMotion? = null,
    noticeScope: ConversationNoticeDestination? = LocalTopNoticeScope.current,
    content: @Composable PopupSurfaceMotion.() -> Unit,
) {
    val contourMorph =
        remember(ownerKey, sourceContour) {
            sourceContour?.let { SettingsCardMorph(fullScreen = true) }
        }
    val nativeBody = remember(ownerKey, origin) { NativePageBody() }
    var host by remember(ownerKey) { mutableStateOf(Rect.Zero) }
    var geometryValid by remember(ownerKey, origin) { mutableStateOf(origin != null && !origin.isEmpty) }
    val wantsMeasured = origin != null || sourceContour != null || penMotion != null
    val penReady = rememberPenPresentationReady(ownerKey, penMotion, host)
    val surface =
        rememberPopupSurfaceMotion(
            true,
            onDismissRequest,
            ownerKey = ownerKey,
            onDismissStart = onDismissStart,
            dismissEnabled = dismissEnabled,
            presentationReady = !wantsMeasured || (!host.isEmpty && penReady),
        )
    if (!surface.visible) return
    PlaybackDialog(
        onDismissRequest = surface.dismiss,
        properties = properties,
        noticeScope = noticeScope,
        onSourceDismiss = onSourceDismiss,
        onSourceExit =
            onSourceDismiss?.let { dismiss ->
                { next ->
                    if (dismissEnabled()) {
                        onDismissStart()
                        surface.close {
                            dismiss()
                            next()
                        }
                    }
                }
            },
        rootModifier = {
            measuredDialogPageModifier(
                origin.takeIf { geometryValid },
                host,
                surface,
                nativeBody,
                sourceContour.takeIf { geometryValid },
                contourMorph,
                penMotion,
            ) { next ->
                // Once established, a moved/resized window retires the old launch rectangle.
                if (measuredOriginRetired(origin, host, next)) geometryValid = false
                host = next
            }
        },
    ) {
        CompositionLocalProvider(
            LocalNativePageBody provides nativeBody,
            LocalMeasuredPenDialog provides penMotion,
            LocalSettingsCardMorph provides (contourMorph ?: LocalSettingsCardMorph.current),
        ) { content(surface) }
    }
}

@Composable
private fun rememberPenPresentationReady(
    ownerKey: Any?,
    penMotion: MeasuredPenDialogMotion?,
    host: Rect,
): Boolean {
    var settled by remember(ownerKey, penMotion) { mutableStateOf(false) }
    val awaitingLanding = penMotion != null && !penMotion.hasLanding && !settled
    LaunchedEffect(ownerKey, penMotion, host, awaitingLanding) {
        if (awaitingLanding && !host.isEmpty) {
            withFrameNanos { }
            settled = true
        }
    }
    return penMotion == null || penMotion.hasLanding || settled
}

/** Coordinates are read inside the real Dialog window, rather than from the launching view. */
@Composable
@Suppress("LongParameterList")
private fun measuredDialogPageModifier(
    origin: Rect?,
    host: Rect,
    surface: PopupSurfaceMotion,
    nativeBody: NativePageBody,
    sourceContour: SettingsContour?,
    contourMorph: SettingsCardMorph?,
    penMotion: MeasuredPenDialogMotion?,
    onHost: (Rect) -> Unit,
): Modifier {
    val view = LocalView.current
    val background = androidx.compose.material3.MaterialTheme.colorScheme.background
    val placement = Modifier.onGloballyPositioned { onHost(it.motionBoundsOnScreen(view)) }
    if (penMotion != null) {
        val penHost = host.takeIf { measuredOriginUsable(origin, host) }
        return placement.measuredPenOutline(penMotion, penHost, surface).then(
            dev.ipf.whitenoise.android.ui.common.fullScreenSurfaceMotion(surface) {
                penHost?.let(penMotion::bubble) == null
            },
        )
    }
    return placement
        .drawWithContent {
            val externalContour = hasExternalContours(sourceContour, contourMorph, host)
            when {
                externalContour -> {
                    val page = checkNotNull(contourMorph?.page)
                    with(page) { drawExternal(checkNotNull(sourceContour), host, surface.presence.value, background) }
                }
                sourceContour != null || !measuredOriginUsable(origin, host) -> drawContent()
                else ->
                    drawMeasuredDialogContent(
                        checkNotNull(origin),
                        host,
                        surface.presence.value,
                        background,
                        nativeBody,
                    )
            }
        }.then(
            dev.ipf.whitenoise.android.ui.common.fullScreenSurfaceMotion(surface) {
                if (sourceContour != null) {
                    !hasExternalContours(sourceContour, contourMorph, host)
                } else {
                    !measuredOriginUsable(origin, host)
                }
            },
        )
}

private fun hasExternalContours(
    sourceContour: SettingsContour?,
    contourMorph: SettingsCardMorph?,
    host: Rect,
): Boolean =
    sourceContour != null &&
        !host.isEmpty &&
        !contourMorph?.page?.presentedContours(host, 1f).isNullOrEmpty()

private fun ContentDrawScope.drawMeasuredDialogContent(
    origin: Rect,
    host: Rect,
    presence: Float,
    background: Color,
    nativeBody: NativePageBody,
) {
    val clamped = presence.coerceIn(0f, 1f)
    if (clamped >= 1f) {
        drawContent()
        return
    }
    val bounds = measuredPageBounds(origin, host, clamped).translate(-host.topLeft)
    drawMeasuredPage(bounds, clamped, background)
    val body = nativeBody.nativeBounds?.translate(-host.topLeft)?.takeUnless { it.isEmpty }
    if (body != null) {
        val chromeAlpha = (clamped / MEASURED_DIALOG_CHROME_FADE_END).coerceIn(0f, 1f)
        drawNativePage(
            body,
            chrome = true,
            bodyPresence = nativePageBodyPresence(clamped, destination = true),
            chromeAlpha = chromeAlpha,
        )
    } else {
        val contentAlpha = surfaceMorphCardAlpha(clamped)
        if (contentAlpha > 0f) {
            val corner = CornerRadius(MEASURED_DIALOG_CORNER_DP.dp.toPx() * (1f - clamped))
            val path = Path().apply { addRoundRect(RoundRect(bounds, corner)) }
            clipPath(path) {
                drawAtAlpha(bounds, contentAlpha) { this@drawMeasuredDialogContent.drawContent() }
            }
        }
    }
}

/** The same geometry predicate governs both the measured draw and the fullscreen fallback. */
private fun measuredOriginUsable(
    origin: Rect?,
    host: Rect,
): Boolean {
    if (origin == null || origin.isEmpty || host.isEmpty) return false
    return origin.overlaps(host)
}

private fun measuredOriginRetired(
    origin: Rect?,
    previous: Rect,
    next: Rect,
): Boolean {
    val hostMoved = !previous.isEmpty && previous != next
    val originLost = origin == null || !origin.overlaps(next)
    return hostMoved || originLost
}
