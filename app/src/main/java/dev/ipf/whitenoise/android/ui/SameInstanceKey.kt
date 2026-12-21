package dev.ipf.whitenoise.android.ui

/**
 * A remember key equal only to a key for the same instance. The chat list rows are a [List], which the Compose
 * compiler treats as unstable, so a lambda capturing them is renewed whenever a new list instance arrives, even an
 * equal one; keying a holder on this keeps that renewal. A conversation timeline held in structural state is a new
 * instance only when its content changed, so keying on its instance skips hashing every message on each recomposition.
 */
internal class SameInstanceKey<T : Any>(
    val value: T,
) {
    override fun equals(other: Any?): Boolean = other is SameInstanceKey<*> && other.value === value

    override fun hashCode(): Int = System.identityHashCode(value)
}
