package dev.ipf.whitenoise.android.share

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowActionsFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.SelectedChatPreviewFfi
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.WarmResumeRenderedSurface
import dev.ipf.whitenoise.android.state.WarmResumeTrace
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.memberRecordsFromIds
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.stageInboundShareForFirstFrame
import dev.ipf.whitenoise.android.ui.navigation.MainShellStateHolder
import dev.ipf.whitenoise.android.ui.navigation.StagedShareOpenEffect
import dev.ipf.whitenoise.android.ui.navigation.explicitShareTargetEligibility
import dev.ipf.whitenoise.android.ui.navigation.openAfterStagedShare
import dev.ipf.whitenoise.android.ui.share.SHARE_CHAT_PICKER_SCREEN_TEST_TAG
import dev.ipf.whitenoise.android.ui.share.ShareChatPickerFullScreenContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/** Repeated external shares reuse one task, keep only the newest request and draw the picker before returning. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class InboundShareTaskReuseDeviceTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    /** Taps an account-wide result and confirms that the saved text opens on the selected group. */
    @Test
    fun selectingAnOlderGroupStagesOneDraftAndOpensThatGroup() {
        val account = ConversationTimelineTestIds.ACCOUNT_REF
        val target = presentedShareTarget(direct = false)
        val group = target.row.groupIdHex
        val opened = CopyOnWriteArrayList<String>()
        val visible = mutableStateOf(true)
        val payload = SharePayload(text = "Older group draft", streamUris = emptyList(), intentMimeType = "text/plain")
        withStagedShare(target) { controller, holder, scenario ->
            val app = controller.appState
            scenario.onActivity { activity ->
                activity.setContent {
                    WhiteNoiseTheme {
                        StagedShareOpenEffect(app, controller, holder) { opened += it.group.groupIdHex }
                        if (visible.value) {
                            ShareChatPickerFullScreenContent(
                                appState = app,
                                payload = payload,
                                onDismiss = { visible.value = false },
                                onStage = { owner, ids ->
                                    val eligible = controller.explicitShareTargetEligibility(owner, ids)
                                    val staged =
                                        app.stageInboundShareForFirstFrame(owner, ids, payload) {
                                            eligible?.invoke() == true
                                        }
                                    if (staged) holder.openAfterStagedShare(app, "group-share", owner, ids)
                                    staged
                                },
                            )
                        }
                    }
                }
            }
            tapOlderGroup(target.row.title)
            composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) {
                !visible.value && (opened.isNotEmpty() || app.toast != null)
            }
            composeRule.runOnIdle {
                assertEquals(payload.text, app.draftStore.get(account, group))
                assertEquals(listOf(group), opened.toList())
                assertNull(app.toast)
            }
        }
    }

    /** Uses touch input on the production picker row and its localized confirmation button. */
    private fun tapOlderGroup(title: String) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val confirm = context.resources.getQuantityString(R.plurals.share_to_chats_count, 1, 1)
        for (text in listOf(title, confirm)) {
            composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) {
                composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(text).assertIsDisplayed().performTouchInput { click() }
        }
    }

    /** The staged picker handoff resolves its first DM peer and opens once without adding it to the retained list. */
    @Test
    fun stagedPickerOpensAnOlderChatOutsideTheLoadedWindow() = verifyStagedDm(blocked = false)

    /** A pending share cannot open a peer blocked by the destination account. */
    @Test
    fun stagedPickerRejectsAPeerBlockedByTheFirstSnapshot() = verifyStagedDm(blocked = true)

    /** Delays the first block snapshot until the target DM has resolved its peer. */
    private fun verifyStagedDm(blocked: Boolean) {
        val account = ConversationTimelineTestIds.ACCOUNT_REF
        val target = presentedShareTarget()
        val group = target.row.groupIdHex
        val peer = "bc".repeat(32)
        val opened = CopyOnWriteArrayList<Pair<String, String?>>()
        withStagedShare(target, peer) { controller, holder, scenario ->
            val app = controller.appState
            scenario.onActivity { activity ->
                activity.setContent {
                    StagedShareOpenEffect(app, controller, holder) {
                        opened += it.group.groupIdHex to it.otherMemberAccount
                    }
                    LaunchedEffect(Unit) {
                        holder.openAfterStagedShare(app, "device-share", account, listOf(group))
                    }
                }
            }
            composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) {
                composeRule.runOnUiThread { controller.hasMemberSnapshot(group) }
            }
            composeRule.runOnIdle {
                assertTrue(opened.isEmpty())
                assertNull(app.toast)
                assertEquals(group, holder.pendingStagedShareOpen?.groupIdHex)
                val block = BlockedUserFfi(peer, isPrivate = false, createdAtMs = 1L)
                val users = if (blocked) listOf(block) else emptyList()
                app.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, users), accountRef = account)
            }
            composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) { opened.isNotEmpty() || app.toast != null }
            composeRule.runOnIdle {
                if (blocked) {
                    assertTrue(opened.isEmpty())
                    assertEquals(
                        AppText.Resource(R.string.toast_notification_conversation_unavailable),
                        app.toast?.title,
                    )
                } else {
                    assertEquals(listOf(group to peer), opened.toList())
                    assertNull(app.toast)
                }
            }
        }
    }

    /** Mounts a share on a real activity and keeps the selected chat outside the controller's window. */
    private fun withStagedShare(
        target: PresentedChatRowFfi,
        peer: String? = null,
        verify: (ChatsController, MainShellStateHolder, ActivityScenario<ComponentActivity>) -> Unit,
    ) {
        val account = ConversationTimelineTestIds.ACCOUNT_REF
        val app = stagedShareApp(target, account)
        val holder = composeRule.runOnUiThread { MainShellStateHolder(app, SavedStateHandle()) }
        val controller =
            composeRule.runOnUiThread {
                ChatsController(app, account) { _, _ ->
                    val self = ConversationTimelineTestIds.ACCOUNT_ID
                    if (peer == null) emptyList() else memberRecordsFromIds(listOf(self, peer), self)
                }.apply {
                    isLoading = false
                    app.attachChatsController(this)
                }
            }
        try {
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                verify(controller, holder, scenario)
                composeRule.runOnIdle {
                    assertNull(holder.pendingStagedShareOpen)
                    assertTrue(controller.forwardTargets().isEmpty())
                }
            }
        } finally {
            composeRule.runOnUiThread {
                app.attachChatsController(null)
                holder.release()
                controller.onCleared()
                app.mutationsScope.cancel()
            }
        }
    }

    /** Exposes one chat to the picker and keyed lookup while keeping the loaded window empty. */
    private fun stagedShareApp(
        target: PresentedChatRowFfi,
        account: String,
    ): WhiteNoiseAppState {
        val app =
            conversationTimelineTestAppState(
                ScriptedConversationLiveSubscriptions(emptyList(), conversationTimelineTestGroup()).subscriptions,
                inMemoryShareDrafts = true,
            )
        app.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("The retained window is already loaded") },
                openChats = { _, _ -> error("The retained window is already loaded") },
                presentedChatList = { owner, _ -> if (owner == account) listOf(target) else emptyList() },
                presentedRowByGroup = { owner, id ->
                    target.takeIf { owner == account && id == target.row.groupIdHex }
                },
            )
        return app
    }

    /** Builds a group or a DM whose peer must be resolved from membership. */
    private fun presentedShareTarget(direct: Boolean = true): PresentedChatRowFfi {
        val group = notificationChatListRow()
        val row = if (direct) group.copy(groupName = "", conversationKind = ChatConversationKindFfi.DIRECT) else group
        val fallback = PresentationSourceFfi.GROUP_FALLBACK
        return PresentedChatRowFfi(
            row = row,
            draftVersion = null,
            preview = SelectedChatPreviewFfi.Empty,
            avatarAsset = null,
            presentation =
                ConversationPresentationFfi(
                    title = PresentationTextFfi.Literal(row.title),
                    avatar = SelectedAvatarFfi.Placeholder(row.groupIdHex, fallback),
                    titleSource = fallback,
                    avatarSource = fallback,
                    peerId = null,
                    resolution = PresentationResolutionFfi.FALLBACK,
                ),
            actions =
                ChatListRowActionsFfi(
                    canMarkRead = false,
                    canMarkUnread = false,
                    canPin = false,
                    canUnpin = false,
                    canMute = false,
                    canUnmute = false,
                    canArchive = false,
                    canRestore = false,
                    canStartLeave = false,
                    canDeleteLocal = false,
                ),
        )
    }

    /**
     * Uses external intents, background return and activity recreation to verify one task and newest-request ownership.
     */
    @Test
    fun repeatedExternalFileSharesReuseOneTaskAndKeepOnlyNewestRequest() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val targetContext = ApplicationProvider.getApplicationContext<Context>()
        val launchIntent =
            checkNotNull(targetContext.packageManager.getLaunchIntentForPackage(targetContext.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        targetContext.startActivity(launchIntent)
        val initial = awaitResumedMainActivity()
        val taskId = initial.taskId

        dispatchExternalShare("first.bin")
        val firstDelivery = awaitPendingShare("first.bin")
        val firstRequestId = checkNotNull(firstDelivery.pendingInboundShareRequestForTest).requestId
        assertEquals(taskId, firstDelivery.taskId)
        assertEquals(1, whiteNoiseTaskCount(targetContext))

        instrumentation.runOnMainSync { firstDelivery.moveTaskToBack(true) }
        dispatchExternalShare("second.bin")
        val secondDelivery = awaitPendingShare("second.bin")
        val secondRequest = checkNotNull(secondDelivery.pendingInboundShareRequestForTest)
        assertSame(firstDelivery, secondDelivery)
        assertTrue(secondRequest.requestId != firstRequestId)
        val secondStreamUri = secondRequest.payload.streamUris.single()
        assertEquals("second.bin", sharedName(secondStreamUri))
        assertEquals(
            "${targetContext.packageName}.private-share",
            secondStreamUri.authority,
        )
        assertEquals(1, whiteNoiseTaskCount(targetContext))

        instrumentation.runOnMainSync { secondDelivery.recreate() }
        val recreated =
            awaitResumedMainActivity(excluding = secondDelivery) { activity ->
                activity.pendingInboundShareRequestForTest?.let { request ->
                    request.requestId == secondRequest.requestId && request.payload.importReady
                } == true
            }
        assertNotSame(secondDelivery, recreated)
        assertEquals(secondRequest.requestId, recreated.pendingInboundShareRequestForTest?.requestId)
        assertEquals(1, whiteNoiseTaskCount(targetContext))

        instrumentation.runOnMainSync {
            recreated.acknowledgeInboundShareForTest(secondRequest.requestId)
            recreated.recreate()
        }
        val afterAcknowledgement = awaitResumedMainActivity(excluding = recreated)
        assertNull(afterAcknowledgement.pendingInboundShareRequestForTest)
        assertEquals(1, whiteNoiseTaskCount(targetContext))
    }

    /**
     * Verifies warm text and multi-file intents draw the picker before any
     * underlying route, preserve external URI grants, and return to the exact
     * prior in-memory route on committed Back.
     */
    @Test
    @ManualDeviceFixture
    fun warmTextAndMultipleFileSharesDrawPickerFirstAndCancelToThePriorRoute() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val targetContext = ApplicationProvider.getApplicationContext<Context>()
        val launchIntent =
            checkNotNull(targetContext.packageManager.getLaunchIntentForPackage(targetContext.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        targetContext.startActivity(launchIntent)
        val initial = awaitResumedMainActivity()
        val application = targetContext as WhiteNoiseApplication
        composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) {
            application.appState.phase != AppPhase.Bootstrapping
        }
        assumeTrue(
            "Requires an authenticated, unlocked device fixture",
            application.appState.phase == AppPhase.Ready && !application.appState.appLock.screenVisible,
        )
        val priorRoute = application.mainShellProcessState.selectedChat.value

        WarmResumeTrace.resetRenderedSurfaceFrames()
        dispatchExternalText("first-frame text")
        val textDelivery = awaitPendingText("first-frame text")
        assertPickerOwnsFirstDraw()
        instrumentation.runOnMainSync { textDelivery.onBackPressedDispatcher.onBackPressed() }
        awaitNoPendingShare(textDelivery)
        assertSame(priorRoute, application.mainShellProcessState.selectedChat.value)

        WarmResumeTrace.resetRenderedSurfaceFrames()
        dispatchExternalMultiple("first.bin", "second.bin")
        val multipleDelivery = awaitPendingStreams(listOf("first.bin", "second.bin"))
        val streams = checkNotNull(multipleDelivery.pendingInboundShareRequestForTest).payload.streamUris
        streams.forEach { uri ->
            targetContext.contentResolver.openInputStream(uri)?.use { input ->
                assertEquals(1, input.read())
            } ?: error("Missing retained read grant for $uri")
        }
        assertPickerOwnsFirstDraw()
        instrumentation.runOnMainSync { multipleDelivery.onBackPressedDispatcher.onBackPressed() }
        awaitNoPendingShare(multipleDelivery)
        assertSame(priorRoute, application.mainShellProcessState.selectedChat.value)
    }

    /** Real cross-UID grant boundary, private provider and destination recovery, without a signed-in fixture. */
    @Test
    fun privateImportSurvivesRevokedGrantAndDestinationStoreRecreation() =
        kotlinx.coroutines.runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val target = instrumentation.targetContext
            dispatchExternalMultiple("intake.md", "arbitrary.bin")
            val delivery = awaitPendingStreams(listOf("intake.md", "arbitrary.bin"))
            val imported = checkNotNull(delivery.pendingInboundShareRequestForTest)
            val files = PrivateShareFiles(target)
            assertTrue(imported.payload.importErrors.isEmpty())
            assertEquals(2, imported.payload.streamUris.size)
            val sources =
                listOf("intake.md", "arbitrary.bin").map { name ->
                    ExternalShareTestFileProvider.uriFor(
                        instrumentation.context,
                        java.io.File(instrumentation.context.cacheDir, name),
                    )
                }
            target.contentResolver
                .query(
                    sources.first(),
                    arrayOf("private_readable"),
                    null,
                    arrayOf(
                        imported.payload.streamUris
                            .first()
                            .toString(),
                    ),
                    null,
                )!!
                .use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals("A separate provider UID must not read private intake", 0, cursor.getInt(0))
                }
            sources.forEach { source ->
                target.contentResolver.query(source, arrayOf("revoke_read_grant"), null, null, null)!!.close()
                try {
                    target.contentResolver.openInputStream(source)
                    org.junit.Assert.fail("External grant should have been revoked")
                } catch (_: SecurityException) {
                }
            }
            imported.payload.streamUris.forEach { uri ->
                target.contentResolver.openInputStream(uri)!!.use { input ->
                    org.junit.Assert.assertArrayEquals(byteArrayOf(1, 2, 3), input.readBytes())
                }
            }
            assertEquals("text/markdown", target.contentResolver.getType(imported.payload.streamUris.first()))
            files.leases.saveShelf("disposable-account", "disposable-chat", imported.payload.streamUris)
            files.leases.releaseRequest(imported.requestId)
            assertEquals(
                imported.payload.streamUris,
                PrivateShareFiles(target).leases.loadShelf("disposable-account", "disposable-chat"),
            )
            assertTrue(files.leases.loadShelf("different-account", "disposable-chat").isEmpty())
            files.leases.saveShelf("disposable-account", "disposable-chat", emptyList())
            imported.payload.streamUris.forEach { assertNull(files.resolve(it)) }
            instrumentation.runOnMainSync { delivery.acknowledgeInboundShareForTest(imported.requestId) }
        }

    /** Large single and multiple external shares retain private retry bytes through grant revocation and recreation. */
    @Test
    @Suppress("LongMethod") // One sequence owns external grants, recreation, destination handoff and cleanup.
    fun largeDocumentsReachOwnedDestinationHandoffFromRealExternalIntents() =
        kotlinx.coroutines.runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val target = instrumentation.targetContext
            val bytes = 56L * 1024L * 1024L
            val token =
                java.util.UUID
                    .randomUUID()
                    .toString()
            for (names in listOf(listOf("$token-single.zip"), listOf("$token-first.zip", "$token-second.zip"))) {
                instrumentation.context.startActivity(
                    Intent(instrumentation.context, ExternalShareDispatchActivity::class.java)
                        .putExtra(ExternalShareDispatchActivity.EXTRA_TARGET_PACKAGE, target.packageName)
                        .putExtra(ExternalShareDispatchActivity.EXTRA_STREAM_NAMES, names.toTypedArray())
                        .putExtra(ExternalShareDispatchActivity.EXTRA_STREAM_BYTES, bytes)
                        .putExtra(ExternalShareDispatchActivity.EXTRA_SHARE_TEXT, "large-file caption")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                var delivery = awaitPendingStreams(names, timeoutMillis = 90_000L)
                val imported = checkNotNull(delivery.pendingInboundShareRequestForTest)
                val files = PrivateShareFiles(target)
                val account = "share-limit-test-$token"
                val groups = listOf("first-chat", "second-chat")
                try {
                    assertTrue(imported.payload.importErrors.isEmpty())
                    assertEquals(names.size, imported.payload.streamUris.size)
                    imported.payload.streamUris.forEach { uri ->
                        assertEquals(bytes, files.metadata(uri)!!.getLong("size"))
                        assertEquals("${target.packageName}.private-share", uri.authority)
                    }
                    names.forEach { name ->
                        val source =
                            ExternalShareTestFileProvider.uriFor(
                                instrumentation.context,
                                java.io.File(instrumentation.context.cacheDir, name),
                            )
                        target.contentResolver.query(source, arrayOf("revoke_read_grant"), null, null, null)!!.close()
                    }
                    val previous = delivery
                    instrumentation.runOnMainSync { previous.recreate() }
                    delivery =
                        awaitResumedMainActivity(excluding = previous, timeoutMillis = 90_000L) {
                            it.pendingInboundShareRequestForTest?.requestId == imported.requestId &&
                                it.pendingInboundShareRequestForTest?.payload?.importReady == true
                        }
                    assertEquals(imported, delivery.pendingInboundShareRequestForTest)
                    val handoff = ShareStagingStore()
                    val captions = mutableListOf<Triple<String, String, String>>()
                    val stager =
                        ShareInboundStager(
                            stageText = { selectedAccount, group, text ->
                                captions += Triple(selectedAccount, group, text)
                            },
                            shareStaging = handoff,
                            resolveMime = ::shareResolveMime,
                        )
                    val prepared = stager.prepare(target, imported.payload)
                    assertTrue(
                        retainShareAtDestination(target, account, groups, imported.payload) { dropped ->
                            assertEquals(0, dropped)
                            instrumentation.runOnMainSync {
                                stager.stagePreparedToChats(account, groups, prepared, account)
                            }
                            true
                        },
                    )
                    files.leases.releaseRequest(imported.requestId)
                    assertNull(handoff.consume("other-account", groups.first()))
                    groups.forEach { group ->
                        assertEquals(imported.payload.streamUris, handoff.consume(account, group)!!.documentUris)
                        assertNull(handoff.consume(account, group))
                        assertEquals(
                            imported.payload.streamUris,
                            PrivateShareFiles(target).leases.loadShelf(account, group),
                        )
                    }
                    assertEquals(groups.map { Triple(account, it, "large-file caption") }, captions)
                } finally {
                    files.leases.releaseRequest(imported.requestId)
                    groups.forEach { files.leases.saveShelf(account, it, emptyList()) }
                    instrumentation.runOnMainSync { delivery.acknowledgeInboundShareForTest(imported.requestId) }
                    names.forEach { java.io.File(instrumentation.context.cacheDir, it).delete() }
                }
                imported.payload.streamUris.forEach { assertNull(files.resolve(it)) }
            }
        }

    private fun dispatchExternalShare(streamName: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.context.startActivity(
            Intent(instrumentation.context, ExternalShareDispatchActivity::class.java)
                .putExtra(ExternalShareDispatchActivity.EXTRA_TARGET_PACKAGE, instrumentation.targetContext.packageName)
                .putExtra(ExternalShareDispatchActivity.EXTRA_STREAM_NAME, streamName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** Dispatches a text-only share from the separate instrumentation APK. */
    private fun dispatchExternalText(text: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.context.startActivity(
            Intent(instrumentation.context, ExternalShareDispatchActivity::class.java)
                .putExtra(ExternalShareDispatchActivity.EXTRA_TARGET_PACKAGE, instrumentation.targetContext.packageName)
                .putExtra(ExternalShareDispatchActivity.EXTRA_SHARE_TEXT, text)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** Dispatches multiple provider-backed streams with temporary external read grants. */
    private fun dispatchExternalMultiple(vararg streamNames: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.context.startActivity(
            Intent(instrumentation.context, ExternalShareDispatchActivity::class.java)
                .putExtra(ExternalShareDispatchActivity.EXTRA_TARGET_PACKAGE, instrumentation.targetContext.packageName)
                .putExtra(ExternalShareDispatchActivity.EXTRA_STREAM_NAMES, streamNames)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** Reads private provider display metadata so task assertions compare source names rather than generated URIs. */
    private fun sharedName(uri: android.net.Uri): String? {
        if (uri.authority?.endsWith(".private-share") != true) return uri.lastPathSegment
        return InstrumentationRegistry
            .getInstrumentation()
            .targetContext.contentResolver
            .query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }

    /** Waits for a completed import with the exact expected source name before asserting task reuse. */
    private fun awaitPendingShare(streamName: String): MainActivity =
        awaitResumedMainActivity { activity ->
            activity.pendingInboundShareRequestForTest
                ?.payload
                ?.streamUris
                ?.singleOrNull()
                ?.let(::sharedName) == streamName &&
                activity.pendingInboundShareRequestForTest?.payload?.importReady == true
        }

    /** Waits for the exact text request delivered through `onNewIntent`. */
    private fun awaitPendingText(text: String): MainActivity =
        awaitResumedMainActivity { activity ->
            activity.pendingInboundShareRequestForTest?.payload?.text == text
        }

    /** Waits until every ordered stream name is retained by the target Activity. */
    private fun awaitPendingStreams(
        streamNames: List<String>,
        timeoutMillis: Long = TIMEOUT_MILLIS,
    ): MainActivity =
        awaitResumedMainActivity(timeoutMillis = timeoutMillis) { activity ->
            activity.pendingInboundShareRequestForTest
                ?.payload
                ?.streamUris
                ?.map(::sharedName) == streamNames &&
                activity.pendingInboundShareRequestForTest?.payload?.importReady == true
        }

    /** Asserts actual draw evidence, not only synchronous intent state. */
    private fun assertPickerOwnsFirstDraw() {
        composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) {
            WarmResumeTrace.renderedSurfaceFrames().isNotEmpty()
        }
        val frames = WarmResumeTrace.renderedSurfaceFrames()
        assertEquals(
            "Unexpected rendered surface sequence: $frames",
            WarmResumeRenderedSurface.SharePicker,
            frames.first().surface,
        )
        composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) {
            composeRule.onAllNodesWithTag(SHARE_CHAT_PICKER_SCREEN_TEST_TAG).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(SHARE_CHAT_PICKER_SCREEN_TEST_TAG).assertExists()
    }

    /** Waits for dismissal to clear both one-shot and picker-owned in-memory state. */
    private fun awaitNoPendingShare(activity: MainActivity) {
        composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) {
            activity.pendingInboundShareRequestForTest == null
        }
    }

    /**
     * Polls the main-thread lifecycle with a deadline, excluding a replaced activity and retaining safe diagnostics.
     */
    private fun awaitResumedMainActivity(
        excluding: MainActivity? = null,
        timeoutMillis: Long = TIMEOUT_MILLIS,
        predicate: (MainActivity) -> Boolean = { true },
    ): MainActivity {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = SystemClock.uptimeMillis() + timeoutMillis
        var lastState = "no resumed MainActivity"
        while (SystemClock.uptimeMillis() < deadline) {
            composeRule.waitForIdle()
            instrumentation.waitForIdleSync()
            var match: MainActivity? = null
            instrumentation.runOnMainSync {
                val activities =
                    ActivityLifecycleMonitorRegistry
                        .getInstance()
                        .getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>()
                lastState =
                    activities.joinToString { activity ->
                        val request = activity.pendingInboundShareRequestForTest
                        val payload = request?.payload
                        "excluded=${activity === excluding}, ready=${payload?.importReady}, " +
                            "streams=${payload?.streamUris?.size}, errors=${payload?.importErrors}"
                    }
                match = activities.firstOrNull { activity -> activity !== excluding && predicate(activity) }
            }
            match?.let { return it }
            SystemClock.sleep(POLL_MILLIS)
        }
        error("Timed out waiting for the expected resumed MainActivity: $lastState")
    }

    private fun whiteNoiseTaskCount(context: Context): Int {
        val activityManager = context.getSystemService(ActivityManager::class.java)
        return activityManager.appTasks.count { task ->
            val info = task.taskInfo ?: return@count false
            info.baseActivity?.packageName == context.packageName ||
                info.topActivity?.packageName == context.packageName
        }
    }

    private companion object {
        const val TIMEOUT_MILLIS = 10_000L
        const val POLL_MILLIS = 50L
    }
}
