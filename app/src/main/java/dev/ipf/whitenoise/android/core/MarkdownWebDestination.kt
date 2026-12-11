package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi

/**
 * The destination of an MDK link, image or autolink that MDK labels `Web`, for code that fetches or lists it
 * instead of rendering a tap target; null for any other inline or label.
 */
internal fun MarkdownInlineFfi.webDestinationOrNull(): String? =
    when (this) {
        is MarkdownInlineFfi.Link -> dest.takeIf { classification == MarkdownLinkDestinationKindFfi.WEB }
        is MarkdownInlineFfi.Image -> dest.takeIf { classification == MarkdownLinkDestinationKindFfi.WEB }
        is MarkdownInlineFfi.Autolink -> url.takeIf { classification == MarkdownLinkDestinationKindFfi.WEB }
        else -> null
    }
