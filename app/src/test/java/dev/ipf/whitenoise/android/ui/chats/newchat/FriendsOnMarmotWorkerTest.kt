package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTestApplication
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MediaDecodeTestApplication::class)
class FriendsOnMarmotWorkerTest {
    private lateinit var application: WhiteNoiseApplication
    private lateinit var requests: FriendsOnMarmotRequests

    @Before
    fun setUp() {
        application = ApplicationProvider.getApplicationContext()
        requests = FriendsOnMarmotRequests(application)
        WorkManagerTestInitHelper.initializeTestWorkManager(application)
    }

    @Test
    fun requestAndOriginalStartSurviveReopeningTheStore() =
        runTest {
            val request = FriendsOnMarmotRequest("same-token", 1_800_000_000L, FriendsOnMarmotRequestPhase.Running)
            requests.write(ACCOUNT, request)
            val reopened = FriendsOnMarmotRequests(application)
            assertEquals(request, reopened.read(ACCOUNT))
            val completed = request.copy(phase = FriendsOnMarmotRequestPhase.Done)
            reopened.write(ACCOUNT, completed)
            assertEquals(completed, requests.read(ACCOUNT))
            assertNull(requests.read(ACCOUNT)?.pendingToken)
        }

    /** The scheduler dedupes the token and enforces the connection even with no visible screen. */
    @Test
    fun duplicateEntranceKeepsOneConnectedSpecForTheSameReceipt() =
        runTest {
            val request = FriendsOnMarmotRequest.new()
            val manager = WorkManager.getInstance(application)
            requests.write(ACCOUNT, request)
            repeat(2) { FriendsOnMarmotWorker.enqueue(manager, ACCOUNT, request.token) }
            val name = FriendsOnMarmotWorker.workName(ACCOUNT, request.token)
            val specs = manager.getWorkInfosForUniqueWorkFlow(name).first()
            assertEquals(1, specs.size)
            assertEquals(WorkInfo.State.ENQUEUED, specs.single().state)
            assertEquals(NetworkType.CONNECTED, specs.single().constraints.requiredNetworkType)
            assertEquals(request, requests.read(ACCOUNT))
        }

    /** An old WorkManager input cannot use the new authorization for the same account. */
    @Test
    fun signOutAndSameAccountSignInDoNotRestoreTheRetiredRequest() =
        runTest {
            val old = FriendsOnMarmotRequest.new()
            requests.write(ACCOUNT, old)
            requests.write(ACCOUNT, null)
            val fresh = FriendsOnMarmotRequest.new()
            requests.write(ACCOUNT, fresh)
            assertEquals(Result.success(), worker(old.token).doWork())
            assertEquals(fresh, requests.read(ACCOUNT))
            assertNull(application.initializedAppState())
        }

    @Test
    fun aFinishedRequestDoesNotStartTheRuntimeAgain() =
        runTest {
            val done = FriendsOnMarmotRequest.new().copy(phase = FriendsOnMarmotRequestPhase.Done)
            requests.write(ACCOUNT, done)
            assertEquals(Result.success(), worker(done.token).doWork())
            assertNull(application.initializedAppState())
        }

    private fun worker(token: String): FriendsOnMarmotWorker =
        TestListenableWorkerBuilder
            .from<FriendsOnMarmotWorker>(application, FriendsOnMarmotWorker::class.java)
            .setInputData(FriendsOnMarmotWorker.workRequest(ACCOUNT, token).workSpec.input)
            .build()

    private companion object {
        val ACCOUNT = "a".repeat(64)
    }
}
