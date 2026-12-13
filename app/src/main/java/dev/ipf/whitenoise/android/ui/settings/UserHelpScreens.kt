package dev.ipf.whitenoise.android.ui.settings

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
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
import kotlinx.coroutines.launch

private enum class LearnTopic(
    @StringRes val title: Int,
    @StringRes val body: Int,
    @DrawableRes val artwork: Int,
    @StringRes val firstRunBody: Int = body,
) {
    Welcome(R.string.first_run_learn_title, R.string.first_run_learn_intro, R.drawable.ic_white_noise_mark),
    Invite(
        R.string.learn_share_title,
        R.string.learn_share_body,
        R.drawable.learn_share,
        R.string.first_run_learn_share,
    ),
    Connect(
        R.string.learn_find_title,
        R.string.learn_find_body,
        R.drawable.learn_connect,
        R.string.first_run_learn_find,
    ),
    Groups(
        R.string.learn_group_title,
        R.string.learn_group_body,
        R.drawable.learn_groups,
        R.string.first_run_learn_groups,
    ),
    Actions(
        R.string.learn_actions_title,
        R.string.learn_actions_body,
        R.drawable.learn_actions,
        R.string.first_run_learn_actions,
    ),
    Interop(R.string.learn_marmot_title, R.string.learn_marmot_body, R.drawable.learn_marmot),
}

@Suppress("FunctionNaming")
@Composable
internal fun LearnWhiteNoiseScreen(
    onBack: () -> Unit,
    onShareProfile: (() -> Unit)?,
) {
    val topics = if (onShareProfile == null) LearnTopic.entries else signedInTopics
    // A lazy pager drops offscreen pages from the activity snapshot. Keep practice changes for this tour.
    val practiceState = rememberSaveableStateHolder()
    val pager = rememberPagerState { topics.size }
    val scope = rememberCoroutineScope()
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
    ) {
        Column(Modifier.fillMaxSize()) {
            HorizontalPager(
                state = pager,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                userScrollEnabled = topics[pager.settledPage] != LearnTopic.Actions,
            ) { index ->
                val topic = topics[index]
                if (topic == LearnTopic.Actions) {
                    practiceState.SaveableStateProvider(topic.name) { LearnTopicPage(topic, onShareProfile) }
                } else {
                    LearnTopicPage(topic, onShareProfile)
                }
            }
            LearnWalkthroughFooter(
                topics = topics,
                currentTopic = topics[pager.currentPage],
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
}

private val signedInTopics = LearnTopic.entries.filterNot { it == LearnTopic.Welcome }

private val LightBackgroundArtwork =
    ColorFilter.colorMatrix(ColorMatrix().apply { setToScale(0.52f, 0.52f, 0.52f, 1f) })

@Suppress("FunctionNaming")
@Composable
private fun LearnTopicPage(
    topic: LearnTopic,
    onShareProfile: (() -> Unit)?,
) {
    val lightBackground = MaterialTheme.colorScheme.surfaceContainerLow.luminance() > 0.5f
    Column(
        Modifier
            .fillMaxSize()
            .fadingVerticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
    ) {
        Image(
            painter = painterResource(topic.artwork),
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
    }
}

@Suppress("FunctionNaming")
@Composable
private fun LearnWalkthroughFooter(
    topics: List<LearnTopic>,
    currentTopic: LearnTopic,
    onContinue: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().padding(start = 24.dp, top = 12.dp, end = 24.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            Modifier.align(Alignment.CenterHorizontally).clearAndSetSemantics { },
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            topics.forEach { item ->
                val colors = MaterialTheme.colorScheme
                val color = if (item == currentTopic) colors.primary else colors.outline
                val width = if (item == currentTopic) 16.dp else 6.dp
                Box(Modifier.size(width = width, height = 6.dp).background(color, CircleShape))
            }
        }
        key(currentTopic) {
            WhiteNoiseButton(onContinue, Modifier.fillMaxWidth()) {
                val label = if (currentTopic == topics.last()) R.string.done else R.string.next
                Text(stringResource(label))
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
