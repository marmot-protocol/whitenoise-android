package dev.ipf.whitenoise.android.ui.medialibrary

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds.ACCOUNT_ID
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds.MESSAGE_A
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds.MESSAGE_B
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.MessageHidePreferences
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Touch input and loading status on the mounted Links route while a local history page is held. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class SharedLinksFirstResultsDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    /** Attachment tabs defer the full read, then the first link remains actionable while older pages are held. */
    @Test
    fun keepsKnownLinkActionableUntilOlderPageArrives() {
        val context = compose.activity.applicationContext
        val fixtureName = "shared-links-device-${UUID.randomUUID()}"
        val pages = parsePages(context, fixtureName)
        val app = compose.runOnIdle { localState(context, fixtureName, pages) }
        val controller =
            compose.runOnIdle {
                ConversationController(app, conversationTimelineTestGroup(), startOnConstruction = false)
            }
        val attachmentCategories = setOf(AttachmentCategoryFfi.IMAGE, AttachmentCategoryFfi.AUDIO)
        var mounted by mutableStateOf(true)
        var jumpedTo: String? = null
        try {
            compose.setContent {
                WhiteNoiseTheme {
                    if (mounted) {
                        SharedLinksTestRoute(controller, app, attachmentCategories) {
                            jumpedTo = it
                        }
                    }
                }
            }
            val shared = compose.activity.getString(R.string.shared_content_in_chat)
            compose.waitUntil(WAIT_MS) { compose.onAllNodesWithText(shared).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(shared).assertIsDisplayed().performTouchInput { click() }
            compose.onNodeWithTag("shared.category.Media").assertIsSelected()
            // Details offered Shared from the attachments, so the search for links began when Shared opened. The Links
            // tab moves the tabs after it, so a tap must wait for it.
            compose.waitUntil(WAIT_MS) {
                compose.onAllNodesWithTag("shared.category.Links").fetchSemanticsNodes().isNotEmpty()
            }
            pages.holdFullRead()
            compose.onNodeWithTag("shared.category.Voice").performTouchInput { click() }.assertIsSelected()
            val startedOnAttachmentTab = pages.fullReadStarted.await(500, TimeUnit.MILLISECONDS)
            assertFalse("Attachment tabs started the full scan", startedOnAttachmentTab)
            assertEquals("Attachment tabs read an older page", 1L, pages.olderPageStarted.count)
            compose.onNodeWithTag("shared.category.Links").performTouchInput { click() }.assertIsSelected()
            pages.releaseFullRead.countDown()
            compose.waitUntil(WAIT_MS) { pages.olderPageStarted.count == 0L }

            compose.onNodeWithText(NEWEST_HOST).assertIsDisplayed()
            val loading = compose.activity.getString(R.string.shared_content_loading)
            compose
                .onNodeWithText(loading)
                .assertIsDisplayed()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            compose.onNodeWithText(OLDER_HOST).assertDoesNotExist()
            useKnownLink()
            compose.runOnIdle { assertEquals(MESSAGE_B, jumpedTo) }

            pages.releaseOlderPage.countDown()
            compose.waitUntil(WAIT_MS) { compose.onAllNodesWithText(loading).fetchSemanticsNodes().isEmpty() }
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(OLDER_HOST))
            compose.onNodeWithText(OLDER_HOST).assertIsDisplayed()
        } finally {
            pages.close()
            compose.runOnIdle {
                mounted = false
                controller.onCleared()
            }
            compose.waitForIdle()
            context.deleteSharedPreferences(fixtureName)
        }
    }

    /** Opens the confirmation without launching a browser, then verifies the source-message action. */
    private fun useKnownLink() {
        val activity = compose.activity
        val confirmation = activity.getString(R.string.link_confirm_title)
        compose.onNodeWithText(NEWEST_HOST).performTouchInput { click() }
        compose.onNodeWithText(confirmation).assertIsDisplayed()
        compose.onNodeWithText(activity.getString(R.string.cancel)).performTouchInput { click() }
        compose.waitUntil(WAIT_MS) { compose.onAllNodesWithText(confirmation).fetchSemanticsNodes().isEmpty() }
        compose
            .onNodeWithText(activity.getString(R.string.shared_content_go_to_message))
            .assertIsDisplayed()
            .performTouchInput { click() }
    }
}

private const val WAIT_MS = 8_000L
private const val NEWEST_HOST = "example.com"
private const val OLDER_HOST = "example.net"

/** Uses the packaged Markdown parser with a disposable root and no running accounts. */
private fun parsePages(
    context: Context,
    fixtureName: String,
): SharedLinksHistoryFixture {
    MarmotAndroid.initialize(context)
    val root = File(context.cacheDir, fixtureName).apply { mkdirs() }
    try {
        return Marmot(root.absolutePath, emptyList(), marmotDeploymentWhiteNoise()).use { parser ->
            val newestUrl = "https://$NEWEST_HOST/path"
            val olderUrl = "https://$OLDER_HOST/path"
            val newest =
                timelineRecord(MESSAGE_B, 20uL, plaintext = newestUrl)
                    .copy(contentTokens = parser.parseMarkdown(newestUrl))
            val older =
                timelineRecord(MESSAGE_A, 10uL, plaintext = olderUrl)
                    .copy(contentTokens = parser.parseMarkdown(olderUrl))
            SharedLinksHistoryFixture(
                TimelinePageFfi(listOf(newest), hasMoreBefore = true, hasMoreAfter = false),
                timelinePage(older),
            )
        }
    } finally {
        root.deleteRecursively()
    }
}

/** Gives the synthetic account its own preferences and draft store. */
private fun localState(
    context: Context,
    fixtureName: String,
    pages: SharedLinksHistoryFixture,
) = WhiteNoiseAppState(
    context = context,
    draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
    accountIdHexResolver = { ACCOUNT_ID },
    accounts = listOf(AccountSummaryFfi(fixtureName, ACCOUNT_ID, true, false, false, true, false)),
    activeAccountRef = fixtureName,
    profileReader = { null },
    profileDisplayNameReader = { null },
    profileRefreshRequest = {},
    preferences = context.getSharedPreferences(fixtureName, Context.MODE_PRIVATE),
    schedulePushWakeRecovery = { false },
    marmotRuntimeFactory = { error("Shared Links fixture must stay offline") },
    initialMarmotRuntime = AppMarmotRuntime(fixtureName, localRuntime(fixtureName, pages)),
).apply {
    val hideKey = checkNotNull(MessageHidePreferences.preferenceKey(fixtureName, GROUP_ID))
    hiddenMessageIdsByAccountGroup.getOrPut(hideKey) { mutableStateOf(emptySet()) }
}

private fun localRuntime(
    fixtureName: String,
    pages: SharedLinksHistoryFixture,
): MarmotInterface =
    Proxy.newProxyInstance(
        MarmotInterface::class.java.classLoader,
        arrayOf(MarmotInterface::class.java),
    ) { proxy, method, args ->
        when (method.name.substringBefore('-')) {
            "timelineMessages" -> {
                check(args != null && args[0] == fixtureName)
                pages.page(args[1] as TimelineMessageQueryFfi)
            }
            "toString" -> "Shared Links fixture"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.firstOrNull()
            else -> error("Unexpected Shared Links fixture call ${method.name}")
        }
    } as MarmotInterface
