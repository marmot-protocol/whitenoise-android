package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Keeps the production history owner mounted across Details and its Shared destination. */
@Suppress("FunctionNaming")
@Composable
internal fun SharedLinksTestRoute(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    attachmentCategories: Set<AttachmentCategoryFfi>? = emptySet(),
    attachmentsKnown: Boolean = true,
    onJumpToMessage: (String) -> Unit,
) {
    var selected by remember { mutableStateOf<SharedContentCategory?>(null) }
    val attachments = attachmentCategories?.let { SharedAttachments(it, attachmentsKnown) }
    val tiles = rememberSharedMediaTiles(controller, appState, selected, attachments)
    val category = selected
    if (category != null) {
        SharedContentDestination(
            tiles = tiles,
            history = attachmentCategories,
            controller = controller,
            appState = appState,
            selectedCategory = category,
            onSelectCategory = { selected = it },
            onBack = { selected = null },
            onJumpToMessage = onJumpToMessage,
        )
    } else {
        rememberSharedContentHub(controller, tiles, attachmentCategories)?.let { hub ->
            TextButton(onClick = { selected = hub.category }) { Text(stringResource(R.string.shared_content_in_chat)) }
        }
    }
}

/** Answers at once until [holdFullRead], then holds both the Shared refresh and its continuation. */
internal class SharedLinksHistoryFixture(
    private val newest: TimelinePageFfi,
    private val older: TimelinePageFfi,
) : AutoCloseable {
    private val fullReads = AtomicInteger()

    @Volatile private var holding = false

    /** Counts the reads from the newest page since [holdFullRead]. */
    val fullReadCount: Int
        get() = fullReads.get()

    val fullReadStarted = CountDownLatch(1)
    val releaseFullRead = CountDownLatch(1)
    val olderPageStarted = CountDownLatch(1)
    val releaseOlderPage = CountDownLatch(1)

    /** From now on a read waits for the test. Call it once a link shows: until then a probe may start over. */
    fun holdFullRead() {
        holding = true
    }

    /** The probes answer immediately. Reads after [holdFullRead] wait for the test to release their page. */
    fun page(query: TimelineMessageQueryFfi): TimelinePageFfi =
        if (query.before == null) {
            if (holding) {
                fullReads.incrementAndGet()
                fullReadStarted.countDown()
                check(releaseFullRead.await(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            }
            newest
        } else {
            olderPageStarted.countDown()
            check(releaseOlderPage.await(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            older
        }

    override fun close() {
        releaseFullRead.countDown()
        releaseOlderPage.countDown()
    }

    private companion object {
        const val READ_TIMEOUT_SECONDS = 20L
    }
}
