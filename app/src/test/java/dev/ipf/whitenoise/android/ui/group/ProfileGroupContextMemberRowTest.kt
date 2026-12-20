package dev.ipf.whitenoise.android.ui.group

import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ProfileGroupContext
import dev.ipf.whitenoise.android.state.pendingProfileGroupContext
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** A real member row tap must hand the sheet its group, account and the tapped member (#4892). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ProfileGroupContextMemberRowTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Checks that the roster tap forwards the selected member and the current group in one presentation. */
    @Test
    fun tappingAnotherMemberCarriesTheGroupsReportedContext() {
        val fixture =
            detailsController(
                detailsGroup(),
                verifiedRoster = true,
                identity = GroupDetailsIdentityFixture(marmotRuntime = npubRuntime()),
            )
        val member = detailsMember(MEMBER_HEX)

        composeRule.setUiOtherContent {
            GroupMemberRosterRow(
                appState = fixture.appState,
                controller = fixture.controller,
                member = member,
                index = 0,
                count = 1,
                isSelfRow = false,
                mutationPending = false,
                nativeGroup = Any(),
                suppressChrome = { false },
            )
        }
        composeRule
            .onNode(
                hasClickAction() and hasAnyAncestor(hasTestTag("chat_info.member.$MEMBER_HEX")),
                useUnmergedTree = true,
            ).performClick()

        composeRule.runOnIdle {
            assertTrue(
                fixture.appState.pendingProfileNpub
                    .orEmpty()
                    .isNotEmpty(),
            )
            assertEquals(
                ProfileGroupContext(DETAILS_ACCOUNT_REF, GROUP_ID, MEMBER_HEX),
                fixture.appState.pendingProfileGroupContext,
            )
        }
    }

    /** Resolves any member key to a canonical npub so the row has a profile to open. */
    private fun npubRuntime(): AppMarmotRuntime {
        val delegate =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "toString" -> "member-row-npub-native"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    "npub" -> "npub1" + (args?.firstOrNull() as? String).orEmpty().filter(Char::isLetterOrDigit)
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    else -> error("Unexpected native call: ${method.name}")
                }
            } as MarmotInterface
        return AppMarmotRuntime("member-row-npub", delegate)
    }

    private companion object {
        const val GROUP_ID = "group-a"
        const val MEMBER_HEX = "member-b"
    }
}
