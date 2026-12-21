package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.MarkdownLinkVerdictFfi

/** A visible web destination and the native disclosure for its tappable link. */
internal data class DiscoverableWebLink(
    val url: String,
    val verdict: MarkdownLinkVerdictFfi.External? = null,
)
