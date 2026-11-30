package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FirstRunChatsTest {
    private val preferences =
        ApplicationProvider
            .getApplicationContext<Context>()
            .getSharedPreferences("first-run-chats-test", Context.MODE_PRIVATE)
    private val account = AccountSummaryFfi("first-run", "ab".repeat(32), true, false, false, true, false)

    @Before
    fun clear() {
        preferences.edit().clear().commit()
    }

    @Test
    fun freshInstallKeepsItsEditedNameAcrossRestartAndUpdate() =
        runTest {
            val first = FirstRunChats(preferences)
            first.prepare(freshInstall = true) { "Apricot Heron" }
            assertEquals("Apricot Heron", first.nickname)
            first.updateNickname("  Linden   Swift  ")
            assertEquals("Linden Swift", first.nickname)
            assertNull(first.handoff)
            assertNull(first.pendingAction)

            val reopened = FirstRunChats(preferences)
            reopened.prepare(freshInstall = false) { error("Expected the saved local name") }
            assertEquals("Linden Swift", reopened.nickname)
        }

    @Test
    fun anUpgradeOrPreviousAccountCannotEnterFirstRun() =
        runTest {
            val existing = FirstRunChats(preferences)
            existing.prepare(freshInstall = false) { error("Unexpected name generation") }
            assertNull(existing.nickname)

            existing.complete()
            val accountRemoved = FirstRunChats(preferences)
            accountRemoved.prepare(freshInstall = true) { error("Expected completed entry to stick") }
            assertNull(accountRemoved.nickname)
        }

    @Test
    fun aFailedReadinessWaitRetainsTheIdentityAndOnlyHandsOffWhenReady() =
        runTest {
            val first = FirstRunChats(preferences)
            first.prepare(freshInstall = true) { "Apricot Heron" }
            val entered = CompletableDeferred<Unit>()
            val allowFailure = CompletableDeferred<Unit>()
            val attempt =
                async {
                    first.connect(FirstRunAction.Invite, 1, create = { account }) {
                        entered.complete(Unit)
                        allowFailure.await()
                        error("Offline")
                    }
                }
            entered.await()
            assertTrue(first.connecting)
            assertNull(first.handoff)
            assertFalse(first.connect(FirstRunAction.Invite, 1, create = { error("Duplicate") }) {})
            allowFailure.complete(Unit)
            assertFalse(attempt.await())
            assertTrue(first.failed)
            assertEquals(FirstRunAction.Invite, first.pendingAction)
            assertNull(first.handoff)

            assertTrue(
                first.connect(FirstRunAction.Invite, 1, create = { error("Expected the same account") }) {
                    assertSame(account, it.account)
                },
            )
            val request = checkNotNull(first.handoff)
            assertEquals(FirstRunAction.Invite, request.action)
            assertEquals("Apricot Heron", request.nickname)
            assertTrue(first.takeHandoff(request))
            assertFalse(first.takeHandoff(request))
            assertNull(first.nickname)
        }

    @Test
    fun coldRestartRestoresTheConfirmedActionOnlyForItsAcceptedProfile() =
        runTest {
            val first = FirstRunChats(preferences)
            first.prepare(freshInstall = true) { "Apricot Heron" }
            assertFalse(first.connect(FirstRunAction.Invite, 1, create = { account }) { error("Offline") })

            val reopened = FirstRunChats(preferences)
            assertFalse(reopened.restoreConnection(account.copy(label = "other"), runtime = 2))
            assertTrue(reopened.restoreConnection(account, runtime = 2))
            reopened.accountActivated(account.label)
            assertEquals(FirstRunAction.Invite, reopened.pendingAction)
            assertTrue(reopened.failed)
            assertFalse(reopened.nicknameEditable)

            assertTrue(
                reopened.connect(FirstRunAction.Invite, 2, create = { error("Expected the restored profile") }) {
                    assertTrue(it.retrySetup)
                },
            )
            val request = checkNotNull(reopened.handoff)
            assertSame(account, request.account)
            assertEquals(2, request.runtime)
            assertTrue(reopened.takeHandoff(request))
            assertFalse(FirstRunChats(preferences).restoreConnection(account, runtime = 3))
        }

    @Test
    fun onlyAConfirmedCreationCanRecoverTheSoleLocalProfileBeforeTheReceiptWasSaved() =
        runTest {
            val first = FirstRunChats(preferences)
            first.prepare(freshInstall = true) { "Apricot Heron" }
            assertFalse(FirstRunChats(preferences).restoreConnection(account, runtime = 1, soleAccount = true))
            assertFalse(first.connect(FirstRunAction.NewChat, 1, create = { error("Process stopped") }) {})

            val reopened = FirstRunChats(preferences)
            reopened.prepare(freshInstall = true) { error("Expected the saved name") }
            assertEquals(FirstRunAction.NewChat, reopened.pendingAction)
            assertFalse(reopened.restoreConnection(account, runtime = 2, soleAccount = false))
            assertTrue(reopened.restoreConnection(account, runtime = 2, soleAccount = true))
            assertEquals(FirstRunAction.NewChat, reopened.pendingAction)

            first.enteringSignIn()
            assertFalse(FirstRunChats(preferences).restoreConnection(account, runtime = 3, soleAccount = true))
        }
}
