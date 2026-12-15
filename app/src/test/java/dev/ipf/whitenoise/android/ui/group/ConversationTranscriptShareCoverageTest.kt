package dev.ipf.whitenoise.android.ui.group

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.content.IntentCompat
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.FileProviderStrategyCacheRule
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowActivity.IntentForResult
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ConversationTranscriptShareCoverageTest {
    @get:Rule val strategyCache = FileProviderStrategyCacheRule()

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** The group-details action leaves its readable JSON available when the platform hands off the share. */
    @Test
    fun sharedTranscriptIsReadableAfterChooserHandoff() {
        val activity = composeRule.activity
        registerReceiver(activity)
        showDetails()

        shareTranscript()
        val started = awaitChooser()
        val send =
            checkNotNull(IntentCompat.getParcelableExtra(started.intent, Intent.EXTRA_INTENT, Intent::class.java))
        val uri = checkNotNull(IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, Uri::class.java))
        if (started.requestCode >= 0) {
            // Android returns this immediately for NEW_TASK and receivers may open the URI later.
            composeRule.runOnUiThread {
                activity.activityResultRegistry.dispatchResult(started.requestCode, Activity.RESULT_CANCELED, null)
            }
        }

        val source = checkNotNull(activity.contentResolver.openInputStream(uri))
        val json = source.bufferedReader().use { it.readText() }
        assertEquals(DETAILS_GROUP_NAME, JSONObject(json).getString("group_name"))
        assertEquals(Intent.ACTION_CHOOSER, started.intent.action)
        assertEquals("application/json", send.type)
        assertEquals(uri, send.clipData?.getItemAt(0)?.uri)
        assertTrue((send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
        assertTrue(started.requestCode < 0)
    }

    /** An unavailable external recipient produces an error and discards the unpublished export. */
    @Test
    fun shareWithNoRecipientRemovesStagedTranscript() {
        val fixture = showDetails()
        shareTranscript()
        val expectedTitle = AppText.Resource(R.string.toast_couldnt_export_transcript)
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.runOnIdle { fixture.appState.toast?.title == expectedTitle }
        }

        val activity = composeRule.activity
        val expectedDetail = AppText.Plain(activity.getString(R.string.no_share_target_available))
        composeRule.runOnIdle { assertEquals(expectedDetail, fixture.appState.toast?.detail) }
        val cache = File(activity.cacheDir, "transcripts")
        assertTrue(cache.isDirectory)
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    /**
     * Opens Developer tools and waits for its share action to enter the semantics tree. The fixture's attachment
     * history loads asynchronously and inserts the shared-content row above Developer tools, so the tap waits for that
     * row; otherwise it can land where the row was before the list moved.
     */
    private fun shareTranscript() {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("chat_info.shared_media").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("chat_info.developer_tools").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("chat_info.share_transcript").fetchSemanticsNodes().size == 1
        }
        composeRule.onNodeWithTag("chat_info.share_transcript").performScrollTo().performClick()
    }

    /** Opens the real group details screen with transcript actions active. */
    private fun showDetails(): GroupDetailsTestController {
        val fixture =
            detailsController(detailsGroup(), identity = GroupDetailsIdentityFixture(marmotRuntime = runtime()))
        composeRule.runOnUiThread { fixture.appState.updateDeveloperMode(true) }
        composeRule.setUiOtherContent {
            GroupDetailsScreen(fixture.appState, fixture.controller, onBack = {}, onLeft = {})
        }
        // Let documentHistoryRuntime()'s async shared-content lookup settle before scrolling to Developer tools.
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("chat_info.shared_media").fetchSemanticsNodes().size == 1
        }
        return fixture
    }

    /** Waits for the real staging coroutine to reach the Android activity boundary. */
    private fun awaitChooser(): IntentForResult {
        var started: IntentForResult? = null
        composeRule.waitUntil(timeoutMillis = 5_000) {
            started = shadowOf(composeRule.activity).nextStartedActivityForResult
            started != null
        }
        return checkNotNull(started)
    }

    /** Makes a matching synthetic external recipient visible to the outbound chooser. */
    private fun registerReceiver(activity: ComponentActivity) {
        val share = Intent(Intent.ACTION_SEND).setType("application/json")
        val receiver =
            ResolveInfo().apply {
                activityInfo =
                    ActivityInfo().apply {
                        packageName = "example.transcript.receiver"
                        name = "example.transcript.receiver.ReceiveActivity"
                    }
            }
        shadowOf(activity.packageManager).addResolveInfoForIntent(share, receiver)
    }

    /** Supplies a disposable group's empty native timeline while delegating other details reads. */
    private fun runtime(): AppMarmotRuntime {
        val base = documentHistoryRuntime()
        val emptyTimeline = TimelinePageFfi(messages = emptyList(), hasMoreBefore = false, hasMoreAfter = false)
        val native =
            object : MarmotInterface by base.marmot {
                /** Returns the complete timeline for the disposable group. */
                override fun timelineMessages(
                    accountRef: String,
                    query: TimelineMessageQueryFfi,
                ): TimelinePageFfi = emptyTimeline
            }
        return base.copy(marmot = native)
    }
}
