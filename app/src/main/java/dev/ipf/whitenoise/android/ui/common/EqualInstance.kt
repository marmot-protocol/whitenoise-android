package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/**
 * Returns the instance this call site returned last while [value] still equals it. A list or set parameter compares
 * by identity in a skipping composable, so a value rebuilt equal on every pass would otherwise re-run its readers.
 */
@Composable
internal fun <T> rememberEqualInstance(value: T): T {
    val last = remember { EqualInstanceSlot<T>() }
    return last.keep(value)
}

private class EqualInstanceSlot<T> {
    private var held = false
    private var value: Any? = null

    /** Returns the held value when it equals [next], otherwise holds and returns [next]. */
    @Suppress("UNCHECKED_CAST") // Only this slot writes [value], always with a T.
    fun keep(next: T): T {
        if (held && value == next) return value as T
        held = true
        value = next
        return next
    }
}
