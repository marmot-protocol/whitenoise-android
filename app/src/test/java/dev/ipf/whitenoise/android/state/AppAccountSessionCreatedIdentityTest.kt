package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies Direct Share shortcut hiding and generation fencing during
 * [AppAccountSessionCoordinator.publishCreatedIdentity].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppAccountSessionCreatedIdentityTest {
    /** Creating a second profile hides the previous account's dynamic Direct Share targets before publishing. */
    @Test
    fun publishCreatedIdentityHidesPreviousShortcutsBeforePublishing() =
        runTest {
            val host = RecordingActivation()
            val owner = coordinator(backgroundScope, host)
            owner.publishCreatedIdentity("created") {
                host.events += "publish:created"
                host.activeAccount = "created"
            }
            assertEquals(listOf("hide", "publish:created"), host.events)
            assertEquals("created", host.activeAccount)
            assertEquals(listOf("original"), host.cancelledLinks)
        }

    /** A created identity superseded while hiding previous shortcuts cannot publish afterwards. */
    @Test
    fun publishCreatedIdentitySupersededDuringShortcutHideDoesNotPublish() =
        runTest {
            val host = RecordingActivation()
            val hiding = CompletableDeferred<Unit>()
            val releaseHide = CompletableDeferred<Unit>()
            host.beforeHide = {
                hiding.complete(Unit)
                releaseHide.await()
            }
            val owner = coordinator(backgroundScope, host)
            var published = false
            val creation =
                async(UnconfinedTestDispatcher(testScheduler)) {
                    runCatching {
                        owner.publishCreatedIdentity("created") {
                            published = true
                            host.activeAccount = "created"
                        }
                    }
                }
            hiding.await()
            owner.retireSelectionsForSignOut()
            releaseHide.complete(Unit)
            val result = creation.await()
            assertTrue(result.exceptionOrNull() is CancellationException)
            assertFalse("superseded creation must not publish after shortcut hide", published)
            assertEquals("original", host.activeAccount)
            assertTrue(host.cancelledLinks.isEmpty())
        }

    private fun TestScope.coordinator(
        scope: CoroutineScope,
        host: RecordingActivation,
    ) = AppAccountSessionCoordinator(
        mutationScope = CoroutineScope(scope.coroutineContext + UnconfinedTestDispatcher(testScheduler)),
        stateDispatcher = UnconfinedTestDispatcher(testScheduler),
        listenerTeardown = {
            AppRuntimeListenerTeardownOwner(
                cancelNetworkRecovery = {},
                cancelPushWakeDrain = {},
                cancelListener = {},
                clearUnreadRefresh = {},
                receiverActive = MutableStateFlow(false),
            )
        },
        activation = host,
    )

    private class RecordingActivation : AppAccountSessionActivation {
        override var activeAccount: String? = "original"
        val events = mutableListOf<String>()
        val cancelledLinks = mutableListOf<String>()
        var beforeHide: suspend () -> Unit = {}

        override suspend fun prepare(
            request: AccountSessionActivationRequest,
            generation: Long,
            switchingAccounts: Boolean,
        ): PreparedAccountSessionActivation {
            val presentation = StartupSelfProfilePresentation(null, emptyList())
            return PreparedAccountSessionActivation(1, presentation, null)
        }

        override fun canPublish(
            label: String,
            runtime: Int,
        ): Boolean = true

        override suspend fun hidePreviousAccountShortcuts() {
            events += "hide"
            beforeHide()
        }

        override suspend fun cancelOutgoingDeviceLink(label: String) {
            cancelledLinks += label
        }

        override fun publish(
            label: String,
            generation: Long,
            switchingAccounts: Boolean,
            prepared: PreparedAccountSessionActivation,
        ) {
            events += "publish:$label"
            activeAccount = label
        }

        override suspend fun warmAccountProfile(label: String) = Unit

        override suspend fun configurePrivacy() = Unit

        override suspend fun refreshNotificationSettings() = Unit

        override suspend fun reconcileNotificationDelivery(includeBackgroundAccountModes: Boolean) = Unit

        override fun isInForeground(): Boolean = true
    }
}
