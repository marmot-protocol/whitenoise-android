package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotFixtures.actions
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotFixtures.people
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotFixtures.state
import dev.ipf.whitenoise.android.ui.common.LocalReadyPeople
import dev.ipf.whitenoise.android.ui.common.ReadyPeople
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** People you follow in every state, plus its entry row on New message. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class FriendsOnMarmotScreenshotTest {
    @get:Rule val rule = createComposeRule()

    /** Finished check: muted summary, the ready list with a long name, and the explainer. */
    @Test fun populatedLight() = capture("friends_on_marmot_populated_light", Populated)

    @Test fun populatedAmoled() = capture("friends_on_marmot_populated_amoled", Populated, Theme.Amoled)

    @Test fun populatedLargeRtl() = capture("friends_on_marmot_populated_large_rtl", Populated, Theme.LargeRtl)

    /** Checking with some results: the count and bar in the ready heading above the rows found so far. */
    @Test fun checkingSomeLight() = capture("friends_on_marmot_checking_some_light", CheckingSome)

    @Test fun checkingSomeAmoled() = capture("friends_on_marmot_checking_some_amoled", CheckingSome, Theme.Amoled)

    @Test
    fun checkingSomeLargeRtl() = capture("friends_on_marmot_checking_some_large_rtl", CheckingSome, Theme.LargeRtl)

    /** Checking with nothing ready yet: the plain ready heading with its count and bar. */
    @Test fun checkingZeroLight() = capture("friends_on_marmot_checking_zero_light", CheckingZero)

    @Test fun checkingZeroAmoled() = capture("friends_on_marmot_checking_zero_amoled", CheckingZero, Theme.Amoled)

    @Test
    fun checkingZeroLargeRtl() = capture("friends_on_marmot_checking_zero_large_rtl", CheckingZero, Theme.LargeRtl)

    /** Finished with nobody ready: state page with Invite friends. */
    @Test fun noneReadyLight() = capture("friends_on_marmot_none_ready_light", NoneReady)

    @Test fun noneReadyAmoled() = capture("friends_on_marmot_none_ready_amoled", NoneReady, Theme.Amoled)

    @Test fun noneReadyLargeRtl() = capture("friends_on_marmot_none_ready_large_rtl", NoneReady, Theme.LargeRtl)

    /** The account follows nobody. */
    @Test fun noFollowsLight() = capture("friends_on_marmot_no_follows_light", NoFollows)

    @Test fun noFollowsAmoled() = capture("friends_on_marmot_no_follows_amoled", NoFollows, Theme.Amoled)

    @Test fun noFollowsLargeRtl() = capture("friends_on_marmot_no_follows_large_rtl", NoFollows, Theme.LargeRtl)

    /** Some relays did not answer: the callout with Try again above the ready rows. */
    @Test fun partialLight() = capture("friends_on_marmot_partial_light", Partial)

    @Test fun partialAmoled() = capture("friends_on_marmot_partial_amoled", Partial, Theme.Amoled)

    @Test fun partialLargeRtl() = capture("friends_on_marmot_partial_large_rtl", Partial, Theme.LargeRtl)

    /** Nobody could be checked (offline): no claim that nobody is ready, only the summary and Try again. */
    @Test fun unansweredLight() = capture("friends_on_marmot_unanswered_light", Unanswered)

    @Test fun unansweredAmoled() = capture("friends_on_marmot_unanswered_amoled", Unanswered, Theme.Amoled)

    @Test fun unansweredLargeRtl() = capture("friends_on_marmot_unanswered_large_rtl", Unanswered, Theme.LargeRtl)

    /** A host failure keeps the cached ready rows under the error banner. */
    @Test fun errorLight() = capture("friends_on_marmot_error_light", Error)

    @Test fun errorAmoled() = capture("friends_on_marmot_error_amoled", Error, Theme.Amoled)

    @Test fun errorLargeRtl() = capture("friends_on_marmot_error_large_rtl", Error, Theme.LargeRtl)

    /** New message leads its action group with People you follow and the last known ready count. */
    @Test fun newMessageEntryLight() = captureEntry("friends_on_marmot_new_message_entry_light")

    @Test fun newMessageEntryAmoled() = captureEntry("friends_on_marmot_new_message_entry_amoled", Theme.Amoled)

    /** A followed person MDK reports ready carries the Ready to chat icon after the name; the other follow does not. */
    @Test fun newMessageReadyLight() = captureEntry("friends_on_marmot_new_message_ready_light", ready = true)

    @Test
    fun newMessageReadyAmoled() = captureEntry("friends_on_marmot_new_message_ready_amoled", Theme.Amoled, ready = true)

    @Test
    fun newMessageReadyLargeRtl() {
        captureEntry("friends_on_marmot_new_message_ready_large_rtl", Theme.LargeRtl, ready = true)
    }

    private enum class Theme { Light, Amoled, LargeRtl }

    private class Fixture(
        val state: FriendsOnMarmotState,
        val people: List<NewMessagePerson>,
    )

    private fun capture(
        name: String,
        fixture: Fixture,
        theme: Theme = Theme.Light,
    ) = record(name, theme) {
        FriendsOnMarmotContent(fixture.state, fixture.people, creatingHex = null, error = null, actions = actions())
    }

    private fun captureEntry(
        name: String,
        theme: Theme = Theme.Light,
        ready: Boolean = false,
    ) = record(name, theme) {
        val rows = people(2)
        val readyIds = if (ready) listOf(rows.first().candidate.accountIdHex) else emptyList()
        val readyPeople = ReadyPeople.of(readyIds, ownAccountIdHex = null)
        CompositionLocalProvider(LocalReadyPeople provides readyPeople) { newMessage(rows) }
    }

    @Composable
    private fun newMessage(rows: List<NewMessagePerson>) =
        NewMessageContent(
            TextFieldState(""),
            rows,
            RecipientUserSearchState(),
            resolvingIdentifier = false,
            connectQrEnabled = true,
            creatingHex = null,
            error = null,
            actions = NewMessageActions({}, {}, {}, {}, {}, {}, {}, { _, _ -> }, { _, _ -> }, {}),
            isValidNpub = { true },
            friendsEntry = FriendsOnMarmotEntry(readyCount = 5),
        )

    private fun record(
        name: String,
        theme: Theme,
        content: @Composable () -> Unit,
    ) {
        val rtl = theme == Theme.LargeRtl
        val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
        rule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                WhiteNoiseTheme(
                    darkTheme = theme == Theme.Amoled,
                    amoled = theme == Theme.Amoled,
                    fontScale = if (rtl) 1.6f else 1f,
                    content = content,
                )
            }
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    private companion object {
        val Populated = Fixture(state(FriendsOnMarmotPhase.Done, total = 240, ready = 4), people(4))
        val CheckingSome =
            Fixture(state(FriendsOnMarmotPhase.Checking, total = 240, ready = 2, checked = 100), people(2))
        val CheckingZero =
            Fixture(state(FriendsOnMarmotPhase.Checking, total = 120, ready = 0, checked = 20), emptyList())
        val NoneReady = Fixture(state(FriendsOnMarmotPhase.Done, total = 12, ready = 0), emptyList())
        val NoFollows = Fixture(state(FriendsOnMarmotPhase.Done, total = 0, ready = 0), emptyList())
        val Partial = Fixture(state(FriendsOnMarmotPhase.Done, total = 40, ready = 3, failed = 3), people(3))
        val Unanswered =
            Fixture(state(FriendsOnMarmotPhase.Done, total = 12, ready = 0, failed = 9, unchecked = 3), emptyList())
        val Error =
            Fixture(state(FriendsOnMarmotPhase.Failed, total = 40, ready = 3, checked = 10, error = true), people(3))
    }
}
