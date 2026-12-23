package dev.ipf.whitenoise.android.media.editor

/**
 * Which inline attachment bodies a revisioned draft read loads. A file-backed body is never loaded, and an inline
 * attachment read without its body comes back empty and must be retained by identity, never saved as content.
 */
internal sealed interface InlineBodies {
    /** Whether the read loads the inline body of [attachmentId]. */
    fun includes(attachmentId: String): Boolean

    /** Every inline body, as reopening the composer needs. */
    data object All : InlineBodies {
        override fun includes(attachmentId: String): Boolean = true
    }

    /** No inline body, for writes and checks that need only the draft's text and attachment ids. */
    data object None : InlineBodies {
        override fun includes(attachmentId: String): Boolean = false
    }

    /** Only the bodies of [ids], for the attachments a mutation compares or a lookup returns. */
    data class Only(
        val ids: Set<String>,
    ) : InlineBodies {
        override fun includes(attachmentId: String): Boolean = attachmentId in ids
    }
}
