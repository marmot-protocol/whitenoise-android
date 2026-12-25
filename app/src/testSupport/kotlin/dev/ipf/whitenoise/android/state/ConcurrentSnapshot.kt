package dev.ipf.whitenoise.android.state

/**
 * Copies [source] while other threads may still remove from it.
 *
 * Kotlin's `toList()` reads the size first and, for a single element, then takes the first one. It throws
 * NoSuchElementException when that element leaves in between. This copy never asks for an element that is gone.
 */
internal fun <T> snapshotOf(source: Collection<T>): List<T> = ArrayList(source)
