package dev.ipf.whitenoise.android.ui

import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi

/** Preserve the route under test in legacy projection fixtures. Verdict tests pass an explicit native result. */
private fun fixtureVerdict(url: String) =
    if (inAppMarkdownLink(url) != null || url.startsWith("nostr:")) {
        MarkdownLinkVerdictFfi.InApp(url)
    } else {
        MarkdownLinkVerdictFfi.External(url, null, emptyList())
    }

/** Builds a labeled link with an independently overridable native verdict. */
internal fun linkFixture(
    dest: String,
    title: String?,
    children: List<MarkdownInlineFfi>,
    classification: MarkdownLinkDestinationKindFfi,
    verdict: MarkdownLinkVerdictFfi = fixtureVerdict(dest),
) = MarkdownInlineFfi.Link(dest, title, children, classification, verdict)

/** Mirrors the normalized external destination in synthetic autolinks. */
internal fun autolinkFixture(
    url: String,
    kind: MarkdownAutolinkKindFfi,
    classification: MarkdownLinkDestinationKindFfi,
    verdict: MarkdownLinkVerdictFfi = fixtureVerdict(markdownAutolinkDestination(url, kind)),
) = MarkdownInlineFfi.Autolink(url, kind, classification, verdict)
