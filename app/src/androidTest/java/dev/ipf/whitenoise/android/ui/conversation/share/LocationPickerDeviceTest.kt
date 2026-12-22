package dev.ipf.whitenoise.android.ui.conversation.share

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** Drives the production picker and its real map view offline, as the conversation screen hosts it. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class LocationPickerDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var open by mutableStateOf(true)
    private val picks = CopyOnWriteArrayList<SharedLocation>()
    private val dismissals = AtomicInteger()

    private val close get() = rule.activity.getString(R.string.close)
    private val send get() = rule.activity.getString(R.string.location_send_this)
    private val notFound get() = rule.activity.getString(R.string.location_not_found)
    private val useCurrent get() = rule.activity.getString(R.string.location_use_current)

    /** A lookup without a position says so, keeps Send off and leaves recenter available. */
    @Test
    fun failedLookupSaysSoSendsNothingAndClosesOnDismiss() {
        val completed = CountDownLatch(1)
        show { _, _ ->
            completed.countDown()
            null
        }
        rule.waitUntil(WAIT_MS) { completed.count == 0L && lookupProgress().fetchSemanticsNodes().isEmpty() }
        rule.onNodeWithText(notFound).assertIsDisplayed()
        rule.onNodeWithContentDescription(useCurrent).assertIsEnabled()
        rule.onNodeWithText(send).assertIsNotEnabled()
        rule.onNodeWithContentDescription(close).performClick()

        rule.waitUntil(WAIT_MS) { dismissals.get() == 1 }
        rule.waitForIdle()
        assertTrue(picks.isEmpty())
    }

    /** Closing cancels the in-flight lookup and never delivers a location to the conversation. */
    @Test
    fun closingDuringLookupCancelsItWithoutSending() {
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        show { _, _ ->
            entered.countDown()
            try {
                awaitCancellation()
            } finally {
                cancelled.countDown()
            }
        }
        // Waiting through the rule keeps the picker's frames and effects running.
        rule.waitUntil(WAIT_MS) { entered.count == 0L }
        lookupProgress().assertCountEquals(1)
        rule.onNodeWithText(notFound).assertDoesNotExist()
        rule.onNodeWithContentDescription(useCurrent).assertIsEnabled()
        rule.onNodeWithText(send).assertIsNotEnabled()

        rule.onNodeWithContentDescription(close).performClick()

        rule.waitUntil(WAIT_MS) { cancelled.count == 0L }
        rule.waitForIdle()
        assertEquals(1, dismissals.get())
        assertTrue(picks.isEmpty())
    }

    @Test
    fun locatedPointSurvivesAHostStopAndIsTheOneSent() {
        show(amoled = false) { _, _ -> HERE }
        rule.waitUntil(WAIT_MS) { runCatching { rule.onNodeWithText(send).assertIsEnabled() }.isSuccess }

        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        rule.onNodeWithText(send).assertIsEnabled().performClick()

        rule.waitUntil(WAIT_MS) { picks.isNotEmpty() }
        val picked = picks.single()
        assertEquals(HERE.latitude, picked.latitude, COORDINATE_TOLERANCE)
        assertEquals(HERE.longitude, picked.longitude, COORDINATE_TOLERANCE)
    }

    /** Finds the lookup indicator even when the recenter button merges its content. */
    private fun lookupProgress() =
        rule.onAllNodes(
            SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate),
            useUnmergedTree = true,
        )

    /** Mirrors the conversation screen: dismiss and pick both close the picker. */
    private fun show(
        amoled: Boolean = true,
        lookup: suspend (Context, Boolean) -> SharedLocation?,
    ) {
        rule.setContent {
            if (!open) return@setContent
            WhiteNoiseTheme(darkTheme = true, amoled = amoled) {
                LocationPickerScreen(
                    hasFineGrant = true,
                    onDismiss = {
                        dismissals.incrementAndGet()
                        open = false
                    },
                    onPick = { location ->
                        picks += location
                        open = false
                    },
                    useDataConnection = false,
                    locationLookup = lookup,
                )
            }
        }
    }

    private companion object {
        val HERE = SharedLocation(latitude = 52.37403, longitude = 4.88969, accuracyMeters = 12)
        const val COORDINATE_TOLERANCE = 1e-6
        const val WAIT_MS = 10_000L
    }
}
