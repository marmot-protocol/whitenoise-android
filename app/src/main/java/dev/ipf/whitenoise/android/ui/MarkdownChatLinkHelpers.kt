package dev.ipf.whitenoise.android.ui

import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.core.ChatLink
import dev.ipf.whitenoise.android.core.ChatLinkParse

/** Group ids of the chat links written out in [inlines], so the renderer can name chats the viewer is in. */
internal fun markdownInlineChatLinkGroupIds(inlines: List<MarkdownInlineFfi>): Set<String> =
    mutableSetOf<String>().also { collectChatLinkGroupIds(inlines, it, depth = 0) }

/** Recursively collects valid in-app chat link group ids from visible [inlines]. */
private fun collectChatLinkGroupIds(
    inlines: List<MarkdownInlineFfi>,
    out: MutableSet<String>,
    depth: Int,
) {
    if (markdownInlineDepthExceeded(depth)) return
    markdownVisibleSiblings(inlines).forEach { inline ->
        when (inline) {
            is MarkdownInlineFfi.Autolink ->
                (ChatLink.parse(inline.url) as? ChatLinkParse.Valid)?.let { out += it.groupIdHex }
            is MarkdownInlineFfi.Emph -> collectChatLinkGroupIds(inline.children, out, depth + 1)
            is MarkdownInlineFfi.Strong -> collectChatLinkGroupIds(inline.children, out, depth + 1)
            is MarkdownInlineFfi.Strikethrough -> collectChatLinkGroupIds(inline.children, out, depth + 1)
            else -> Unit
        }
    }
}
