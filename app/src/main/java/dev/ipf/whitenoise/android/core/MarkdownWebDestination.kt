package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi

/**
 * The destination of an MDK link, image or autolink that MDK labels `Web`, for code that fetches or lists it
 * instead of rendering a tap target; null for any other inline or label.
 */
internal fun MarkdownInlineFfi.webDestinationOrNull(): String? =
    when (this) {
        is MarkdownInlineFfi.Link -> verdict.previewUrl(classification)
        is MarkdownInlineFfi.Image -> dest.takeIf { classification == MarkdownLinkDestinationKindFfi.WEB }
        is MarkdownInlineFfi.Autolink -> verdict.previewUrl(classification)
        else -> null
    }

/**
 * The native external web destination for comparing display locations only.
 * Keep using the verdict for confirmation and [webDestinationOrNull] for preview discovery.
 */
internal fun MarkdownInlineFfi.Link.classifiedWebDestination(): String? =
    (verdict as? MarkdownLinkVerdictFfi.External)
        ?.url
        ?.takeIf { classification == MarkdownLinkDestinationKindFfi.WEB }

/** Never extract or fetch the source of a blocked link, or bypass confirmation via a preview. */
private fun MarkdownLinkVerdictFfi.previewUrl(classification: MarkdownLinkDestinationKindFfi): String? =
    (this as? MarkdownLinkVerdictFfi.External)
        ?.takeIf { classification == MarkdownLinkDestinationKindFfi.WEB && it.confirmationReasons.isEmpty() }
        ?.url
