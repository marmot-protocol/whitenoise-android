package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import dev.ipf.whitenoise.android.ui.common.LocalNativePageBody
import dev.ipf.whitenoise.android.ui.common.NativePageBody
import dev.ipf.whitenoise.android.ui.common.SurfaceMotion
import dev.ipf.whitenoise.android.ui.common.drawMeasuredPage
import dev.ipf.whitenoise.android.ui.common.drawNativePage
import dev.ipf.whitenoise.android.ui.common.measuredPageBounds
import dev.ipf.whitenoise.android.ui.common.motionBoundsOnScreen
import dev.ipf.whitenoise.android.ui.common.nativePageBodyPresence
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.settings.LocalSettingsCardMorph
import dev.ipf.whitenoise.android.ui.settings.SettingsCardMorph
import dev.ipf.whitenoise.android.ui.settings.SettingsContour

/** Replacement page only: its source is already disposed, so Back never reverses into it. */
@Composable
// Compose naming; measurement, drawing, and input retirement share one replacement-page lifetime.
@Suppress("FunctionNaming", "CyclomaticComplexMethod", "LongMethod")
internal fun ProfileGroupOpeningPage(
    origin: Rect?,
    owner: Any,
    sourceContour: SettingsContour? = null,
    content: @Composable () -> Unit,
) {
    val contourMorph =
        remember(owner, sourceContour) {
            sourceContour?.let {
                SettingsCardMorph(fullScreen = true)
            }
        }
    val nativeBody = remember(owner, origin) { NativePageBody() }
    val background = MaterialTheme.colorScheme.background
    val view = LocalView.current
    val motion = rememberSystemAnimationsEnabled()
    var host by remember(owner, origin) { mutableStateOf(Rect.Zero) }
    var retired by remember(owner, origin) { mutableStateOf(origin == null) }
    val progress = remember(owner, origin) { Animatable(if (motion && origin != null) 0f else 1f) }
    val animate = motion && !retired && !host.isEmpty
    LaunchedEffect(animate, host) {
        if (animate) {
            progress.animateTo(1f, SurfaceMotion.Open.spec())
        } else if (!motion || retired) {
            progress.snapTo(1f)
        }
    }
    val acceptsInput by remember(motion, retired, progress) {
        derivedStateOf {
            !motion ||
                retired ||
                progress.value >= 1f
        }
    }
    Box(
        Modifier
            .fillMaxSize()
            .onGloballyPositioned {
                val next = it.motionBoundsOnScreen(view)
                if ((!host.isEmpty && host != next) || !validProfileGroupOrigin(origin, next)) retired = true
                host = next
            }.drawWithContent {
                val value = progress.value
                val settled = value >= 1f || !motion || retired
                if (settled || origin == null) {
                    drawContent()
                } else {
                    drawProfileGroupOpening(origin, host, value, background, sourceContour, contourMorph, nativeBody)
                }
            }.then(if (acceptsInput) Modifier else Modifier.clearAndSetSemantics {})
            .onPreviewKeyEvent { !acceptsInput && it.key != Key.Back }
            .pointerInput(acceptsInput) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (!acceptsInput) event.changes.forEach { it.consume() }
                    }
                }
            },
    ) {
        CompositionLocalProvider(
            LocalNativePageBody provides nativeBody,
            LocalSettingsCardMorph provides contourMorph,
        ) {
            content()
        }
    }
}

@Suppress("LongParameterList")
private fun ContentDrawScope.drawProfileGroupOpening(
    origin: Rect,
    host: Rect,
    value: Float,
    background: Color,
    sourceContour: SettingsContour?,
    contourMorph: SettingsCardMorph?,
    nativeBody: NativePageBody,
) {
    // The previous route is disposed: cover the window even before measurement
    // and outside the expanding destination, using the active theme.
    drawRect(background)
    if (host.isEmpty) {
        // Wait for the real destination measurement; never flash a settled frame.
    } else if (sourceContour != null && contourMorph?.page != null) {
        with(contourMorph.page) { drawExternal(sourceContour, host, value, background) }
    } else {
        val bounds = measuredPageBounds(origin, host, value).translate(-host.topLeft)
        drawMeasuredPage(bounds, value, background)
        drawNativePage(
            nativeBody.nativeBounds?.translate(-host.topLeft),
            chrome = true,
            bodyPresence = nativePageBodyPresence(value, destination = true),
        )
    }
}

/** A clipped or stale launch control cannot define a trustworthy replacement transform. */
internal fun validProfileGroupOrigin(
    origin: Rect?,
    host: Rect,
): Boolean =
    origin != null &&
        !origin.isEmpty &&
        !host.isEmpty &&
        listOf(origin.left, origin.top, origin.right, origin.bottom, host.left, host.top, host.right, host.bottom)
            .all { it.isFinite() } &&
        origin.left >= host.left &&
        origin.top >= host.top &&
        origin.right <= host.right &&
        origin.bottom <= host.bottom
