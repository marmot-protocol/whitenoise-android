package dev.ipf.whitenoise.android.notifications

/** Resolved Android notification channel and its effective quiet state for one post pass. */
internal data class ResolvedPostChannel(
    val channelId: String,
    val quiet: Boolean,
)
