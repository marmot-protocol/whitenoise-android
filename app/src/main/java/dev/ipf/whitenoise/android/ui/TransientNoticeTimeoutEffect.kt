package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalAccessibilityManager
import dev.ipf.whitenoise.android.state.TransientNotice
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

internal const val TRANSIENT_NOTICE_DURATION_MILLIS = 2_000L

/**
 * Clears [notice] once its time on screen is over. A notice that arrives while App Lock or another app hides this one
 * waits until [onScreen] holds, so its message is not lost. One already on screen keeps its time and never shows twice.
 */
@Composable
@Suppress("FunctionNaming")
internal fun TransientNoticeTimeoutEffect(
    notice: TransientNotice?,
    onScreen: Flow<Boolean>,
    onClear: (TransientNotice) -> Unit,
) {
    val accessibilityManager = LocalAccessibilityManager.current
    LaunchedEffect(notice, accessibilityManager) {
        if (notice == null || notice.kind == TransientNoticeKind.Partial) return@LaunchedEffect
        val timeout =
            accessibilityManager?.calculateRecommendedTimeoutMillis(
                TRANSIENT_NOTICE_DURATION_MILLIS,
                containsIcons = true,
                containsText = true,
            ) ?: TRANSIENT_NOTICE_DURATION_MILLIS
        onScreen.first { visible -> visible }
        delay(timeout)
        onClear(notice)
    }
}
