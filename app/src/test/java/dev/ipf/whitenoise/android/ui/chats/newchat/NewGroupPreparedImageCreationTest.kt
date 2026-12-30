package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.CreateGroupOptionsFfi
import dev.ipf.marmotkit.CreatedGroupFfi
import dev.ipf.marmotkit.DetailedGroupCreationResultFfi
import dev.ipf.marmotkit.GroupCreationResultFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MemberResolutionOutcomeFfi
import dev.ipf.marmotkit.MemberResolutionStatusFfi
import dev.ipf.marmotkit.PreparedGroupImageUploadFfi
import dev.ipf.marmotkit.PreparedGroupImageUploadStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.CATCH_UP_WITH_ID_METHOD
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.replaceActiveAccountForTest
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** End-to-end Compose + proxy runtime tests for prepared founding-image pre-upload and creation routing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class NewGroupPreparedImageCreationTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var transferExecutor: ExecutorService

    /** Upload continues across Back to Recipient Picker, runs on transfer lane, and creates without inline upload. */
    @Test
    fun backgroundUploadSurvivesBackToRecipientPickerAndUsesFastPathCreate() {
        val uploadStarted = CountDownLatch(1)
        val releaseUpload = CountDownLatch(1)
        val recorded = RecordedNativeCalls()
        withRuntime(
            recorded = recorded,
            onUpload = { uploadId ->
                uploadStarted.countDown()
                assertTrue(releaseUpload.await(5, TimeUnit.SECONDS))
                uploadRecord(uploadId, PreparedGroupImageUploadStateFfi.UPLOADED)
            },
            onFinally = { releaseUpload.countDown() },
        ) { state ->
            val draft = NewGroupDraft(TextFieldState("Fast Group"))
            val opened = CopyOnWriteArrayList<ChatListItem>()
            var showSetup by mutableStateOf(true)
            var controller: NewGroupPreparedImageController? = null
            composeRule.setContent {
                WhiteNoiseTheme {
                    val preparedImage = rememberNewGroupPreparedImageController(state, ACCOUNT) { true }
                    controller = preparedImage
                    if (showSetup) {
                        NewGroupSetupScreen(
                            appState = state,
                            members = emptyList(),
                            onBack = { showSetup = false },
                            onCreateCompletedOpen = { item, _ -> opened += item },
                            draft = draft,
                            preparedImage = preparedImage,
                        )
                    }
                }
            }
            composeRule.runOnIdle { draft.imageDraft = PHOTO }
            composeRule.waitForIdle()
            waitUntilMainIdle(
                diagnose = {
                    val s = recorded.stageCalls.get()
                    "uploadStarted=${uploadStarted.count} stages=$s state=${controller?.state}"
                },
            ) { uploadStarted.count == 0L }
            composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
            composeRule.waitForIdle()
            releaseUpload.countDown()
            waitUntilUploadPublished(recorded)

            composeRule.runOnIdle { showSetup = true }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("group_setup.create").performClick()
            waitUntilMainIdle { opened.isNotEmpty() }

            assertEquals(listOf(GROUP_ID), opened.map { it.group.groupIdHex })
            assertEquals(listOf("upload-1"), recorded.preparedCreateUploadIds)
            assertEquals(0, recorded.inlineCreateCalls.get())
            assertEquals(1, recorded.detailsCalls.get())
            assertTrue(recorded.stageThreads.all { it.substringBefore(" @") == IO_THREAD })
            assertTrue(recorded.uploadThreads.all { it.substringBefore(" @") == TRANSFER_THREAD })
        }
    }

    /** Retrying after null groupIdHex reuses uploadId and recovers CreatedGroupMemberReportUnavailable. */
    @Test
    fun retryReusesUploadIdAndRecoversCreatedGroupMemberReportUnavailable() {
        val recorded = RecordedNativeCalls()
        withRuntime(
            recorded = recorded,
            onPreparedCreate = { attempt, _ ->
                if (attempt == 1) {
                    val outcome = MemberResolutionOutcomeFfi(PEER_A, MemberResolutionStatusFfi.MISSING_KEY_PACKAGE, 0u)
                    GroupCreationResultFfi(groupIdHex = null, memberOutcomes = listOf(outcome))
                } else {
                    throw MarmotKitException.CreatedGroupMemberReportUnavailable(GROUP_ID)
                }
            },
        ) { state ->
            val draft = NewGroupDraft(TextFieldState("Retry Group"))
            val opened = CopyOnWriteArrayList<ChatListItem>()
            composeRule.setContent {
                WhiteNoiseTheme {
                    NewGroupSetupScreen(
                        appState = state,
                        members = listOf(RecipientSearch.Candidate(PEER_A, "Bob", "npub1bob")),
                        onBack = {},
                        onCreateCompletedOpen = { item, _ -> opened += item },
                        draft = draft,
                    )
                }
            }
            composeRule.runOnIdle { draft.imageDraft = PHOTO }
            composeRule.waitForIdle()
            waitUntilUploadPublished(recorded)

            composeRule.onNodeWithTag("group_setup.create").performClick()
            // The fake records the attempt before its failed result reaches the screen.
            waitUntilMainIdle {
                composeRule.onAllNodesWithText(context.getString(R.string.retry)).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(listOf("upload-1"), recorded.preparedCreateUploadIds)

            // Retry reuses the same uploadId and recovers CreatedGroupMemberReportUnavailable via groupDetails.
            composeRule.onNodeWithTag("group_setup.create").performClick()
            waitUntilMainIdle { opened.isNotEmpty() }

            assertEquals(listOf("upload-1", "upload-1"), recorded.preparedCreateUploadIds)
            assertEquals(1, recorded.stageCalls.get())
            assertEquals(1, recorded.uploadCompleted.get())
            assertEquals(0, recorded.inlineCreateCalls.get())
            assertEquals(1, recorded.detailsCalls.get())
            assertEquals(listOf(GROUP_ID), opened.map { it.group.groupIdHex })
        }
    }

    /** Non-zero disappearing messages fall back cleanly to createGroupWithOptionsDetailed with the photo. */
    @Test
    fun disappearingMessagesFallsBackToCreateGroupWithOptionsDetailedWithPhoto() {
        val recorded = RecordedNativeCalls()
        withRuntime(recorded = recorded) { state ->
            val draft = NewGroupDraft(TextFieldState("Ephemeral"), retentionSecs = 3_600L)
            val opened = CopyOnWriteArrayList<ChatListItem>()
            composeRule.setContent {
                WhiteNoiseTheme {
                    NewGroupSetupScreen(
                        appState = state,
                        members = emptyList(),
                        onBack = {},
                        onCreateCompletedOpen = { item, _ -> opened += item },
                        draft = draft,
                    )
                }
            }
            composeRule.runOnIdle { draft.imageDraft = PHOTO }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("group_setup.create").performClick()
            waitUntilMainIdle { opened.isNotEmpty() }

            assertEquals(0, recorded.stageCalls.get())
            assertTrue(recorded.preparedCreateUploadIds.isEmpty())
            assertEquals(1, recorded.inlineCreateCalls.get())
            assertArrayEquals(PHOTO.plaintext, recorded.lastInlineOptions?.initialImage?.plaintext)
            assertEquals(3_600uL, recorded.lastInlineOptions?.disappearingMessageSecs)
        }
    }

    /** An upload still in flight when Create is tapped falls back cleanly to createGroupWithOptionsDetailed. */
    @Test
    fun inFlightUploadFallsBackToCreateGroupWithOptionsDetailedWithPhoto() {
        val uploadStarted = CountDownLatch(1)
        val releaseUpload = CountDownLatch(1)
        val recorded = RecordedNativeCalls()
        withRuntime(
            recorded = recorded,
            onUpload = { uploadId ->
                uploadStarted.countDown()
                releaseUpload.await(5, TimeUnit.SECONDS)
                uploadRecord(uploadId, PreparedGroupImageUploadStateFfi.UPLOADED)
            },
            onFinally = { releaseUpload.countDown() },
        ) { state ->
            val draft = NewGroupDraft(TextFieldState("Impatient"))
            val opened = CopyOnWriteArrayList<ChatListItem>()
            composeRule.setContent {
                WhiteNoiseTheme {
                    NewGroupSetupScreen(
                        appState = state,
                        members = emptyList(),
                        onBack = {},
                        onCreateCompletedOpen = { item, _ -> opened += item },
                        draft = draft,
                    )
                }
            }
            composeRule.runOnIdle { draft.imageDraft = PHOTO }
            composeRule.waitForIdle()
            waitUntilMainIdle { uploadStarted.count == 0L }

            composeRule.onNodeWithTag("group_setup.create").performClick()
            waitUntilMainIdle { opened.isNotEmpty() }

            assertTrue(recorded.preparedCreateUploadIds.isEmpty())
            assertEquals(1, recorded.inlineCreateCalls.get())
            assertArrayEquals(PHOTO.plaintext, recorded.lastInlineOptions?.initialImage?.plaintext)
        }
    }

    /** An evicted prepared upload falls back inline within the same Create attempt without losing the photo. */
    @Test
    fun evictedPreparedUploadFallsBackInlineInSameCreateAttempt() {
        val recorded = RecordedNativeCalls()
        withRuntime(
            recorded = recorded,
            onPreparedCreate = { _, _ -> throw MarmotKitException.InvalidMediaReference("not found") },
            onStatus = { throw MarmotKitException.InvalidMediaReference("not found") },
        ) { state ->
            val draft = NewGroupDraft(TextFieldState("Recovered Group"))
            val opened = CopyOnWriteArrayList<ChatListItem>()
            composeRule.setContent {
                WhiteNoiseTheme {
                    NewGroupSetupScreen(
                        appState = state,
                        members = emptyList(),
                        onBack = {},
                        onCreateCompletedOpen = { item, _ -> opened += item },
                        draft = draft,
                    )
                }
            }
            composeRule.runOnIdle { draft.imageDraft = PHOTO }
            composeRule.waitForIdle()
            waitUntilUploadPublished(recorded)

            composeRule.onNodeWithTag("group_setup.create").performClick()
            waitUntilMainIdle { opened.isNotEmpty() }

            assertEquals(listOf("upload-1"), recorded.preparedCreateUploadIds)
            assertEquals(1, recorded.inlineCreateCalls.get())
            assertArrayEquals(PHOTO.plaintext, recorded.lastInlineOptions?.initialImage?.plaintext)
            assertEquals(listOf(GROUP_ID), opened.map { it.group.groupIdHex })
        }
    }

    /** Switching accounts invalidates prepared upload state and prevents cross-account uploadId reuse. */
    @Test
    fun accountSwitchInvalidatesPreparedUploadState() {
        val recorded = RecordedNativeCalls()
        withRuntime(recorded = recorded) { state ->
            val opened = CopyOnWriteArrayList<ChatListItem>()
            composeRule.setContent {
                WhiteNoiseTheme {
                    NewGroupSetupScreen(
                        appState = state,
                        members = emptyList(),
                        onBack = {},
                        onCreateCompletedOpen = { item, _ -> opened += item },
                        prepareRemoteImage = { PHOTO },
                    )
                }
            }
            composeRule.onNodeWithTag("group_setup.customize").performClick()
            composeRule.onNodeWithTag("group_setup.photoAction").performClick()
            composeRule.onNodeWithText(context.getString(R.string.find_web_image)).performClick()
            composeRule.onNodeWithTag("image_search.url").performTextReplacement("https://example.com/a.jpg")
            composeRule.onNodeWithText(context.getString(R.string.group_image_search_apply)).performClick()
            waitUntilUploadPublished(recorded)

            composeRule.runOnIdle { state.replaceActiveAccountForTest(SECOND_ACCOUNT) }
            composeRule.onNodeWithTag("group_setup.name").performTextReplacement("Second Account Group")
            composeRule.onNodeWithTag("group_setup.create").performClick()
            waitUntilMainIdle { opened.isNotEmpty() }

            assertTrue(recorded.preparedCreateUploadIds.isEmpty())
            assertEquals(1, recorded.inlineCreateCalls.get())
            assertEquals(null, recorded.lastInlineOptions?.initialImage)
        }
    }

    /** Toggling a co-admin keeps the prepared upload intact while routing Create to founding options. */
    @Test
    fun initialAdminTogglePreservesPreparedUploadAndRoutesToFoundingOptions() {
        val recorded = RecordedNativeCalls()
        withRuntime(recorded = recorded) { state ->
            val draft = NewGroupDraft(TextFieldState("Co-Admin Group"))
            val opened = CopyOnWriteArrayList<ChatListItem>()
            var controller: NewGroupPreparedImageController? = null
            composeRule.setContent {
                WhiteNoiseTheme {
                    val preparedImage = rememberNewGroupPreparedImageController(state, ACCOUNT) { true }
                    controller = preparedImage
                    NewGroupSetupScreen(
                        appState = state,
                        members = listOf(RecipientSearch.Candidate(PEER_A, "Bob", "npub1bob")),
                        onBack = {},
                        onCreateCompletedOpen = { item, _ -> opened += item },
                        draft = draft,
                        preparedImage = preparedImage,
                    )
                }
            }
            composeRule.runOnIdle { draft.imageDraft = PHOTO }
            composeRule.waitForIdle()
            waitUntilUploadPublished(recorded)

            composeRule.onNodeWithContentDescription("${context.getString(R.string.admin)}, Bob").performClick()
            composeRule.waitForIdle()
            assertTrue(controller?.state is PreparedGroupImageState.Uploaded)

            composeRule.onNodeWithTag("group_setup.create").performClick()
            waitUntilMainIdle { opened.isNotEmpty() }

            assertTrue(recorded.preparedCreateUploadIds.isEmpty())
            assertEquals(1, recorded.inlineCreateCalls.get())
            assertEquals(listOf(PEER_A), recorded.lastInlineOptions?.initialAdmins)
            assertArrayEquals(PHOTO.plaintext, recorded.lastInlineOptions?.initialImage?.plaintext)
        }
    }

    /** Toggling co-admin ON then back OFF retains the uploaded prepared image and uses the fast path. */
    @Test
    fun initialAdminToggledOnThenOffReusesPreparedUploadFastPath() {
        val recorded = RecordedNativeCalls()
        withRuntime(recorded = recorded) { state ->
            val draft = NewGroupDraft(TextFieldState("Fast Toggle Group"))
            val opened = CopyOnWriteArrayList<ChatListItem>()
            composeRule.setContent {
                WhiteNoiseTheme {
                    NewGroupSetupScreen(
                        appState = state,
                        members = listOf(RecipientSearch.Candidate(PEER_A, "Bob", "npub1bob")),
                        onBack = {},
                        onCreateCompletedOpen = { item, _ -> opened += item },
                        draft = draft,
                    )
                }
            }
            composeRule.runOnIdle { draft.imageDraft = PHOTO }
            composeRule.waitForIdle()
            waitUntilUploadPublished(recorded)

            val adminSwitch = composeRule.onNodeWithContentDescription("${context.getString(R.string.admin)}, Bob")
            adminSwitch.performClick()
            composeRule.waitForIdle()
            adminSwitch.performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("group_setup.create").performClick()
            waitUntilMainIdle { opened.isNotEmpty() }

            assertEquals(listOf("upload-1"), recorded.preparedCreateUploadIds)
            assertEquals(1, recorded.stageCalls.get())
            assertEquals(1, recorded.uploadCompleted.get())
            assertEquals(0, recorded.inlineCreateCalls.get())
        }
    }

    /** Selecting a co-admin before picking a photo skips speculative background upload and creates inline. */
    @Test
    fun initialAdminBeforePhotoSkipsBackgroundUploadAndFallsBackInline() {
        val recorded = RecordedNativeCalls()
        withRuntime(recorded = recorded) { state ->
            val draft = NewGroupDraft(TextFieldState("Admin First Group"))
            val opened = CopyOnWriteArrayList<ChatListItem>()
            composeRule.setContent {
                WhiteNoiseTheme {
                    NewGroupSetupScreen(
                        appState = state,
                        members = listOf(RecipientSearch.Candidate(PEER_A, "Bob", "npub1bob")),
                        onBack = {},
                        onCreateCompletedOpen = { item, _ -> opened += item },
                        draft = draft,
                    )
                }
            }
            composeRule.onNodeWithContentDescription("${context.getString(R.string.admin)}, Bob").performClick()
            composeRule.runOnIdle { draft.imageDraft = PHOTO }
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("group_setup.create").performClick()
            waitUntilMainIdle { opened.isNotEmpty() }

            assertEquals(0, recorded.stageCalls.get())
            assertTrue(recorded.preparedCreateUploadIds.isEmpty())
            assertEquals(1, recorded.inlineCreateCalls.get())
            assertEquals(listOf(PEER_A), recorded.lastInlineOptions?.initialAdmins)
            assertArrayEquals(PHOTO.plaintext, recorded.lastInlineOptions?.initialImage?.plaintext)
        }
    }

    /** Runs [block] with dedicated named IO and transfer executors and tears them down cleanly. */
    private fun withRuntime(
        recorded: RecordedNativeCalls,
        onUpload: ((String) -> PreparedGroupImageUploadFfi)? = null,
        onPreparedCreate: ((Int, String) -> GroupCreationResultFfi)? = null,
        onStatus: ((String) -> PreparedGroupImageUploadFfi)? = null,
        onFinally: () -> Unit = {},
        block: (WhiteNoiseAppState) -> Unit,
    ) {
        val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, IO_THREAD) }
        transferExecutor = Executors.newSingleThreadExecutor { Thread(it, TRANSFER_THREAD) }
        try {
            val state =
                appState(
                    native = nativeRuntime(recorded, onUpload, onPreparedCreate, onStatus),
                    ioDispatcher = ioExecutor.asCoroutineDispatcher(),
                    transferDispatcher = transferExecutor.asCoroutineDispatcher(),
                )
            block(state)
        } finally {
            onFinally()
            ioExecutor.shutdownNow()
            transferExecutor.shutdownNow()
        }
    }

    /**
     * Waits until the screen owns the finished upload. The fake counts an upload before its call returns, so a
     * count alone can still precede the state change that lets create reuse the uploaded image.
     */
    private fun waitUntilUploadPublished(recorded: RecordedNativeCalls) {
        waitUntilMainIdle { recorded.uploadCompleted.get() == 1 }
        // The transfer lane has one thread: a later task runs only after the upload has resumed its caller.
        transferExecutor.submit {}.get(5, TimeUnit.SECONDS)
        ShadowLooper.idleMainLooper()
        composeRule.waitForIdle()
    }

    /** Pumps Robolectric's Main looper until [condition] holds or surfaces [diagnose] on timeout. */
    private fun waitUntilMainIdle(
        diagnose: () -> String = { "timeout" },
        condition: () -> Boolean,
    ) {
        try {
            composeRule.waitUntil(5_000) {
                ShadowLooper.idleMainLooper()
                condition()
            }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("${diagnose()}: ${timeout.message}", timeout)
        }
    }

    /** Builds a test [WhiteNoiseAppState] backed by [native] and explicit IO/transfer lanes. */
    private fun appState(
        native: MarmotInterface,
        ioDispatcher: kotlinx.coroutines.CoroutineDispatcher,
        transferDispatcher: kotlinx.coroutines.CoroutineDispatcher,
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { ref -> if (ref == ACCOUNT) SELF else SECOND_SELF },
            accounts =
                listOf(
                    AccountSummaryFfi(ACCOUNT, SELF, true, false, false, true, false),
                    AccountSummaryFfi(SECOND_ACCOUNT, SECOND_SELF, true, false, false, true, false),
                ),
            activeAccountRef = ACCOUNT,
            profileReader = { null },
            profileDisplayNameReader = { null },
            profileRefreshRequest = {},
            initialMarmotRuntime = AppMarmotRuntime("prepared-image-test", native),
            marmotIoDispatcher = ioDispatcher,
            marmotTransferDispatcher = transferDispatcher,
        )

    /** Builds a delegated [MarmotInterface] recording prepared-image, create, and details calls. */
    private fun nativeRuntime(
        recorded: RecordedNativeCalls,
        onUpload: ((String) -> PreparedGroupImageUploadFfi)?,
        onPreparedCreate: ((Int, String) -> GroupCreationResultFfi)?,
        onStatus: ((String) -> PreparedGroupImageUploadFfi)?,
    ): MarmotInterface {
        val delegate =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, args ->
                handleNativeCall(method.name, args, recorded, onUpload)
            } as MarmotInterface
        // Kotlin delegation throws MarmotKitException directly without Java Proxy's UndeclaredThrowableException.
        return object : MarmotInterface by delegate {
            override suspend fun createGroupWithPreparedInitialImage(
                accountRef: String,
                name: String,
                memberRefs: List<String>,
                description: String?,
                uploadId: String,
            ): GroupCreationResultFfi = handlePreparedCreate(uploadId, recorded, onPreparedCreate)

            override suspend fun preparedGroupImageStatus(
                accountRef: String,
                uploadId: String,
            ): PreparedGroupImageUploadFfi {
                val default = uploadRecord(uploadId, PreparedGroupImageUploadStateFfi.UPLOADED)
                return onStatus?.invoke(uploadId) ?: default
            }
        }
    }

    /** Dispatches proxy-handled native methods to test recorders and overrides. */
    private fun handleNativeCall(
        name: String,
        args: Array<Any>?,
        recorded: RecordedNativeCalls,
        onUpload: ((String) -> PreparedGroupImageUploadFfi)?,
    ): Any =
        when (name) {
            "stagePreparedGroupImage" -> handleStage(recorded)
            "uploadPreparedGroupImage" -> handleUpload(args!![1] as String, recorded, onUpload)
            "preparedGroupImageStatus" -> uploadRecord(args!![1] as String, PreparedGroupImageUploadStateFfi.UPLOADED)
            "createGroupWithOptionsDetailed" -> handleInlineCreate(args!!, recorded)
            "groupDetails" -> {
                recorded.detailsCalls.incrementAndGet()
                committedGroupDetails()
            }
            "listMedia" -> emptyList<Any>()
            "catchUpAccounts", CATCH_UP_WITH_ID_METHOD, "catchUpAccountsWithId" -> 0UL
            "toString" -> "PreparedGroupImageTestNative"
            "hashCode" -> 1
            "equals" -> false
            else -> error("Unexpected native call $name")
        }

    /** Records the staging thread and returns a fresh staged upload ID. */
    private fun handleStage(recorded: RecordedNativeCalls): PreparedGroupImageUploadFfi {
        recorded.stageThreads += Thread.currentThread().name
        val id = "upload-${recorded.stageCalls.incrementAndGet()}"
        return uploadRecord(id, PreparedGroupImageUploadStateFfi.STAGED)
    }

    /** Records the upload thread and delegates to [onUpload] or marks the upload complete. */
    private fun handleUpload(
        uploadId: String,
        recorded: RecordedNativeCalls,
        onUpload: ((String) -> PreparedGroupImageUploadFfi)?,
    ): PreparedGroupImageUploadFfi {
        recorded.uploadThreads += Thread.currentThread().name
        val result = onUpload?.invoke(uploadId) ?: uploadRecord(uploadId, PreparedGroupImageUploadStateFfi.UPLOADED)
        recorded.uploadCompleted.incrementAndGet()
        return result
    }

    /** Records prepared-image create invocations and delegates to [onPreparedCreate]. */
    private fun handlePreparedCreate(
        uploadId: String,
        recorded: RecordedNativeCalls,
        onPreparedCreate: ((Int, String) -> GroupCreationResultFfi)?,
    ): GroupCreationResultFfi {
        recorded.preparedCreateUploadIds += uploadId
        val attempt = recorded.preparedCreateUploadIds.size
        return onPreparedCreate?.invoke(attempt, uploadId)
            ?: GroupCreationResultFfi(groupIdHex = GROUP_ID, memberOutcomes = emptyList())
    }

    /** Records fallback inline create options and returns a synthetic created chat row. */
    private fun handleInlineCreate(
        args: Array<Any>,
        recorded: RecordedNativeCalls,
    ): DetailedGroupCreationResultFfi {
        recorded.inlineCreateCalls.incrementAndGet()
        recorded.lastInlineOptions = args[3] as CreateGroupOptionsFfi
        val title = args[1] as String
        return DetailedGroupCreationResultFfi(
            created =
                CreatedGroupFfi(
                    groupIdHex = GROUP_ID,
                    chatListRow =
                        StateRecords.chatListRow(
                            groupIdHex = GROUP_ID,
                            title = title,
                            groupName = title,
                            updatedAt = 0uL,
                        ),
                ),
            memberOutcomes = emptyList(),
        )
    }

    /** Returns synthetic authoritative group details for post-create opening tests. */
    private fun committedGroupDetails(): GroupDetailsFfi =
        GroupDetailsFfi(
            mlsState =
                AppGroupMlsStateFfi(
                    groupIdHex = GROUP_ID,
                    protocolProfile = AppProtocolProfileFfi.CURRENT,
                    lifecycleState = GroupLifecycleStateFfi.STABLE,
                    epoch = 0uL,
                    memberCount = 1u,
                    unrecoverable = false,
                    requiredAppComponents = emptyList(),
                    disbandingEnabled = false,
                    disbanding = false,
                    disbandingBlockers = emptyList(),
                    disbandRequest = null,
                    encryptionStatus = GroupEncryptionStatusFfi.UNAVAILABLE,
                ),
            group =
                StateRecords.groupRecord(
                    groupIdHex = GROUP_ID,
                    endpoint = "endpoint",
                    name = "Fast Group",
                    description = "",
                    relays = listOf("wss://relay.example"),
                    nostrGroupIdHex = "nostr-group",
                ),
            members =
                listOf(
                    GroupMemberDetailsFfi(
                        memberIdHex = SELF,
                        account = ACCOUNT,
                        local = true,
                        isAdmin = true,
                        isSelf = true,
                        npub = "npub-self",
                        displayName = "Alice",
                    ),
                ),
        )

    private class RecordedNativeCalls {
        val stageCalls = AtomicInteger()
        val uploadCompleted = AtomicInteger()
        val inlineCreateCalls = AtomicInteger()
        val detailsCalls = AtomicInteger()
        val preparedCreateUploadIds = CopyOnWriteArrayList<String>()
        val stageThreads = CopyOnWriteArrayList<String>()
        val uploadThreads = CopyOnWriteArrayList<String>()

        @Volatile var lastInlineOptions: CreateGroupOptionsFfi? = null
    }

    private companion object {
        const val ACCOUNT = "alice"
        const val SECOND_ACCOUNT = "carol"
        const val GROUP_ID = "created-group-prepared"
        const val IO_THREAD = "prepared-io-test"
        const val TRANSFER_THREAD = "prepared-transfer-test"
        val SELF = "aa".repeat(32)
        val SECOND_SELF = "bb".repeat(32)
        val PEER_A = "cc".repeat(32)
        val PHOTO = ImageUploadDraft(byteArrayOf(7, 8, 9), "image/jpeg", null, "16x16", null)

        /** Builds a synthetic [PreparedGroupImageUploadFfi] record for runtime tests. */
        fun uploadRecord(
            uploadId: String,
            state: PreparedGroupImageUploadStateFfi,
        ): PreparedGroupImageUploadFfi =
            PreparedGroupImageUploadFfi(
                uploadId = uploadId,
                state = state,
                attemptCount = 0u,
                lastErrorKind = null,
                groupIdHex = null,
            )
    }
}
