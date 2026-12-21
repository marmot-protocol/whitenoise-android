package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.whitenoise.android.state.BUBBLE_COLORS
import dev.ipf.whitenoise.android.state.COMPOSER_TOOLBAR
import dev.ipf.whitenoise.android.state.HEADER_SHORTCUTS
import dev.ipf.whitenoise.android.state.LONG_MESSAGE_COLLAPSE
import dev.ipf.whitenoise.android.state.QUICK_REACTIONS
import dev.ipf.whitenoise.android.state.ScopedSettingSpec
import dev.ipf.whitenoise.android.state.TTS_AUTO_READ
import dev.ipf.whitenoise.android.state.WIDE_GROUP_MESSAGES

/** These preferences take effect on tap. Translation needs its privacy disclosure before a choice. */
private val chatSwitches = listOf(TTS_AUTO_READ, LONG_MESSAGE_COLLAPSE, WIDE_GROUP_MESSAGES)

/** Returns the typed switch preference for a row in either chat settings screen. */
internal val ScopedSettingSpec<*>.inlineBooleanSpec: ScopedSettingSpec<Boolean>?
    get() = chatSwitches.firstOrNull { it === this }

/** Scoped reading preferences after the combined Translation link. */
internal val chatReadingSpecs: List<ScopedSettingSpec<*>> =
    chatSwitches + BUBBLE_COLORS

/** Controls that change the chat header, composer or message actions. */
internal val chatControlSpecs: List<ScopedSettingSpec<*>> = listOf(HEADER_SHORTCUTS, COMPOSER_TOOLBAR, QUICK_REACTIONS)
