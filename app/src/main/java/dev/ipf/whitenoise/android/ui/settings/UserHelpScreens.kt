package dev.ipf.whitenoise.android.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import kotlinx.coroutines.launch

internal const val LEARN_TOPICS_BUTTON_TAG = "learn.topics"
internal const val LEARN_CLOSE_BUTTON_TAG = "learn.close"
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
        openSetting = { target ->
            if (firstRun == null || firstRun.allows(target)) ({ onDetailChange(target) }) else null
        },
    )
}

/**
 * The tour: one page per [LearnScreen], from the welcome to Keep exploring. Next walks it in order, All topics
 * jumps to any screen, and Close or Android Back leaves from any page. [openSetting] returns the action that opens
 * a row's Settings page, or null where that page is unavailable, such as in the first-run tour.
 */
@Suppress("FunctionNaming", "LongMethod")
@Composable
internal fun LearnWhiteNoiseScreen(
    onBack: () -> Unit,
    openSetting: (SettingsDetail) -> (() -> Unit)? = { null },
) {
    val screens = LearnScreen.entries
    // A lazy pager drops offscreen pages from the activity snapshot. Keep practice changes for this tour.
    val practiceState = rememberSaveableStateHolder()
    val pager = rememberPagerState { screens.size }
    val scope = rememberCoroutineScope()
    var seen by rememberSaveable(stateSaver = SeenScreensSaver) { mutableStateOf(emptySet<LearnScreen>()) }
    var showScreens by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(pager.settledPage) { seen = seen + screens[pager.settledPage] }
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
                // Swipes on the practice chat reply to its messages, so that page only moves with the buttons.
                userScrollEnabled = screens[pager.settledPage] != LearnScreen.Reply,
            ) { index ->
                val screen = screens[index]
                if (screen == LearnScreen.Reply) {
                    practiceState.SaveableStateProvider(screen.name) { LearnScreenPage(screen, openSetting) }
                } else {
                    LearnScreenPage(screen, openSetting)
                }
            }
            val index = pager.currentPage
            LearnScreenFooter(
                index = index,
                count = screens.size,
                nextTitle = screens.getOrNull(index + 1)?.let { stringResource(it.title) },
                onShowScreens = { showScreens = true },
                onContinue = {
                    if (index == screens.lastIndex) {
                        onBack()
                    } else {
                        scope.launch { pager.animateScrollToPage(index + 1) }
                    }
                },
            )
        }
    }
    if (showScreens) {
        LearnTopicsSheet(
            current = screens[pager.currentPage],
            seen = seen,
            onDismiss = { showScreens = false },
            onSelect = { screen ->
                showScreens = false
                scope.launch { pager.scrollToPage(screen.ordinal) }
            },
        )
    }
}

private val SeenScreensSaver =
    Saver<Set<LearnScreen>, ArrayList<String>>(
        save = { seen -> ArrayList(seen.map { it.name }) },
        restore = { names ->
            names.mapNotNullTo(mutableSetOf()) { name -> LearnScreen.entries.find { it.name == name } }
        },
    )
