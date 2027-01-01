package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** The Android saved-state registry may restore a recipient field, but never permission to send it. */
@PullRequestDeviceSmoke
class RecipientLookupRecreationTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val source = RecordingRecipientSearchSource()

    /** New message must drop the pending directory subscription when its Activity is replaced. */
    @Test
    fun newMessageRestoresOnlyTheQuery() = checkRecreation(Picker.NewMessage)

    /** Reopening the group picker with restored text must require a fresh tap. */
    @Test
    fun newGroupRestoresOnlyTheQuery() = checkRecreation(Picker.NewGroup)

    /** An existing group's member picker must follow the same privacy rule. */
    @Test
    fun addMembersRestoresOnlyTheQuery() = checkRecreation(Picker.AddMembers)

    /** Recreate the Activity during each kind of lookup. Only explicit taps may reach the recording source. */
    private fun checkRecreation(picker: Picker) {
        val app = pickerState()
        mount(picker, app)
        rule.onNode(hasSetTextAction()).performTextReplacement(ADDRESS)
        awaitAction("people.lookup.directory")
        assertEquals(emptyList<String>(), source.external)
        rule.onNodeWithTag("people.lookup.directory").performClick()
        rule.waitUntil(timeoutMillis = TIMEOUT) { source.directoryStreams.isNotEmpty() }
        val first = source.directoryStreams.single()

        restoreField(picker, app)
        rule.waitUntil(timeoutMillis = TIMEOUT) { first.closed }
        assertEquals(listOf(ADDRESS), source.directoryQueries.toList())
        assertEquals(emptyList<String>(), source.addressLookups.toList())

        rule.onNodeWithTag("people.lookup.address").performClick()
        rule.waitUntil(timeoutMillis = TIMEOUT) { source.addressLookups.isNotEmpty() }
        restoreField(picker, app)
        // No answer was supplied. The original waiter can only exit through cancellation.
        rule.waitUntil(timeoutMillis = TIMEOUT) { source.addressExits.isNotEmpty() }
        assertEquals(listOf(ADDRESS), source.addressExits.toList())
        assertEquals(listOf(ADDRESS), source.addressLookups.toList())
        assertEquals(listOf(ADDRESS), source.directoryQueries.toList())
    }

    /** Android restores the text. Submitting it from the keyboard still cannot authorize a network call. */
    private fun restoreField(
        picker: Picker,
        app: WhiteNoiseAppState,
    ) {
        rule.activityRule.scenario.recreate()
        mount(picker, app)
        awaitAction("people.lookup.address")
        rule.onNode(hasSetTextAction()).assertTextEquals(ADDRESS).performImeAction()
        rule.waitForIdle()
    }

    /** Wait for the picker to finish searching this device before interacting with a lookup action. */
    private fun awaitAction(tag: String) {
        rule.waitUntil(timeoutMillis = TIMEOUT) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Install the same screen in each Activity, letting Android restore the field through saved state. */
    private fun mount(
        picker: Picker,
        app: WhiteNoiseAppState,
    ) {
        rule.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                WhiteNoiseTheme {
                    CompositionLocalProvider(LocalRecipientSearchSource provides source) {
                        val selected = remember { mutableStateListOf<RecipientSearch.Candidate>() }
                        when (picker) {
                            Picker.NewMessage -> NewMessageScreen(app, {}, {}, { _, _ -> })
                            Picker.NewGroup -> NewGroupRecipientPickerScreen(app, selected, {}, {})
                            Picker.AddMembers ->
                                ContactPickerScreen(
                                    appState = app,
                                    title = "Add members",
                                    selected = selected,
                                    onBack = {},
                                    onConfirm = {},
                                    autoSelectResolvedIdentifier = true,
                                    reviewGroup = MemberReviewGroup("garden", "Garden club", colorSeed = "garden"),
                                )
                        }
                    }
                }
            }
        }
    }

    /** Use a synthetic account so a test never looks up a real contact. */
    private fun pickerState(): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val account =
            AccountSummaryFfi(
                label = "actor",
                accountIdHex = "aa".repeat(32),
                localSigning = true,
                externalSigning = false,
                signedOut = false,
                running = true,
                unlinked = false,
            )
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = listOf(account),
            activeAccountRef = account.label,
            profileReader = { null },
            profileRefreshRequest = {},
        )
    }

    private enum class Picker { NewMessage, NewGroup, AddMembers }

    private companion object {
        const val TIMEOUT = 5_000L
        const val ADDRESS = "alice@example.com"
    }
}
