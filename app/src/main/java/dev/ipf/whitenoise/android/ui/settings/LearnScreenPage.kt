package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.text.BidiFormatter
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.rememberTransientNoticeOf
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail

internal const val LEARN_PRACTICE_REPLY_TAG = "learn.practice.reply"
internal const val LEARN_PRACTICE_REACT_TAG = "learn.practice.react"
internal const val LEARN_PROGRESS_TAG = "learn.progress"

/** Identifies the contents of the given tour page in UI tests. */
internal fun learnPageTag(screen: LearnScreen) = "learn.page.${screen.name}"

private val PageVerticalPadding = 16.dp
private val PageSpacing = 16.dp
private val HeroMinHeight = 64.dp

/**
 * A tour screen: its hero, title, lead and rows. [openSetting] returns the action that opens a row's Settings page,
 * or null where that page is unavailable, so the row shows no chevron and does nothing. [onPractice] opens the
 * practice chat from the rows that teach its gestures.
 *
 * The hero gives up height before the text does, so the page fits without scrolling at ordinary sizes. It scrolls
 * only when the text alone, with the smallest hero, is taller than the page, such as at very large font scales.
 */
@Suppress("FunctionNaming")
@Composable
internal fun LearnScreenPage(
    screen: LearnScreen,
    openSetting: (SettingsDetail) -> (() -> Unit)? = { null },
    onPractice: () -> Unit = {},
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Measured in pixels, the same way the padding below is, so a page that fits never scrolls by a rounding.
        val padding = with(LocalDensity.current) { PageVerticalPadding.roundToPx() }
        val viewport = if (constraints.hasBoundedHeight) (constraints.maxHeight - padding * 2).coerceAtLeast(0) else 0
        Column(
            Modifier
                .fillMaxSize()
                .testTag(learnPageTag(screen))
                .fadingVerticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = PageVerticalPadding),
        ) {
            LearnHeroLayout(
                viewport = viewport,
                hero = { LearnArtwork(screen.artwork, screen.mark) },
                body = { LearnScreenBody(screen, openSetting, onPractice) },
            )
        }
    }
}

/**
 * Centers the hero above the body in a page [viewport] pixels tall. The body keeps its full height, and the hero
 * takes what is left, between [HeroMinHeight] and its own maximum. Taller content overflows into the scroll.
 */
@Suppress("FunctionNaming")
@Composable
private fun LearnHeroLayout(
    viewport: Int,
    hero: @Composable () -> Unit,
    body: @Composable () -> Unit,
) {
    Layout(contents = listOf(hero, body)) { (heroMeasurables, bodyMeasurables), constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0, maxHeight = Constraints.Infinity)
        val bodyPlaceable = bodyMeasurables.single().measure(loose)
        val gap = PageSpacing.roundToPx()
        val room = (viewport - bodyPlaceable.height - gap).coerceAtLeast(HeroMinHeight.roundToPx())
        val heroPlaceable = heroMeasurables.single().measure(loose.copy(maxHeight = room))
        val content = heroPlaceable.height + gap + bodyPlaceable.height
        val height = maxOf(content, viewport)
        layout(constraints.maxWidth, height) {
            val top = (height - content) / 2
            heroPlaceable.placeRelative((constraints.maxWidth - heroPlaceable.width) / 2, top)
            bodyPlaceable.placeRelative(0, top + heroPlaceable.height + gap)
        }
    }
}

/** Shows the lesson's heading and its lead or action rows. */
@Suppress("FunctionNaming")
@Composable
private fun LearnScreenBody(
    screen: LearnScreen,
    openSetting: (SettingsDetail) -> (() -> Unit)?,
    onPractice: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(PageSpacing),
    ) {
        Text(
            stringResource(screen.title),
            modifier = Modifier.semantics { heading() },
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.headlineMedium.copy(lineBreak = LineBreak.Heading),
        )
        val lead = screen.lead
        if (lead != null) {
            Text(
                markedText(stringResource(lead)),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyLarge.copy(lineBreak = LineBreak.Heading),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (screen.rows.isNotEmpty()) {
            Column(Modifier.fillMaxWidth()) {
                screen.rows.forEach { row ->
                    LearnRowLine(row, row.setting?.let(openSetting), onPractice.takeIf { row.practice })
                }
            }
        }
    }
}

private val LightBackgroundArtwork =
    ColorFilter.colorMatrix(ColorMatrix().apply { setToScale(0.52f, 0.52f, 0.52f, 1f) })

/** A screen's figurine artwork, dimmed on light backgrounds, or the White Noise mark in the text color. */
@Suppress("FunctionNaming")
@Composable
private fun LearnArtwork(
    @DrawableRes artwork: Int,
    mark: Boolean,
) {
    val lightBackground = MaterialTheme.colorScheme.surfaceContainerLow.luminance() > 0.5f
    Image(
        painter = painterResource(artwork),
        contentDescription = null,
        modifier = Modifier.fillMaxWidth().heightIn(max = if (mark) 112.dp else 200.dp),
        colorFilter =
            when {
                mark -> ColorFilter.tint(MaterialTheme.colorScheme.onSurface)
                lightBackground -> LightBackgroundArtwork
                else -> null
            },
    )
}

/** Text whose `<b>` spans are bold and in the primary text color. */
@Composable
private fun markedText(raw: String): AnnotatedString {
    val strong = MaterialTheme.colorScheme.onSurface
    val marked = AnnotatedString.fromHtml(raw)
    return buildAnnotatedString {
        append(marked)
        marked.spanStyles.forEach { addStyle(SpanStyle(color = strong), it.start, it.end) }
    }
}

/**
 * A row's action is, in order of preference, its practice chat, its Settings page or its web page. The leading icon
 * sits centered on the first line of text at any font scale, and the trailing icon names the kind of action.
 */
@Suppress("FunctionNaming")
@Composable
private fun LearnRowLine(
    row: LearnRow,
    openSetting: (() -> Unit)?,
    onPractice: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val uriHandler = LocalUriHandler.current
    val showLinkFailure = rememberTransientNoticeOf(R.string.learn_open_link_failed, TransientNoticeKind.Information)
    val openLink: (() -> Unit)? =
        row.url?.let { url ->
            { runCatching { uriHandler.openUri(url) }.onFailure { showLinkFailure() } }
        }
    val open = onPractice ?: openSetting ?: openLink
    val text = learnRowText(row)
    val (clickLabelRes, trailingIcon) = rowActionStyle(practice = onPractice != null, setting = openSetting != null)
    val clickLabel = stringResource(clickLabelRes)
    val tag = if (onPractice == null) null else practiceRowTag(row)
    val bodyStyle = MaterialTheme.typography.bodyLarge
    Row(
        Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .then(if (open != null) Modifier.clickable(onClickLabel = clickLabel, onClick = open) else Modifier)
            .then(if (tag != null) Modifier.testTag(tag) else Modifier)
            .heightIn(min = 48.dp)
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        LearnRowIcon(row.icon)
        Text(text, modifier = Modifier.weight(1f), style = bodyStyle, color = colors.onSurfaceVariant)
        if (open != null) {
            Icon(
                painterResource(trailingIcon),
                contentDescription = null,
                modifier = Modifier.align(Alignment.CenterVertically).size(20.dp),
                tint = colors.onSurfaceVariant,
            )
        }
    }
}

/** Centers the leading icon on the first text line, including when a larger font wraps the row. */
@Suppress("FunctionNaming")
@Composable
private fun LearnRowIcon(
    @DrawableRes icon: Int,
) {
    val firstLine =
        with(LocalDensity.current) {
            MaterialTheme.typography.bodyLarge.lineHeight
                .toDp()
        }
    Box(Modifier.height(firstLine), contentAlignment = Alignment.Center) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(22.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
    }
}

/** Formats the reply lesson with the default swipe direction and the localized Settings path. */
@Composable
private fun learnRowText(row: LearnRow): AnnotatedString {
    if (!row.swipeToReply) return markedText(stringResource(row.text))
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val swipe = stringResource(if (rtl) R.string.gestures_left else R.string.gestures_right)
    val settingsPath =
        listOf(
            stringResource(R.string.settings),
            stringResource(R.string.chats),
            stringResource(R.string.gestures_title),
        ).joinToString(" › ")
    val localizedPath = BidiFormatter.getInstance(rtl).unicodeWrap(settingsPath)
    return markedText(stringResource(row.text, swipe, localizedPath))
}

/** The click label and trailing icon for a row's action: practice, a Settings page or a web page. */
private fun rowActionStyle(
    practice: Boolean,
    setting: Boolean,
): Pair<Int, Int> =
    when {
        practice -> R.string.learn_try_it to R.drawable.ic_play_arrow
        setting -> R.string.learn_open_setting to R.drawable.ic_chevron_right
        else -> R.string.learn_open_link to R.drawable.ic_open_in_new
    }

// A quiet track: the filled part reads as position without competing with the next step button.
private const val PROGRESS_TRACK_ALPHA = 0.12f
private const val PROGRESS_FILL_ALPHA = 0.6f

/** Distinguishes the two supported ways to enter the same practice chat. */
private fun practiceRowTag(row: LearnRow) = if (row.swipeToReply) LEARN_PRACTICE_REPLY_TAG else LEARN_PRACTICE_REACT_TAG

/**
 * Where the reader is: a thin track filled to the reader's position, the position as text, the screen list and the
 * next step, which names the screen that follows or reads Done on the last one.
 */
@Suppress("FunctionNaming")
@Composable
internal fun LearnScreenFooter(
    index: Int,
    count: Int,
    nextTitle: String?,
    onShowScreens: () -> Unit,
    onContinue: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(start = 24.dp, top = 8.dp, end = 24.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LearnScreenProgress((index + 1f) / count.coerceAtLeast(1))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.learn_screen_position, index + 1, count),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
                color = colors.onSurfaceVariant,
            )
            TextButton(onShowScreens, Modifier.heightIn(min = 48.dp).testTag(LEARN_TOPICS_BUTTON_TAG)) {
                Icon(
                    painterResource(R.drawable.ic_menu_book),
                    contentDescription = null,
                    modifier = Modifier.padding(end = 8.dp).size(18.dp),
                )
                Text(stringResource(R.string.learn_all_topics))
            }
        }
        key(index) {
            WhiteNoiseButton(onContinue, Modifier.fillMaxWidth().testTag(LEARN_NEXT_BUTTON_TAG)) {
                Text(
                    if (nextTitle == null) {
                        stringResource(R.string.done)
                    } else {
                        stringResource(R.string.learn_next_chapter, nextTitle)
                    },
                )
            }
        }
    }
}

/** Draws the position quietly, with the adjacent text carrying the accessible progress value. */
@Suppress("FunctionNaming")
@Composable
private fun LearnScreenProgress(target: Float) {
    val progress by animateFloatAsState(target, label = "learnProgress")
    val onSurface = MaterialTheme.colorScheme.onSurface
    Box(
        Modifier
            .fillMaxWidth()
            .height(2.dp)
            .clip(CircleShape)
            .background(onSurface.copy(alpha = PROGRESS_TRACK_ALPHA))
            .testTag(LEARN_PROGRESS_TAG)
            .clearAndSetSemantics { },
    ) {
        Box(
            Modifier
                .fillMaxWidth(progress)
                .fillMaxHeight()
                .clip(CircleShape)
                .background(onSurface.copy(alpha = PROGRESS_FILL_ALPHA)),
        )
    }
}
