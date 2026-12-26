package dev.ipf.whitenoise.android.core

/**
 * Formats a count in its locale's plural form. Copies used as remember keys hold one that compares by value, so an
 * unchanged language keeps them equal.
 */
fun interface CountCopy {
    /** The localized text for [count]. */
    fun format(count: Int): String
}
