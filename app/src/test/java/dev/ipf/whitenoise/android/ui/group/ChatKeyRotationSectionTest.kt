package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.state.TransientNotice
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.ui.common.ExplanationHost
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeHost
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeScope
import dev.ipf.whitenoise.android.ui.common.TopNoticeHost
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Verifies the production rotation row's click and accessibility contracts. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ChatKeyRotationSectionTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private var clicks = 0

    /** The merged action node reads the title and clarification and dispatches a tap. */
    @Test
    fun clickSchedulesRotationAndMergedNodeIncludesBothLabels() {
        render()
        composeRule
            .onNodeWithTag(CHAT_KEY_ROTATION_TAG)
            .assertTextContains(context.getString(R.string.chat_rotate_encryption_keys))
            .assertTextContains(context.getString(R.string.chat_rotate_encryption_keys_subtitle))
            .performClick()
        assertEquals(1, clicks)
    }

    /** Another mutation can disable the row without hiding its explanation. */
    @Test
    fun disabledActionCannotDispatch() {
        render(enabled = false)
        val node = composeRule.onNodeWithTag(CHAT_KEY_ROTATION_TAG)
        node.assertIsNotEnabled().performClick()
        val explain =
            node
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
                .single { it.label == context.getString(R.string.explanation_action_explain) }
        composeRule.runOnIdle { assertTrue(explain.action()) }
        composeRule.onNodeWithTag("explanation.sheet").assertIsDisplayed()
        composeRule
            .onNodeWithTag("explanation.body")
            .assertTextEquals(context.getString(R.string.explanation_chat_info_rotate_encryption_keys))
        assertEquals(0, clicks)
    }

    /** Busy state disables the action even if the caller still supplies enabled=true. */
    @Test
    fun progressIsAnnouncedAndPreventsAnotherTap() {
        render(inProgress = true)
        val inProgressLabel = context.getString(R.string.button_in_progress)
        composeRule
            .onNodeWithTag(CHAT_KEY_ROTATION_TAG)
            .assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, inProgressLabel))
            .performClick()
        assertEquals(0, clicks)
    }

    /** Group wiring hides when ineligible, disables on sibling mutations, and dispatches rotation. */
    @Test
    fun groupContentGatesEligibilityAndDispatchesMutation() {
        val eligible = mutableStateOf(false)
        val blocked = mutableStateOf(false)
        val activeMutation = mutableStateOf<GroupMutationAction?>(null)
        val dispatched = mutableListOf<GroupMutationAction>()
        composeRule.setContent {
            WhiteNoiseTheme {
                ExplanationHost {
                    Surface {
                        ChatKeyRotationGroupContent(
                            eligible = eligible.value,
                            mutationsBlocked = blocked.value,
                            activeMutation = activeMutation.value,
                            onRunMutation = { dispatched += it },
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithTag(CHAT_KEY_ROTATION_TAG).assertDoesNotExist()

        composeRule.runOnIdle {
            eligible.value = true
            blocked.value = true
            activeMutation.value = GroupMutationAction.Leave
        }
        composeRule.onNodeWithTag(CHAT_KEY_ROTATION_TAG).assertIsNotEnabled().performClick()
        assertTrue(dispatched.isEmpty())

        composeRule.runOnIdle {
            activeMutation.value = GroupMutationAction.RotateEncryptionKeys
        }
        val inProgressLabel = context.getString(R.string.button_in_progress)
        composeRule
            .onNodeWithTag(CHAT_KEY_ROTATION_TAG)
            .assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, inProgressLabel))

        composeRule.runOnIdle {
            blocked.value = false
            activeMutation.value = null
        }
        composeRule.onNodeWithTag(CHAT_KEY_ROTATION_TAG).performClick()
        assertEquals(listOf(GroupMutationAction.RotateEncryptionKeys), dispatched)
    }

    /** TalkBack's Explain action opens the standard explanation without scheduling a rotation. */
    @Test
    fun accessibilityExplanationShowsTheCompleteBody() {
        render()
        val explain =
            composeRule
                .onNodeWithTag(CHAT_KEY_ROTATION_TAG)
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
                .single { it.label == context.getString(R.string.explanation_action_explain) }
        composeRule.runOnIdle { assertTrue(explain.action()) }
        composeRule.onNodeWithTag("explanation.sheet").assertIsDisplayed()
        composeRule
            .onNodeWithTag("explanation.body")
            .assertTextEquals(context.getString(R.string.explanation_chat_info_rotate_encryption_keys))
        assertEquals(0, clicks)
    }

    /** Settings keeps the surrounding conversation scope, so rotation feedback appears only for its chat. */
    @Test
    fun settingsScaffoldInheritsConversationNoticeScope() {
        val destination = ConversationNoticeDestination("account", "group")
        val visibleScope = mutableStateOf(destination)
        val notice =
            TransientNotice(
                id = 1L,
                title = AppText.Resource(R.string.toast_key_rotation_scheduled),
                conversation = destination,
                kind = TransientNoticeKind.Confirmation,
            )
        val host = TopNoticeHost(SnackbarHostState(), notice = { notice })
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(
                    LocalTopNoticeHost provides host,
                    LocalTopNoticeScope provides visibleScope.value,
                ) {
                    SettingsScaffold(title = "Chat settings", onBack = {}) {
                        ChatKeyRotationSection(true, false, onRotate = {})
                    }
                }
            }
        }
        val confirmation = context.getString(R.string.toast_key_rotation_scheduled)
        composeRule.onNodeWithText(confirmation).assertIsDisplayed()
        composeRule.runOnIdle { visibleScope.value = destination.copy(groupIdHex = "other-group") }
        composeRule.onNodeWithText(confirmation).assertDoesNotExist()
    }

    /** Uses the same explanation host and theme as settings. */
    private fun render(
        enabled: Boolean = true,
        inProgress: Boolean = false,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                ExplanationHost {
                    Surface {
                        ChatKeyRotationSection(enabled, inProgress, onRotate = { clicks++ })
                    }
                }
            }
        }
    }
}
