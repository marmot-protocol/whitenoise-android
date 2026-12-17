package dev.ipf.whitenoise.android.ui

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi

private enum class ReferenceScope(
    val includeProfileUris: Boolean,
) {
    VisibleMentions(false),
    VisibleProfiles(true),
    PromptProfiles(true),
    ;

    val visibleOnly: Boolean get() = this != PromptProfiles

    /** Limits display scans to rendered siblings and gives prompt scans the complete native list. */
    fun <T> siblings(items: List<T>): List<T> = if (visibleOnly) markdownVisibleSiblings(items) else items
}

/** Walks bounded inline containers without constructing any styled text. */
private fun collectReferenceBech32s(
    inlines: List<MarkdownInlineFfi>,
    out: MutableSet<String>,
    depth: Int,
    scope: ReferenceScope,
) {
    if (scope.visibleOnly && markdownInlineDepthExceeded(depth)) return
    scope.siblings(inlines).forEach { inline ->
        when (inline) {
            is MarkdownInlineFfi.NostrMention ->
                addReferenceBech32(inline.entity, out, profileOnly = scope.includeProfileUris)
            is MarkdownInlineFfi.NostrUri ->
                if (scope.includeProfileUris) addReferenceBech32(inline.entity, out, profileOnly = true)
            is MarkdownInlineFfi.Emph -> collectReferenceBech32s(inline.children, out, depth + 1, scope)
            is MarkdownInlineFfi.Strong -> collectReferenceBech32s(inline.children, out, depth + 1, scope)
            is MarkdownInlineFfi.Strikethrough ->
                collectReferenceBech32s(inline.children, out, depth + 1, scope)
            is MarkdownInlineFfi.Link -> collectReferenceBech32s(inline.children, out, depth + 1, scope)
            is MarkdownInlineFfi.Image -> collectReferenceBech32s(inline.alt, out, depth + 1, scope)
            else -> Unit
        }
    }
}

/** Filters hydration to profiles while retaining the legacy semantic collector's native mention set. */
private fun addReferenceBech32(
    entity: MarkdownNostrEntityFfi,
    out: MutableSet<String>,
    profileOnly: Boolean,
) {
    if (!profileOnly || entity.isProfileReference()) out += entity.bech32
}

/** Shares block, list, and table-area limits with the visible text projection. */
private fun collectBlockReferenceBech32s(
    blocks: List<MarkdownBlockFfi>,
    out: MutableSet<String>,
    depth: Int,
    scope: ReferenceScope,
) {
    if (scope.visibleOnly && markdownDepthExceeded(depth)) return
    scope.siblings(blocks).forEach { block ->
        when (block) {
            is MarkdownBlockFfi.Paragraph ->
                collectReferenceBech32s(block.inlines, out, depth = 0, scope)
            is MarkdownBlockFfi.Heading ->
                collectReferenceBech32s(block.inlines, out, depth = 0, scope)
            is MarkdownBlockFfi.BlockQuote ->
                collectBlockReferenceBech32s(block.blocks, out, depth + 1, scope)
            is MarkdownBlockFfi.ListBlock ->
                scope.siblings(block.items).forEach {
                    collectBlockReferenceBech32s(it.blocks, out, depth + 1, scope)
                }
            is MarkdownBlockFfi.Details ->
                if (scope.includeProfileUris) {
                    collectReferenceBech32s(block.summary, out, depth = 0, scope)
                    collectBlockReferenceBech32s(block.body, out, depth + 1, scope)
                }
            is MarkdownBlockFfi.Table -> collectTableReferenceBech32s(block, out, scope)
            else -> Unit
        }
    }
}

/** Display scans share the table-area budget. Prompt routing uses the full parsed table. */
private fun collectTableReferenceBech32s(
    table: MarkdownBlockFfi.Table,
    out: MutableSet<String>,
    scope: ReferenceScope,
) {
    val rows =
        if (scope.visibleOnly) {
            val visible = markdownVisibleTable(table.header, table.rows)
            listOf(visible.header.cells) + visible.rows.map { it.cells }
        } else {
            listOf(table.header) + table.rows
        }
    rows.forEach { row ->
        row.forEach { cell -> collectReferenceBech32s(cell.inlines, out, depth = 0, scope) }
    }
}

/** Collects each visible mention once before local name resolution. */
internal fun markdownDocumentMentionBech32s(document: MarkdownDocumentFfi): Set<String> =
    mutableSetOf<String>()
        .also { collectBlockReferenceBech32s(document.blocks, it, depth = 0, ReferenceScope.VisibleMentions) }

/** Includes parsed profile URIs for display hydration without broadening semantic mention detection. */
internal fun markdownInlineProfileReferenceBech32s(inlines: List<MarkdownInlineFfi>): Set<String> =
    mutableSetOf<String>()
        .also { collectReferenceBech32s(inlines, it, depth = 0, ReferenceScope.VisibleProfiles) }

/** Shares renderer visibility limits and deduplicates profile name requests for one projection. */
internal fun markdownDocumentProfileReferenceBech32s(document: MarkdownDocumentFfi): Set<String> =
    mutableSetOf<String>()
        .also { collectBlockReferenceBech32s(document.blocks, it, depth = 0, ReferenceScope.VisibleProfiles) }

/** Collects outbound profile tags from the depth-bounded native parser, including text beyond the renderer's window. */
internal fun markdownDocumentPromptProfileReferenceBech32s(document: MarkdownDocumentFfi): Set<String> =
    buildSet { collectBlockReferenceBech32s(document.blocks, this, depth = 0, ReferenceScope.PromptProfiles) }

/** Only native-parsed public-key entities can resolve to an in-app profile. */
internal fun MarkdownNostrEntityFfi.isProfileReference(): Boolean =
    when (hrp) {
        MarkdownNostrHrpFfi.NPUB, MarkdownNostrHrpFfi.NPROFILE -> true
        else -> false
    }
