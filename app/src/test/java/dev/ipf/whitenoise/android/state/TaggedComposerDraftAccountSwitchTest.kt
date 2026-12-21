package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.whitenoise.android.media.editor.MessageDraftGeneration
import dev.ipf.whitenoise.android.media.editor.nativeHandleStub
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/** A tagged composer send journals its draft save for its own account, whichever account is active (#5666). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class TaggedComposerDraftAccountSwitchTest {
    /** Keeps fixture work and cancellation on the test scheduler. */
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    /** Restores Main after each test has joined its fixture jobs. */
    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** A failed production artwork upload remains retryable on return to its account. */
    @Test
    fun artworkUploadThatFailsAfterSwitchingAwayCanBeRetriedOnReturn() =
        runTest {
            val artworkUpload = CompletableDeferred<Continuation<Any?>>()
            val attempts = AtomicInteger()
            val engine = failingArtworkEngine(artworkUpload, attempts)
            val app =
                SendScenarioFixtures.appState(
                    additionalAccounts = listOf(SendScenarioFixtures.secondAccountSummary()),
                    initialMarmotRuntime = AppMarmotRuntime("test", engine),
                )
            val original = emojiController(app)
            try {
                val send = async { original.send(TEXT) }
                val upload =
                    select {
                        artworkUpload.onAwait { it }
                        send.onAwait { error("The send finished before uploading artwork") }
                    }
                app.switchMediaSessionForTest(OTHER)
                upload.resumeWithException(IllegalStateException("artwork rejected"))
                send.await()
                val failed = original.optimisticMessages.values.single()
                assertEquals(MessageStatus.Failed, failed.status)
                assertNull(app.toast)
                val conversation = RetainedConversationStates.key(ACCOUNT, SendScenarioFixtures.GROUP_ID)
                assertFalse(app.inFlightMediaUploads.hasUploads(conversation))

                app.switchMediaSessionForTest(ACCOUNT)
                val reopened = emojiController(app)
                try {
                    assertEquals(failed, reopened.optimisticMessages[failed.id])
                    reopened.retryFailedSend(failed)
                    assertEquals(2, attempts.get())
                } finally {
                    withContext(NonCancellable) {
                        reopened.onCleared()
                        reopened.inviteStreamScope.coroutineContext.job
                            .join()
                        reopened.timelineSession.scope.coroutineContext.job
                            .join()
                    }
                }
            } finally {
                finishMediaFixture(original, app)
            }
        }

    /** A tagged send under way when the user switches account still records its draft save and goes on. */
    @Test
    fun aTaggedSendRecordsItsDraftSaveAfterAnAccountSwitch() =
        runTest {
            val app = appState(signedOut = false)
            try {
                app.switchMediaSessionForTest(OTHER)

                app.recoverOrRecordTaggedComposerDraft(capture(), TEXT, TOKEN, replyTarget = null)

                assertNotNull(app.attachmentCollections.operations.value["tagged-caption-$TOKEN"])
            } finally {
                finishMediaFixture(state = app)
            }
        }

    /** Once its account is signed out, the same send records nothing and fails before admission. */
    @Test
    fun aSignedOutAccountRecordsNoDraftSave() =
        runTest {
            val app = appState(signedOut = true)

            try {
                val refused = runCatching { app.recoverOrRecordTaggedComposerDraft(capture(), TEXT, TOKEN, null) }

                assertEquals("Could not record the tagged draft before admission", refused.exceptionOrNull()?.message)
                assertNull(app.attachmentCollections.operations.value["tagged-caption-$TOKEN"])
            } finally {
                finishMediaFixture(state = app)
            }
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

    private fun emojiController(app: WhiteNoiseAppState) =
        ConversationController(
            appState = app,
            initialGroup = SendScenarioFixtures.group(),
            initialMemberSnapshot = SendScenarioFixtures.memberSnapshot(),
            customEmojiReader = { listOf(LocalEmojiArtwork(":wave:", "wave.png", "image/png", byteArrayOf(1))) },
            markdownParser = { StateRecords.markdown() },
        )

    /** Stops at the native upload boundary, leaving Android's tagged composer path in charge. */
    private fun failingArtworkEngine(
        firstUpload: CompletableDeferred<Continuation<Any?>>,
        attempts: AtomicInteger,
    ): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { _, method, args ->
            when (method.name.substringBefore('-')) {
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "localSendStatus" -> null
                "groupMlsState" ->
                    groupConversationSnapshotFixture("Emoji test", admin = false)
                        .details.mlsState
                        .copy(groupIdHex = SendScenarioFixtures.GROUP_ID)
                "uploadMedia" -> {
                    assertEquals(ACCOUNT, args!![0])
                    assertEquals(SendScenarioFixtures.GROUP_ID, args[1])
                    assertFalse((args[2] as MediaUploadRequestFfi).send)
                    check(attempts.incrementAndGet() == 1) { "artwork retry rejected" }
                    @Suppress("UNCHECKED_CAST")
                    val caller = args.last() as Continuation<Any?>
                    firstUpload.complete(caller)
                    COROUTINE_SUSPENDED
                }
                else -> error("unexpected native call ${method.name}")
            }
        } as MarmotInterface

    private companion object {
        const val ACCOUNT = "alice"
        const val OTHER = "bob"
        const val GROUP = "group"
        const val TEXT = "hello :wave:"
        const val TOKEN = "tagged-token"
    }
}
