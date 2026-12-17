package dev.ipf.whitenoise.android.state

/** No-op [DraftPersistence] for tests that keep drafts in memory or ignore persistence. */
internal object NoOpDraftPersistence : DraftPersistence {
    override fun read(): Map<String, String> = emptyMap()

    override fun write(
        key: String,
        value: String?,
    ) = Unit
}

/**
 * In-memory [DraftPersistence] backed by a map, with an optional [onWrite] hook for write-ordering
 * and reentrancy tests.
 */
internal class InMemoryDraftPersistence(
    private val onWrite: ((key: String, value: String?) -> Unit)? = null,
) : DraftPersistence {
    private val values = mutableMapOf<String, String>()

    override fun read(): Map<String, String> = values.toMap()

    override fun write(
        key: String,
        value: String?,
    ) {
        if (value == null) values.remove(key) else values[key] = value
        onWrite?.invoke(key, value)
    }

    fun snapshot(): Map<String, String> = values.toMap()

    fun isEmpty(): Boolean = values.isEmpty()
}
