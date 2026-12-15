package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.luminance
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
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail

/**
 * A tour screen: its hero, title, lead and rows. [openSetting] returns the action that opens a row's Settings page,
 * or null where that page is unavailable, so the row shows no chevron and does nothing.
 */
@Suppress("FunctionNaming")
@Composable
internal fun LearnScreenPage(
    screen: LearnScreen,
    openSetting: (SettingsDetail) -> (() -> Unit)? = { null },
) {
    Column(
        Modifier
            .fillMaxSize()
            .fadingVerticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
    ) {
        val artwork = screen.artwork
        if (artwork == null) LearnMessageDemo() else LearnArtwork(artwork, screen.mark)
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
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                screen.rows.forEach { row -> LearnRowLine(row, row.setting?.let(openSetting)) }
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

@Suppress("FunctionNaming")
@Composable
private fun LearnRowLine(
    row: LearnRow,
    openSetting: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val uriHandler = LocalUriHandler.current
    val openLink: (() -> Unit)? = row.url?.let { url -> { runCatching { uriHandler.openUri(url) } } }
    val open = openSetting ?: openLink
    val text =
        if (row.swipeToReply) {
            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            val swipe = stringResource(if (rtl) R.string.gestures_left else R.string.gestures_right)
            markedText(stringResource(row.text, swipe))
        } else {
            markedText(stringResource(row.text))
        }
    val clickLabel = stringResource(if (openSetting != null) R.string.learn_open_setting else R.string.learn_open_link)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .then(if (open != null) Modifier.clickable(onClickLabel = clickLabel, onClick = open) else Modifier)
            .heightIn(min = 48.dp)
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(
            painterResource(row.icon),
            contentDescription = null,
            modifier = Modifier.padding(top = 2.dp).size(22.dp),
            tint = colors.primary,
        )
        Text(
            text,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            color = colors.onSurfaceVariant,
        )
        if (open != null) {
            Icon(
                painterResource(if (openSetting != null) R.drawable.ic_chevron_right else R.drawable.ic_open_in_new),
                contentDescription = null,
                modifier = Modifier.align(Alignment.CenterVertically).size(20.dp),
                tint = colors.onSurfaceVariant,
            )
        }
    }
}

/**
 * Where the reader is: one progress segment per screen, the screen's position, the screen list and the next step,
 * which names the screen that follows or reads Done on the last one.
 */
@Suppress("FunctionNaming", "LongMethod")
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
        Row(
            Modifier.fillMaxWidth().height(4.dp).clearAndSetSemantics { },
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            repeat(count) { screen ->
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .clip(CircleShape)
                        .background(if (screen <= index) colors.primary else colors.outlineVariant),
                )
            }
        }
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
