package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.whitenoise.android.media.editor.MessageDraftGeneration
import dev.ipf.whitenoise.android.media.editor.nativeHandleStub
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.lang.reflect.Proxy

/** A tagged composer send journals its draft save for its own account, whichever account is active (#5666). */
@RunWith(RobolectricTestRunner::class)
class TaggedComposerDraftAccountSwitchTest {
    /** A tagged send under way when the user switches account still records its draft save and goes on. */
    @Test
    fun aTaggedSendRecordsItsDraftSaveAfterAnAccountSwitch() =
        runBlocking {
            val app = appState(signedOut = false)
            app.switchMediaSessionForTest(OTHER)

            app.recoverOrRecordTaggedComposerDraft(capture(), TEXT, TOKEN, replyTarget = null)

            assertNotNull(app.attachmentCollections.operations.value["tagged-caption-$TOKEN"])
        }

    /** Once its account is signed out, the same send records nothing and fails before admission. */
    @Test
    fun aSignedOutAccountRecordsNoDraftSave() =
        runBlocking {
            val app = appState(signedOut = true)

            val refused = runCatching { app.recoverOrRecordTaggedComposerDraft(capture(), TEXT, TOKEN, null) }

            assertEquals("Could not record the tagged draft before admission", refused.exceptionOrNull()?.message)
            assertNull(app.attachmentCollections.operations.value["tagged-caption-$TOKEN"])
        }

    /** [ACCOUNT] and [OTHER] signed in, [ACCOUNT] active, over a native draft that holds [TEXT]. */
    private fun appState(signedOut: Boolean): WhiteNoiseAppState {
        val revision = nativeHandleStub(MessageDraftRevisionFfi::class.java)
        val draft = SelectedMessageDraftContentFfi(GROUP, TEXT, null, emptyList(), 1L, 1L)
        val marmot =
            Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
                _,
                method,
                _,
                ->
                when (method.name.substringBefore('-')) {
                    "selectedMessageDraft" -> SelectedMessageDraftFfi(revision, draft)
                    "localSendStatus" -> null
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    else -> error("unexpected native call ${method.name}")
                }
            } as MarmotInterface
        val accounts =
            listOf(
                UiOtherFixtures.account(ACCOUNT, "a".repeat(64)).copy(signedOut = signedOut),
                UiOtherFixtures.account(OTHER, "b".repeat(64)),
            )
        val runtime = AppMarmotRuntime("test", marmot)
        return WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { null },
            accounts = accounts,
            activeAccountRef = ACCOUNT,
            initialMarmotRuntime = runtime,
            marmotRuntimeFactory = { runtime },
        )
    }

    /** The editor's capture of [TEXT] at the current draft generation. */
    private fun capture() =
        DraftSendClearToken(
            ACCOUNT,
            GROUP,
            MessageDraftGeneration(0L),
            ComposerDraftSnapshot(TextFieldValue(TEXT), focusOnRestore = false),
            composerExpansionRevision = null,
        )

    private companion object {
        const val ACCOUNT = "alice"
        const val OTHER = "bob"
        const val GROUP = "group"
        const val TEXT = "hello :wave:"
        const val TOKEN = "tagged-token"
    }
}
