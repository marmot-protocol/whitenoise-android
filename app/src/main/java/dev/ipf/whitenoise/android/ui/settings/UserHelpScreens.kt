package dev.ipf.whitenoise.android.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.WhiteNoiseUrls
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import kotlinx.coroutines.launch

internal const val LEARN_TOPICS_BUTTON_TAG = "learn.topics"
internal const val LEARN_CLOSE_BUTTON_TAG = "learn.close"
internal const val LEARN_OPEN_SETTING_TAG = "learn.openSetting"
internal const val LEARN_NEXT_BUTTON_TAG = "learn.next"

/** Settings entry for the tour. Before setup, only pages that work without an account open from it. */
@Suppress("FunctionNaming")
@Composable
internal fun LearnWhiteNoiseRoute(
    onBack: () -> Unit,
    onDetailChange: (SettingsDetail) -> Unit,
) {
    val firstRun = LocalFirstRunSettings.current
    LearnWhiteNoiseScreen(
        onBack,
        onShareProfile = if (firstRun == null) ({ onDetailChange(SettingsDetail.ShareConnect) }) else null,
        openSetting = { target ->
            if (firstRun == null || firstRun.allows(target)) ({ onDetailChange(target) }) else null
        },
    )
}

/**
 * One tour through every topic. Next walks all of it in order, All topics jumps to any topic, and Close or
 * Android Back leaves from any page. Without [onShareProfile] the tour is the offline first-run version,
 * which starts with a welcome page. [openSetting] returns the action that opens a topic's Settings page, or
 * null where that page is unavailable.
 */
@Suppress("FunctionNaming", "LongMethod")
@Composable
internal fun LearnWhiteNoiseScreen(
    onBack: () -> Unit,
    onShareProfile: (() -> Unit)?,
    openSetting: (SettingsDetail) -> (() -> Unit)? = { null },
) {
    val topics = learnTopics(firstRun = onShareProfile == null)
    // A lazy pager drops offscreen pages from the activity snapshot. Keep practice changes for this tour.
    val practiceState = rememberSaveableStateHolder()
    val pager = rememberPagerState { topics.size }
    val scope = rememberCoroutineScope()
    var seen by rememberSaveable(stateSaver = SeenTopicsSaver) { mutableStateOf(emptySet<LearnTopic>()) }
    var showTopics by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(pager.settledPage) { seen = seen + topics[pager.settledPage] }
    val goBack: () -> Unit = {
        if (pager.currentPage == 0) onBack() else scope.launch { pager.animateScrollToPage(pager.currentPage - 1) }
    }
    BackHandler(onBack = onBack)
    val tourTitle = stringResource(R.string.learn_white_noise)
    SettingsScaffold(
        title = tourTitle,
        titleContent = {},
        modifier = Modifier.semantics { paneTitle = tourTitle },
        onBack = goBack,
        topBarActions = {
            IconButton(onClick = onBack, modifier = Modifier.testTag(LEARN_CLOSE_BUTTON_TAG)) {
                Icon(painterResource(R.drawable.ic_close), stringResource(R.string.learn_close_tour))
            }
        },
    ) {
        Column(Modifier.fillMaxSize()) {
            HorizontalPager(
                state = pager,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                userScrollEnabled = topics[pager.settledPage] != LearnTopic.Actions,
            ) { index ->
                val topic = topics[index]
                val open = topic.setting?.let(openSetting)
                if (topic == LearnTopic.Actions) {
                    practiceState.SaveableStateProvider(topic.name) { LearnTopicPage(topic, onShareProfile, open) }
                } else {
                    LearnTopicPage(topic, onShareProfile, open)
                }
            }
            LearnWalkthroughFooter(
                topics = topics,
                pager = pager,
                onShowTopics = { showTopics = true },
                onContinue = {
                    if (pager.currentPage == topics.lastIndex) {
                        onBack()
                    } else {
                        scope.launch { pager.animateScrollToPage(pager.currentPage + 1) }
                    }
                },
            )
        }
    }
    if (showTopics) {
        LearnTopicsSheet(
            topics = topics,
            current = topics[pager.currentPage],
            seen = seen,
            onDismiss = { showTopics = false },
            onSelect = { topic ->
                showTopics = false
                scope.launch { pager.scrollToPage(topics.indexOf(topic)) }
            },
        )
    }
}

private val SeenTopicsSaver =
    Saver<Set<LearnTopic>, ArrayList<String>>(
        save = { seen -> ArrayList(seen.map { it.name }) },
        restore = { names ->
            names.mapNotNullTo(mutableSetOf()) { name -> LearnTopic.entries.find { it.name == name } }
        },
    )

private val LightBackgroundArtwork =
    ColorFilter.colorMatrix(ColorMatrix().apply { setToScale(0.52f, 0.52f, 0.52f, 1f) })

@Suppress("FunctionNaming", "LongMethod")
@Composable
private fun LearnTopicPage(
    topic: LearnTopic,
    onShareProfile: (() -> Unit)?,
    onOpenSetting: (() -> Unit)?,
) {
    Column(
        Modifier
            .fillMaxSize()
            .fadingVerticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
    ) {
        LearnTopicArt(topic)
        Text(
            stringResource(topic.title),
            modifier = Modifier.semantics { heading() },
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.headlineMedium.copy(lineBreak = LineBreak.Heading),
        )
        val body = if (onShareProfile == null) topic.firstRunBody else topic.body
        Text(
            if (topic == LearnTopic.Actions) {
                val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
                val swipe = stringResource(if (rtl) R.string.gestures_left else R.string.gestures_right)
                stringResource(body, swipe)
            } else {
                stringResource(body)
            },
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyLarge.copy(lineBreak = LineBreak.Heading),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (topic == LearnTopic.Actions) LearnMessageDemo()
        if (topic == LearnTopic.Invite && onShareProfile != null) {
            OutlinedButton(onShareProfile, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.learn_open_share))
            }
        }
        if (topic == LearnTopic.Interop) LearnMarmotLink()
        if (onOpenSetting != null) {
            OutlinedButton(
                onOpenSetting,
                Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(LEARN_OPEN_SETTING_TAG),
            ) {
                Text(stringResource(R.string.learn_open_setting))
            }
        }
    }
}

/** The topic's artwork, or its feature icon in a ring when it has none; the topic list uses the same icon. */
@Suppress("FunctionNaming")
@Composable
private fun LearnTopicArt(topic: LearnTopic) {
    val artwork = topic.artwork
    if (artwork == null) {
        Box(
            Modifier
                .size(96.dp)
                .border(BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(topic.icon),
                contentDescription = null,
                modifier = Modifier.size(44.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        return
    }
    val lightBackground = MaterialTheme.colorScheme.surfaceContainerLow.luminance() > 0.5f
    Image(
        painter = painterResource(artwork),
        contentDescription = null,
        modifier =
            Modifier.fillMaxWidth().heightIn(
                max =
                    when (topic) {
                        LearnTopic.Actions -> 104.dp
                        LearnTopic.Welcome -> 120.dp
                        else -> 220.dp
                    },
            ),
        colorFilter =
            when {
                topic == LearnTopic.Welcome -> ColorFilter.tint(MaterialTheme.colorScheme.onSurface)
                lightBackground -> LightBackgroundArtwork
                else -> null
            },
    )
}

/**
 * Where the reader is: one progress segment per chapter, the chapter and topic position, the topic list and
 * the next step. The last topic of a chapter names the chapter that follows.
 */
@Suppress("FunctionNaming", "LongMethod")
@Composable
private fun LearnWalkthroughFooter(
    topics: List<LearnTopic>,
    pager: PagerState,
    onShowTopics: () -> Unit,
    onContinue: () -> Unit,
) {
    val index = pager.currentPage
    val current = topics[index]
    val chapterTopics = topics.filter { it.chapter == current.chapter }
    val showTopicsLabel = stringResource(R.string.learn_all_topics)
    Column(
        Modifier.fillMaxWidth().padding(start = 24.dp, top = 8.dp, end = 24.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LearnChapterProgress(topics, index)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(
                    R.string.learn_position,
                    stringResource(current.chapter.title),
                    chapterTopics.indexOf(current) + 1,
                    chapterTopics.size,
                ),
                modifier =
                    Modifier
                        .weight(1f)
                        .clip(MaterialTheme.shapes.small)
                        .clickable(onClickLabel = showTopicsLabel, onClick = onShowTopics)
                        .heightIn(min = 48.dp)
                        .padding(vertical = 12.dp),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onShowTopics, Modifier.heightIn(min = 48.dp).testTag(LEARN_TOPICS_BUTTON_TAG)) {
                Icon(
                    painterResource(R.drawable.ic_menu_book),
                    contentDescription = null,
                    modifier = Modifier.padding(end = 8.dp).size(18.dp),
                )
                Text(showTopicsLabel)
            }
        }
        key(current) {
            WhiteNoiseButton(onContinue, Modifier.fillMaxWidth().testTag(LEARN_NEXT_BUTTON_TAG)) {
                val next = topics.getOrNull(index + 1)
                Text(
                    when {
                        next == null -> stringResource(R.string.done)
                        next.chapter != current.chapter ->
                            stringResource(R.string.learn_next_chapter, stringResource(next.chapter.title))
                        else -> stringResource(R.string.next)
                    },
                )
            }
        }
    }
}

/** One segment per chapter, as wide as its share of topics, filled up to the current topic. */
@Suppress("FunctionNaming")
@Composable
private fun LearnChapterProgress(
    topics: List<LearnTopic>,
    index: Int,
) {
    val colors = MaterialTheme.colorScheme
    val chapters = topics.groupBy { it.chapter }
    Row(
        Modifier.fillMaxWidth().height(4.dp).clearAndSetSemantics { },
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        var start = 0
        chapters.values.forEach { chapterTopics ->
            val done = (index - start + 1).coerceIn(0, chapterTopics.size)
            start += chapterTopics.size
            Row(
                Modifier
                    .weight(chapterTopics.size.toFloat())
                    .fillMaxSize()
                    .clip(CircleShape)
                    .background(colors.outlineVariant),
            ) {
                if (done > 0) {
                    Box(
                        Modifier
                            .weight(done.toFloat())
                            .fillMaxSize()
                            .background(colors.primary),
                    )
                }
                if (done < chapterTopics.size) Box(Modifier.weight((chapterTopics.size - done).toFloat()))
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun LearnMarmotLink() {
    val uriHandler = LocalUriHandler.current
    var openFailed by rememberSaveable { mutableStateOf(false) }
    OutlinedButton(
        onClick = {
            openFailed = runCatching { uriHandler.openUri(WhiteNoiseUrls.MARMOT_APPS) }.isFailure
        },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    ) {
        Text(stringResource(R.string.learn_marmot_link))
    }
    if (openFailed) Text(stringResource(R.string.learn_marmot_link_failed), color = MaterialTheme.colorScheme.error)
}
