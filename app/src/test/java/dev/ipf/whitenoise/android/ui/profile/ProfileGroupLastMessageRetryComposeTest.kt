package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.ProfileGroupContext
import dev.ipf.whitenoise.android.state.ProfileGroupLastMessageResult
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Retry after a settled failure must run in the composition scope (#4892). The previous wiring
 * launched reads into the starting LaunchedEffect's scope, which had already completed by the
 * time Retry was pressed, stranding the row on Loading forever.
 */
@RunWith(RobolectricTestRunner::class)
class ProfileGroupLastMessageRetryComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Exercises the Retry button after the first Compose effect has completed. */
    @Test fun retryAfterUnavailablePublishesTheSuccessfulResult() {
        var calls = 0
        val appState =
            UiOtherFixtures.appState(
                ApplicationProvider.getApplicationContext(),
                activeAccountRef = "account",
            )
        composeRule.setUiOtherContent {
            val controller =
                rememberProfileGroupLastMessageController(
                    appState = appState,
                    context = CONTEXT,
                    presentationId = 1L,
                    canApply = { true },
                    find = { _, _ ->
                        calls++
                        if (calls == 1) {
                            ProfileGroupLastMessageResult.Unavailable
                        } else {
                            ProfileGroupLastMessageResult.Found(
                                messageIdHex = MESSAGE_ID,
                                timelineAt = TIMELINE_AT_SECONDS,
                                preview = "hello",
                                expiresAtMillis = null,
                            )
                        }
                    },
                )
            Column {
                Text(
                    when (controller.state) {
                        ProfileGroupLastMessageUiState.Loading -> "HARNESS_LOADING"
                        is ProfileGroupLastMessageUiState.Found -> "HARNESS_FOUND"
                        ProfileGroupLastMessageUiState.Exhausted -> "HARNESS_EXHAUSTED"
                        ProfileGroupLastMessageUiState.Unavailable -> "HARNESS_UNAVAILABLE"
                    },
                )
                Button(onClick = controller::retry) { Text("HARNESS_RETRY") }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("HARNESS_UNAVAILABLE").assertIsDisplayed()
        composeRule.onNodeWithText("HARNESS_RETRY").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("HARNESS_FOUND").assertIsDisplayed()
        assertEquals(2, calls)
    }

    private companion object {
        val CONTEXT = ProfileGroupContext("account", "aa".repeat(32), "bb".repeat(32))
        const val MESSAGE_ID = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val TIMELINE_AT_SECONDS = 1_700_000_000uL
    }
}
