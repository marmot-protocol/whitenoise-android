package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.NoOpEditorStringStore
import dev.ipf.whitenoise.android.share.SharePayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Uses the shipping AppState share callback and coalesced native-draft writer, without a text-stager override. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class InboundShareDraftFormattingTest {
    /** Indentation and trailing line breaks reach both native persistence and composer hydration unchanged. */
    @Test
    fun sharedFormattingSurvivesTheProductionDraftMerge() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val gateway = InMemoryMessageDraftGateway()
            val account = AccountSummaryFfi("share", "ab".repeat(32), true, false, false, true, false)
            val state =
                WhiteNoiseAppState(
                    context = ApplicationProvider.getApplicationContext(),
                    draftStore = DraftStore(StateBNoDrafts),
                    accountIdHexResolver = { account.accountIdHex },
                    accounts = listOf(account),
                    activeAccountRef = account.label,
                    messageDraftRepository =
                        MessageDraftRepository(gateway, EditorSessionStore(NoOpEditorStringStore), dispatcher),
                )
            try {
                val incoming = "  original text\n\tsecond line\n"
                assertTrue(
                    state.stageInboundShare(
                        account.label,
                        listOf("group"),
                        SharePayload(incoming, emptyList(), "text/plain"),
                    ),
                )
                runCurrent()
                assertEquals(incoming, gateway.current?.content)
                assertEquals(incoming, state.draftStore.get(account.label, "group"))
            } finally {
                withContext(NonCancellable) {
                    state.mutationsScope.coroutineContext.job
                        .cancelAndJoin()
                }
                Dispatchers.resetMain()
            }
        }
}
