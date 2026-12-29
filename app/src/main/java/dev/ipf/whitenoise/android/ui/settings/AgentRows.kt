package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.lazy.LazyListScope

/** The rows a settings list starts with: [items] adds [count] of them. */
internal class AgentRows(
    val count: Int = 0,
    val items: LazyListScope.() -> Unit = {},
)
