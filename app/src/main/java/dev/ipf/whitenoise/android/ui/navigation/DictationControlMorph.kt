package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.staticCompositionLocalOf

/** A composer reserves geometry only. The shell owns the single real dictation action set. */
internal val LocalShellDictationControls = staticCompositionLocalOf<FloatingDictationAnchor?> { null }
