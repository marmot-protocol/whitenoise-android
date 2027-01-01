package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.core.HostSafety
import dev.ipf.whitenoise.android.ui.parsedOpenableMarkdownLink
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import java.net.URI
import java.util.Locale
import java.util.UUID

/** The most different pictures one page shows, embedded and linked together. */
internal const val HTML_PAGE_MAX_PICTURES = 64

/** A web origin that cannot exist and that the sender cannot guess, made anew for each opening. */
internal fun newHtmlPictureOrigin(): String = "https://${UUID.randomUUID().toString().replace("-", "")}.invalid"

/** A picture on a website, which is only fetched after the user asks. [website] is the host its request goes to. */
internal data class LinkedHtmlPicture(
    val name: String,
    val url: String,
    val website: String,
)

/** What a screen reader says for the button that stands in for a picture. */
internal class HtmlPictureLabels(
    val download: String,
    val retry: String,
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

    /**
     * Gives [to] the address of the picture that [from] names, or none when the page may not show it. A website picture
     * too small to see only tells its sender that the page was opened, so it goes without a trace.
     */
    fun admit(
        from: Element,
        to: Element,
    ) {
        val source = from.attr("src").trim()
        if (!isLifted(source) && (isTiny(from.attr("width")) || isTiny(from.attr("height")))) {
            return to.remove()
        }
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

private val leadingNumber = Regex("([0-9]+(?:\\.[0-9]*)?)(%?)")

/** True when a browser reads the width or height [edge] as less than two pixels. A share of the page may be small. */
private fun isTiny(edge: String): Boolean {
    val (number, percent) = leadingNumber.matchAt(edge.trim(), 0)?.destructured ?: return false
    return number.toDouble() < if (percent.isEmpty()) 2.0 else Double.MIN_VALUE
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

/** Before the name of a picture, the link that downloads it. Only this app writes it: a sender's links are numbered. */
internal const val HTML_PICTURES_LINK = "wn-document-link:pictures/"

/**
 * The page the browser gets: an `<img>` stays only when its picture is in [pictures]. One that is [waiting] becomes a
 * button with its description, which offers another try when it is in [tried]. Any other one leaves only the sender's
 * description of it. Pictures are named as in [LocalHtmlDocument.embedded] and [LinkedHtmlPicture.name].
 */
internal fun LocalHtmlDocument.withPictures(
    pictures: Map<String, ReencodedPicture>,
    waiting: Set<String>,
    tried: Set<String>,
    labels: HtmlPictureLabels,
): LocalHtmlDocument {
    val html =
        LocalHtmlPolicy.rewrite(html) { page ->
            for (image in page.select("img")) {
                val name = image.attr("src").removePrefix("$origin/")
                val alt = image.attr("alt").trim()
                when {
                    name in pictures -> Unit
                    name in waiting -> {
                        val again = name in tried
                        val icon = if (again) HtmlPictureIcon.Retry else HtmlPictureIcon.Download
                        image.becomeButton(name, icon, if (again) labels.retry else labels.download, alt)
                    }
                    else -> image.replaceWith(alone(alt))
                }
            }
        }
    return copy(html = html, pictures = pictures.mapKeys { (name, _) -> "$origin/$name" })
}

/** This page with only the descriptions on its download buttons, each in the same place and size as with the button. */
internal fun LocalHtmlDocument.withoutButtons(): LocalHtmlDocument =
    copy(
        html =
            LocalHtmlPolicy.rewrite(html) { page ->
                for (button in page.select("a[href^=$HTML_PICTURES_LINK]")) {
                    button.attr("style", button.attr("style") + ";border-color:transparent")
                    button.select("svg").attr("style", "visibility:hidden")
                }
            },
    )

/** The description [alt] as text. The spaces keep it apart from the words beside the picture. */
private fun alone(alt: String) = TextNode(" $alt ")

/**
 * Puts a button in the place of this image, called [name]. Links cannot nest, so inside one it goes in front and leaves
 * the words.
 */
private fun Element.becomeButton(
    name: String,
    icon: HtmlPictureIcon,
    label: String,
    alt: String,
) {
    val link = closest("a")
    val button = pictureBox(icon, label, if (link == null) alt else "")
    button.attr("href", HTML_PICTURES_LINK + name)
    button.attr("aria-label", if (alt.isEmpty()) label else "$label, $alt")
    reservedSpace(attr("width"), attr("height"))?.let { button.attr("style", it) }
    if (link == null) return replaceWith(button)
    link.before(button)
    replaceWith(alone(alt))
}

/**
 * Styles a button to fill the space its picture will take, so nothing on the page moves when that arrives. Null when
 * the sender did not give both edges in pixels, or gave a picture smaller than a button.
 */
private fun reservedSpace(
    width: String,
    height: String,
): String? {
    val across = width.toIntOrNull()?.takeIf { it >= MIN_RESERVED_WIDTH } ?: return null
    val down = height.toIntOrNull()?.takeIf { it >= MIN_RESERVED_HEIGHT } ?: return null
    // Without a baseline of its own, the button stands on the line exactly like a picture.
    return "width:${across}px;aspect-ratio:$across/$down;justify-content:center;contain:layout"
}

private const val MIN_RESERVED_WIDTH = 96
private const val MIN_RESERVED_HEIGHT = 50

/** The width and height of the area an icon is drawn in. */
private const val ICON_EDGE = 960

/** A download button with an [icon] and the description [alt] of the picture it stands for. */
private fun pictureBox(
    icon: HtmlPictureIcon,
    label: String,
    alt: String,
): Element {
    val box = Element("a").addClass("wn-picture").attr("dir", "auto")
    val area = "0 ${icon.top} $ICON_EDGE $ICON_EDGE"
    val drawing = "<svg viewBox=\"$area\" role=\"img\"><path d=\"${icon.path}\"></path></svg>"
    box.append(drawing).selectFirst("svg")?.attr("aria-label", label)
    if (alt.isNotEmpty()) box.appendElement("bdi").text(alt)
    return box
}

/** The app's own ic_download and ic_refresh. [top] is the upper edge of the area a path is drawn in. */
private enum class HtmlPictureIcon(
    val top: Int,
    val path: String,
) {
    Download(
        -ICON_EDGE,
        "M480,-320L280,-520L336,-578L440,-474L440,-800L520,-800L520,-474L624,-578L680,-520L480,-320Z" +
            "M240,-160Q207,-160 183.5,-183.5Q160,-207 160,-240L160,-360L240,-360L240,-240L720,-240L720,-360" +
            "L800,-360L800,-240Q800,-207 776.5,-183.5Q753,-160 720,-160L240,-160Z",
    ),
    Retry(
        0,
        "M480,800Q346,800 253,707Q160,614 160,480Q160,346 253,253Q346,160 480,160Q549,160 612,188.5" +
            "Q675,217 720,270L720,200Q720,183 731.5,171.5Q743,160 760,160Q777,160 788.5,171.5Q800,183 800,200" +
            "L800,400Q800,417 788.5,428.5Q777,440 760,440L560,440Q543,440 531.5,428.5Q520,417 520,400" +
            "Q520,383 531.5,371.5Q543,360 560,360L688,360Q656,304 600.5,272Q545,240 480,240Q380,240 310,310" +
            "Q240,380 240,480Q240,580 310,650Q380,720 480,720Q548,720 604.5,685.5Q661,651 692,593" +
            "Q700,579 714.5,573.5Q729,568 744,573Q760,578 767,594Q774,610 766,624Q725,704 649,752" +
            "Q573,800 480,800Z",
    ),
}
