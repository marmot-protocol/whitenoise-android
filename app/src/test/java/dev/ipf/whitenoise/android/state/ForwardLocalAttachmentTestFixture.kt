@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.DiskByteCache
import dev.ipf.whitenoise.android.media.DiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageSelection
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchActionStates
import dev.ipf.whitenoise.android.ui.conversation.ConversationTimelineSelectionIndex
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerForwardActions
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerPage
import dev.ipf.whitenoise.android.ui.conversation.media.rememberMediaViewerForwardActions
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberMessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.observeBatchSelectionCache
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.spec.SecretKeySpec

internal val FORWARD_TEST_MEDIA_ID = "b4".repeat(32)
internal val FORWARD_TEST_SOURCE_MEDIA_ID = "c5".repeat(32)
internal val FORWARD_TEST_LOCATORLESS_PHOTO =
    MediaAttachmentReferenceFfi(
        locators = emptyList(),
        ciphertextSha256 = "e1".repeat(32),
        plaintextSha256 = "e2".repeat(32),
        nonceHex = "e3".repeat(12),
        fileName = "photo.png",
        mediaType = "image/png",
        version = EncryptedMediaVersionFfi.V1,
        sourceEpoch = 1uL,
        dim = null,
        thumbhash = null,
    )

/** Holds references to the three mounted production forward surfaces under test. */
internal class MountedForwardSurfaces(
    val selectedMessages: androidx.compose.runtime.snapshots.SnapshotStateMap<String, BatchMessageSelection>,
    val viewerPage: MediaViewerPage,
    val viewerEligibility: MutableState<ForwardEligibility?> = mutableStateOf(null),
    val pendingRemovedIds: MutableState<Set<String>> = mutableStateOf(emptySet()),
    val viewerOpen: MutableState<Boolean> = mutableStateOf(true),
    val batchActionStates: ConversationBatchActionStates = ConversationBatchActionStates(),
    var bubbleAvailability: MessageBubbleForwardAvailability? = null,
    var viewerActions: MediaViewerForwardActions? = null,
)

/** Mounts bubble forward availability, viewer actions, and batch selection observer over [conversation]. */
internal fun ComposeContentTestRule.mountForwardFixture(conversation: ConversationController): MountedForwardSurfaces {
    val mediaItem = conversation.timeline.single { it.record.messageIdHex == FORWARD_TEST_MEDIA_ID }
    val attachments = MessageAttachmentSet(conversation.attachmentsFor(mediaItem), emptyList())
    val mounted =
        MountedForwardSurfaces(
            selectedMessages = mutableStateMapOf(),
            viewerPage =
                MediaViewerPage(
                    messageIdHex = FORWARD_TEST_MEDIA_ID,
                    attachmentIndex = 0,
                    reference = FORWARD_TEST_LOCATORLESS_PHOTO,
                    mine = false,
                    sender = mediaItem.record.sender,
                    recordedAt = mediaItem.record.recordedAt,
                    groupIdHex = conversation.group.groupIdHex,
                ),
        )
    setContent {
        mounted.bubbleAvailability =
            rememberMessageBubbleForwardAvailability(
                item = mediaItem,
                editState = null,
                deleted = false,
                invalidated = false,
                persistedFailure = false,
                attachments = attachments,
                controller = conversation,
                appState = conversation.appState,
            )
        val actions = rememberMediaViewerForwardActions(conversation, conversation.appState)
        mounted.viewerActions = actions
        if (mounted.viewerOpen.value) {
            mounted.viewerEligibility.value = actions.eligibility(mounted.viewerPage)
        }
        val revisionState = conversation.appState.mediaCacheRevision.collectAsState()
        val selectable =
            projectSelectableMessages(conversation.timeline, conversation, eligibilityNowSeconds = 10uL)
        val index = ConversationTimelineSelectionIndex(conversation.timeline, lazyOf(selectable))
        val removed = mounted.pendingRemovedIds.value
        val edits = conversation.editsByTarget
        LaunchedEffect(conversation, removed, edits) {
            observeBatchSelectionCache(
                controller = conversation,
                selectedMessages = mounted.selectedMessages,
                timeline = index,
                pendingTimelineRemovedMessageIds = removed,
                eligibilityNowSeconds = 10uL,
                mediaCacheRevisionState = revisionState,
                actionStates = mounted.batchActionStates,
            )
        }
    }
    return mounted
}

/** Creates a conversation controller backed by a clean disk cache and a proxy MarmotInterface. */
internal fun createForwardLocalProbeController(
    controllers: MutableList<ConversationController>,
    allMethods: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
    sourceMessageIdHex: String? = null,
    extraRecords: List<dev.ipf.marmotkit.TimelineMessageRecordFfi> = emptyList(),
    onLocalAssets: suspend (List<AttachmentLocalTargetFfi>) -> List<AttachmentLocalAssetFfi>,
): ConversationController {
    val group = conversationTimelineTestGroup()
    val base = timelineRecord(FORWARD_TEST_MEDIA_ID, 2uL, plaintext = "")
    val mediaRecord =
        base.copy(
            media = MessageAttachments.acceptedOutcomes(listOf(FORWARD_TEST_LOCATORLESS_PHOTO)),
            sourceEpoch = FORWARD_TEST_LOCATORLESS_PHOTO.sourceEpoch,
            sourceMessageIdHex = sourceMessageIdHex ?: base.sourceMessageIdHex,
        )
    val allRecords = listOf(mediaRecord) + extraRecords
    val subscription = ScriptedConversationTimelineSubscription(timelinePage(*allRecords.toTypedArray()))
    val scripted = ScriptedConversationLiveSubscriptions(listOf(subscription), group)
    val appState = conversationTimelineTestAppState(scripted.subscriptions)
    val disk =
        DiskByteCache(
            Files.createTempDirectory("forward-local-probe").toFile(),
            maxBytes = 1024 * 1024,
            keyProvider = DiskByteCacheKeyProvider { SecretKeySpec(ByteArray(32) { 9 }, "AES") },
        )
    WhiteNoiseAppState::class.java
        .getDeclaredField("diskMediaCache")
        .apply { isAccessible = true }
        .set(appState, disk)
    val boundary =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { _, method, args ->
            val name = method.name.substringBefore('-')
            allMethods += name
            when (name) {
                "displayName" -> "Fixture"
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "attachmentLocalAssets" -> {
                    @Suppress("UNCHECKED_CAST")
                    val targets = args[2] as List<AttachmentLocalTargetFfi>
                    runBlocking { onLocalAssets(targets) }
                }
                else -> error("Unexpected native call: $name")
            }
        } as MarmotInterface
    WhiteNoiseAppState::class.java
        .getDeclaredField("marmotRuntime")
        .apply { isAccessible = true }
        .set(appState, AppMarmotRuntime("forward-local-probe-test", boundary))
    val created =
        ConversationController(
            appState = appState,
            initialGroup = group,
            initialMemberSnapshot = conversationTimelineMemberSnapshot(),
            groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
            startOnConstruction = true,
        )
    controllers += created
    awaitConversationCondition { created.timeline.size == allRecords.size }
    return created
}

/** Advances [appState]'s runtime generation counter as occurs when the Marmot runtime is replaced. */
internal fun bumpForwardTestRuntimeGeneration(appState: WhiteNoiseAppState) {
    val field = WhiteNoiseAppState::class.java.getDeclaredField("runtimeGeneration\$delegate")
    field.isAccessible = true
    val state = field.get(appState) as androidx.compose.runtime.MutableIntState
    state.intValue += 1
}
