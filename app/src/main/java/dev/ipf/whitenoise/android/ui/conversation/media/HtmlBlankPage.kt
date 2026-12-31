package dev.ipf.whitenoise.android.ui.conversation.media

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/** Elements a browser draws even when they are empty. */
private const val DRAWN_ALONE = "img,svg,hr,li,details,q"

/** A CSS declaration that gives an empty element a visible box, unless its value turns that off. */
private val paint =
    Regex(
        "(?i)(?<![\\w-])(?:-webkit-)?(?:background(?:-color|-image)?|" +
            "border(?!-(?:collapse|spacing|[a-z-]*radius))[a-z-]*|outline[a-z-]*|box-shadow|content)" +
            "\\s*:\\s*(?!(?:0|none|transparent|\"\"|'')\\s*(?:[;!]|$))\\S",
    )

/** One `tag`, `.class`, `#id` or `*` of a selector. */
private val selectorName = Regex("\\*|[.#]?[^\\s.#:>+~,*\\[\\]()\"'=/]+")

/**
 * A selector that may mean elements it does not name: by a nested `&`, an attribute, an escape or `:first-child`, or
 * because it is a step of an animation.
 */
private val unnamed = Regex("(?i)[&\\[\\\\]|(?:^|[\\s>+~,(]):(?!root)|(?:^|[\\s,/])(?:from|to|[\\d.]+%)\\s*(?:,|$)")

/** What draws on the page itself beyond its plain background color. */
private val pagePaint = Regex("(?i):(?:before|after)|gradient\\(")

/** Marks a name in [drawnNames] whose rule also draws when it means the page itself. */
private const val PAGE = "page "

/**
 * True when nothing of this page can be seen: no text, no picture and no element that its styles could draw, such as
 * the bars of a chart. A plain background color of the page itself does not count. In doubt the page counts as visible.
 */
internal fun Document.showsNothing(): Boolean {
    val body = body()
    if (body.hasText() || body.selectFirst(DRAWN_ALONE) != null) return false
    val drawn = drawnNames()
    val page = body.names() + "html" + "root"
    return page.none { PAGE + it in drawn } &&
        !pagePaint.containsMatchIn(body.attr("style")) &&
        body.allElements.drop(1).none { element -> element.names().any(drawn::contains) || element.paintsItself() }
}

/**
 * Every name in the selectors of rules that paint, and `*` for a rule that may mean any element. A plain scan, because
 * a file can hold thousands of selectors.
 */
private fun Document.drawnNames(): Set<String> =
    select("style")
        .flatMap { it.data().split('}') }
        .map { it.split('{') }
        // What follows a nested rule belongs to a selector further up.
        .flatMap { parts -> parts.zipWithNext() + ("&" to parts.first()) }
        .filter { (_, declarations) -> paint.containsMatchIn(declarations) }
        .flatMap { (selector, declarations) ->
            val named = selectorName.findAll(selector).map { it.value.lowercase() }.toList()
            val names = if (unnamed.containsMatchIn(selector)) named + "*" else named
            val onPage = pagePaint.containsMatchIn(selector) || pagePaint.containsMatchIn(declarations)
            if (onPage) names + names.map { PAGE + it } else names
        }.toSet()

private fun Element.names() = classNames().map { "." + it.lowercase() } + "#${id().lowercase()}" + normalName() + "*"

private fun Element.paintsItself() = paint.containsMatchIn(attr("style"))
