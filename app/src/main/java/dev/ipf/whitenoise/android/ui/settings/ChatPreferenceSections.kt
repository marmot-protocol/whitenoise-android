package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.whitenoise.android.state.BUBBLE_COLORS
import dev.ipf.whitenoise.android.state.COMPOSER_TOOLBAR
import dev.ipf.whitenoise.android.state.HEADER_SHORTCUTS
import dev.ipf.whitenoise.android.state.LONG_MESSAGE_COLLAPSE
import dev.ipf.whitenoise.android.state.QUICK_REACTIONS
import dev.ipf.whitenoise.android.state.ScopedSettingSpec
import dev.ipf.whitenoise.android.state.TTS_AUTO_READ
import dev.ipf.whitenoise.android.state.WIDE_GROUP_MESSAGES

/** Scoped reading preferences after the combined Translation link. */
internal val chatReadingSpecs: List<ScopedSettingSpec<*>> =
    listOf(TTS_AUTO_READ, LONG_MESSAGE_COLLAPSE, WIDE_GROUP_MESSAGES, BUBBLE_COLORS)

/** Controls that change the chat header, composer or message actions. */
internal val chatControlSpecs: List<ScopedSettingSpec<*>> = listOf(HEADER_SHORTCUTS, COMPOSER_TOOLBAR, QUICK_REACTIONS)
