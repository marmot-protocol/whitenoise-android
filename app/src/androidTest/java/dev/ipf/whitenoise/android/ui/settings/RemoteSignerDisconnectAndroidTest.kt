package dev.ipf.whitenoise.android.ui.settings

import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.Nip46ErrorFfi
import dev.ipf.marmotkit.Nip46SessionFfiInterface
import dev.ipf.marmotkit.Nip46StateFfi
import dev.ipf.marmotkit.Nip46StatusFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy

/** Qualifies the Account keys confirmation, error and retry on an Android window. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class RemoteSignerDisconnectAndroidTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** The first disconnect fails at the signer storage boundary and the second completes local removal. */
    @Test
    fun failedDisconnectOffersLocalRetry() {
        val context = composeRule.activity
        val accountId = "cc".repeat(32)
        val account = AccountSummaryFfi(accountId, accountId, false, true, false, true, false)
        var logoutCalls = 0
        var removedAccount: String? = null
        val runtime =
            fake(MarmotInterface::class.java) { method, arguments ->
                check(method == "nip46Remove")
                removedAccount = arguments?.firstOrNull() as String
                Unit
            }
        val session =
            fake(Nip46SessionFfiInterface::class.java) { method, _ ->
                when (method) {
                    "status" ->
                        if (logoutCalls == 0) {
                            Nip46StatusFfi(Nip46StateFfi.READY, null, null, null, 0u)
                        } else {
                            Nip46StatusFfi(Nip46StateFfi.LOGGED_OUT, Nip46ErrorFfi.Storage(), null, null, 1u)
                        }

                    "logout" -> {
                        logoutCalls++
                        throw MarmotKitException.Nip46(Nip46ErrorFfi.Storage())
                    }
                    else -> error("Unexpected session call: $method")
                }
            }
        val app =
            composeRule.runOnUiThread {
                WhiteNoiseAppState(
                    context = context.applicationContext,
                    draftStore = DraftStore.forContext(context),
                    accountIdHexResolver = { null },
                    accounts = listOf(account),
                    activeAccountRef = accountId,
                    initialMarmotRuntime = AppMarmotRuntime("test-remote-disconnect", runtime),
                ).apply { remoteSigners.adopt(runtime, accountId, session) }
            }
        composeRule.setContent { WhiteNoiseTheme { AccountKeysScreen(app, onBack = {}) } }

        disconnect()
        assertSignerStatus(R.string.remote_signer_status_disconnect_incomplete)
        disconnect()
        assertSignerStatus(R.string.remote_signer_status_ended)
        composeRule.runOnIdle {
            assertEquals(1, logoutCalls)
            assertEquals(accountId, removedAccount)
            assertEquals(accountId, app.activeAccount?.accountIdHex)
        }
    }

    /** Runs the normal screen action and accepts its confirmation. */
    private fun disconnect() {
        val disconnectTag = "remote_signer.account.disconnect"
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag(disconnectTag))
        composeRule.onNodeWithTag(disconnectTag).performClick()
        val confirm = composeRule.activity.getString(R.string.remote_signer_disconnect_confirm)
        composeRule.onNodeWithText(confirm).performClick()
    }

    /** Brings the status above the actions into view and waits for the asynchronous removal result. */
    private fun assertSignerStatus(
        @StringRes status: Int,
    ) {
        val text = composeRule.activity.getString(status)
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("profile_keys.remote_signer_info"))
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(text, substring = true).assertIsDisplayed()
    }

    /** Stubs just the calls the screen makes across the MarmotKit boundary. */
    private fun <T> fake(
        type: Class<T>,
        call: (String, Array<out Any?>?) -> Any?,
    ): T {
        val proxy =
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                call(method.name, args)
            }
        return type.cast(proxy)!!
    }
}
