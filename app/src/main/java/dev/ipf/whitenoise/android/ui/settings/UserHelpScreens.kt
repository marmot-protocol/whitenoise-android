package dev.ipf.whitenoise.android.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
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
 * The tour: one page per [LearnScreen], from the welcome to Built on Marmot. Next walks it in order, All topics
 * jumps to any screen, and Close or Android Back leaves from any page. [openSetting] returns the action that opens
 * a row's Settings page, or null where that page is unavailable, such as in the first-run tour.
 */
@Suppress("FunctionNaming")
@Composable
internal fun LearnWhiteNoiseScreen(
    onBack: () -> Unit,
    openSetting: (SettingsDetail) -> (() -> Unit)? = { null },
) {
    // The practice sheet leaves composition when it closes. Keep its changes for this tour.
    val practiceState = rememberSaveableStateHolder()
    val pager = rememberPagerState { LearnScreen.entries.size }
    val scope = rememberCoroutineScope()
    var seen by rememberSaveable(stateSaver = SeenScreensSaver) { mutableStateOf(emptySet<LearnScreen>()) }
    var showScreens by rememberSaveable { mutableStateOf(false) }
    var showPractice by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(pager.settledPage) { seen = seen + LearnScreen.entries[pager.settledPage] }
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
        LearnTourPages(
            pager = pager,
            openSetting = openSetting,
            onPractice = { showPractice = true },
            onShowScreens = { showScreens = true },
            onDone = onBack,
        )
    }
    if (showPractice) {
        LearnPracticeSheet(practiceState, onDismiss = { showPractice = false })
    }
    if (showScreens) {
        LearnTopicsSheet(
            current = LearnScreen.entries[pager.currentPage],
            seen = seen,
            onDismiss = { showScreens = false },
            onSelect = { screen ->
                showScreens = false
                scope.launch { pager.scrollToPage(screen.ordinal) }
            },
        )
    }
}

/** Pairs the swipeable pages with the navigation shared by every lesson. */
@Suppress("FunctionNaming")
@Composable
private fun LearnTourPages(
    pager: PagerState,
    openSetting: (SettingsDetail) -> (() -> Unit)?,
    onPractice: () -> Unit,
    onShowScreens: () -> Unit,
    onDone: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val screens = LearnScreen.entries
    Column(Modifier.fillMaxSize()) {
        HorizontalPager(
            state = pager,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalAlignment = Alignment.Top,
        ) { index ->
            LearnScreenPage(screens[index], openSetting, onPractice)
        }
        val index = pager.currentPage
        LearnScreenFooter(
            index = index,
            count = screens.size,
            nextTitle = screens.getOrNull(index + 1)?.let { stringResource(it.title) },
            onShowScreens = onShowScreens,
            onContinue = {
                if (index == screens.lastIndex) {
                    onDone()
                } else {
                    scope.launch { pager.animateScrollToPage(index + 1) }
                }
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
