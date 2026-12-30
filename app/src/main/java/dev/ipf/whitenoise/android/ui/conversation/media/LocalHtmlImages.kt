package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.core.HostSafety
import dev.ipf.whitenoise.android.ui.parsedOpenableMarkdownLink
import org.jsoup.nodes.Element
import java.net.URI
import java.util.Locale
import java.util.UUID

/** The most different pictures one page shows, embedded and linked together. */
internal const val HTML_PAGE_MAX_PICTURES = 64

/** A web origin that cannot exist and that the sender cannot guess, made anew for each opening. */
internal fun newHtmlPictureOrigin(): String = "https://${UUID.randomUUID().toString().replace("-", "")}.invalid"

/** What the reader left out of a page, so that its notice names nothing else. */
internal enum class HtmlOmission { Pictures, Styles, Content }

/** A picture on a website, which is only fetched after the user asks. [website] is the host its request goes to. */
internal data class LinkedHtmlPicture(
    val name: String,
    val url: String,
    val website: String,
)

/** The words inside a box that stands in for a picture. */
internal class HtmlPictureLabels(
    val notIncluded: String,
    val notDownloaded: String,
)

/** Decides which `<img>` of a page may show a picture, and gives each an address only the reader answers. */
internal class LocalHtmlImages(
    private val origin: String,
    private val lifted: Int,
) {
    /** Lifted pictures that a kept `<img>` shows. No other lifted picture is ever decoded or delivered. */
    val embedded = linkedSetOf<String>()

    /** Pictures on websites that a kept `<img>` shows, each address once. */
    val linked = linkedMapOf<String, LinkedHtmlPicture>()

    /** True once an `<img>` names a picture that can never be shown here. */
    var refused = false
        private set

    /** Gives [to] the address of the picture that [from] names, or none when the page may not show it. */
    fun admit(
        from: Element,
        to: Element,
    ) {
        val source = from.attr("src").trim()
        val name = if (isLifted(source)) embeddedName(source) else linkedName(source)
        if (name == null) refused = true else to.attr("src", "$origin/$name")
    }

    /** True for an address the lifter wrote, which must never be offered as a link or fetched. */
    fun isLifted(address: String): Boolean = address.contains(origin, ignoreCase = true)

    /** [text] as the sender wrote it, for a page that shows a picture's address as words. */
    fun readable(text: String): String {
        if (!isLifted(text)) return text
        return text.replace(Regex(Regex.escape(origin) + "/[0-9]+"), "data:image/...")
    }

    /** The name of a lifted picture that [source] addresses exactly, or null when there is none or the page is full. */
    private fun embeddedName(source: String): String? {
        val name = source.removePrefix("$origin/")
        val known = name.toIntOrNull()?.takeIf { it in 0 until lifted && it.toString() == name } != null
        return name.takeIf { known && (it in embedded || hasRoom()) }?.also(embedded::add)
    }

    /** The name for a website picture, the same one for the same address. Null when it may not be fetched. */
    private fun linkedName(source: String): String? {
        val (url, website) = fetchableHtmlPicture(source) ?: return null
        return linked[url]?.name
            ?: "w${linked.size}".takeIf { hasRoom() }?.also { linked[url] = LinkedHtmlPicture(it, url, website) }
    }

    /** True while the page may name another picture. */
    private fun hasRoom() = embedded.size + linked.size < HTML_PAGE_MAX_PICTURES
}

private const val MAX_PICTURE_URL = 2048

/** The canonical address and host of an HTTPS picture on a public website, or null when it may not be fetched. */
@Suppress("ReturnCount") // Each refusal is one rule.
internal fun fetchableHtmlPicture(source: String): Pair<String, String>? {
    if (source.length > MAX_PICTURE_URL || !source.startsWith("https://", ignoreCase = true)) return null
    val url = parsedOpenableMarkdownLink(source)?.destination?.substringBefore('#') ?: return null
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    val website = uri.host?.lowercase(Locale.ROOT) ?: return null
    if (uri.port != -1 && uri.port != HTTPS_PORT) return null
    // Naming a bare "com" would allow every website under it, so a website needs a dot inside its name.
    if ('.' !in website.trim('.') || website.endsWith('.')) return null
    return if (HostSafety.isPrivateOrLoopbackHost(website)) null else url to website
}

private const val HTTPS_PORT = 443

private val pictureEdge = Regex("[0-9]{1,4}%?")
private const val MAX_ALT = 1024

// Hints about loading or choosing between copies of the same picture. The reader needs none of them.
private val ignoredImageAttributes =
    setOf("srcset", "sizes", "loading", "decoding", "fetchpriority", "crossorigin", "referrerpolicy", "border")

/** Copies the attributes an `<img>` keeps. `src` was already decided by [LocalHtmlImages.admit]. */
internal fun copyImageAttribute(
    to: Element,
    key: String,
    value: String,
): Boolean =
    when (key) {
        "alt" -> {
            to.attr("alt", value.take(MAX_ALT).map { if (it.isISOControl()) ' ' else it }.joinToString(""))
            true
        }
        "width", "height" -> pictureEdge.matches(value.trim()).also { if (it) to.attr(key, value.trim()) }
        // A refused address is reported by its box, not as other content.
        "src" -> true
        else -> key in ignoredImageAttributes
    }

/**
 * The page the browser gets: an `<img>` stays only when its picture is in [pictures], and every other one becomes a
 * box with its alternative text. A linked picture named in [waiting] can still be downloaded, any other missing one is
 * reported as left out. Pictures are named as in [LocalHtmlDocument.embedded] and [LinkedHtmlPicture.name].
 */
internal fun LocalHtmlDocument.withPictures(
    pictures: Map<String, ReencodedPicture>,
    waiting: Set<String>,
    labels: HtmlPictureLabels,
): LocalHtmlDocument {
    val html =
        LocalHtmlPolicy.rewrite(html) { page ->
            for (image in page.select("img")) {
                val name = image.attr("src").removePrefix("$origin/")
                if (name in pictures) continue
                val box = Element("span").addClass("wn-picture").attr("dir", "auto")
                box.appendElement("b").text(if (name in waiting) labels.notDownloaded else labels.notIncluded)
                val alt = image.attr("alt").trim()
                if (alt.isNotEmpty()) box.appendText(" ").appendElement("bdi").text(alt)
                image.replaceWith(box)
            }
        }
    val missing = (embedded + linked.map { it.name }).any { it !in pictures && it !in waiting }
    return copy(
        html = html,
        omissions = if (missing) omissions + HtmlOmission.Pictures else omissions,
        pictures = pictures.mapKeys { (name, _) -> "$origin/$name" },
    )
}
