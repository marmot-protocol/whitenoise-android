package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class PendingForwardStoreInitializationTest {
    /** Callers whose dispatcher stops running, like a dropped test looper, cannot block later store work. */
    @Test
    fun stalledCallersDoNotBlockLaterStoreWork() =
        runTest {
            val saved = AtomicReference<PendingForwardRequest?>()
            val delegate =
                object : PendingForwardRequestStore {
                    override fun save(request: PendingForwardRequest): Boolean = saved.compareAndSet(null, request)

                    override fun load(): PendingForwardRequest? = saved.get()

                    override fun remove(requestId: String) = Unit

                    override fun clear() = saved.set(null)
                }
            val store = SerializedPendingForwardRequestStore(delegate, StandardTestDispatcher(testScheduler))
            val request = PendingForwardRequest("1", "alice", "chat", emptyList(), null, emptyList())
            val stalledCaller = TestCoroutineScheduler()
            val stalledScope = CoroutineScope(StandardTestDispatcher(stalledCaller))
            stalledScope.launch { store.save(request) }
            stalledScope.launch { store.remove("queued behind the save") }
            stalledCaller.runCurrent()
            runCurrent()
            assertEquals(request, withTimeout(1_000) { store.load() })
        }

    /** Removing a profile clears a forward only when that profile is the source or selected destination. */
    @Test
    fun removingAnUnrelatedAccountPreservesThePendingForward() =
        runBlocking {
            var pending: PendingForwardRequest? = null
            val delegate =
                object : PendingForwardRequestStore {
                    override fun save(request: PendingForwardRequest): Boolean {
                        pending = request
                        return true
                    }

                    override fun load(): PendingForwardRequest? = pending

                    override fun remove(requestId: String) {
                        if (pending?.requestId == requestId) pending = null
                    }

                    override fun clear() = error("An inactive account cannot clear the store")
                }
            val store = SerializedPendingForwardRequestStore(delegate)
            val forwards = ForwardRequestPersistence(this) { store }
            val active = PendingForwardRequest("1", "alice", "chat", emptyList(), null, emptyList())
            store.save(active)
            forwards.removeForAccount("bob")
            assertEquals(active, store.load())
            store.save(active.copy(destinationAccountRef = "bob"))
            forwards.removeForAccount("bob")
            assertNull(store.load())
            store.save(active)
            forwards.removeForAccount("alice")
            assertNull(store.load())
        }

    /** First access initializes the encrypted store inside its serialized background boundary. */
    @Test
    fun delegateConstructionAndOperationsStayOffCallerThread() =
        runBlocking {
            val callerThread = Thread.currentThread()
            val operations = mutableListOf<String>()
            val store =
                SerializedPendingForwardRequestStore(delegateProvider = {
                    assertNotEquals(callerThread, Thread.currentThread())
                    operations += "create"
                    object : PendingForwardRequestStore {
                        override fun save(request: PendingForwardRequest): Boolean = error("unused")

                        override fun load(): PendingForwardRequest? {
                            assertNotEquals(callerThread, Thread.currentThread())
                            operations += "load"
                            return null
                        }

                        override fun remove(requestId: String) {
                            assertNotEquals(callerThread, Thread.currentThread())
                            operations += "remove"
                        }

                        override fun clear() {
                            assertNotEquals(callerThread, Thread.currentThread())
                            operations += "clear"
                        }
                    }
                })
            assertEquals(emptyList<String>(), operations)
            assertNull(store.load())
            store.remove("request")
            store.clear()
            assertEquals(listOf("create", "load", "remove", "clear"), operations)
        }

    /** Cancellation of an old owner cannot let its blocking write overwrite the recreated owner's write. */
    @Test
    fun cancelledOlderSaveFinishesBeforeTheRecreatedOwnersSave() =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val current = AtomicReference<PendingForwardRequest?>()
            val first = PendingForwardRequest("first", "account", "group", emptyList(), null, emptyList())
            val second = first.copy(requestId = "second")
            val delegate =
                object : PendingForwardRequestStore {
                    override fun save(request: PendingForwardRequest): Boolean {
                        if (request.requestId == "first") {
                            entered.complete(Unit)
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                        current.set(request)
                        return true
                    }

                    override fun load(): PendingForwardRequest? = current.get()

                    override fun remove(requestId: String) = Unit

                    override fun clear() = current.set(null)
                }
            val oldOwner = SerializedPendingForwardRequestStore(delegateProvider = { delegate })
            val newOwner = SerializedPendingForwardRequestStore(delegateProvider = { delegate })
            try {
                withTimeout(5_000) {
                    val older = launch { oldOwner.save(first) }
                    entered.await()
                    val newer = launch(start = CoroutineStart.UNDISPATCHED) { newOwner.save(second) }
                    older.cancel()
                    release.countDown()
                    joinAll(older, newer)
                    assertTrue(older.isCancelled)
                    assertEquals(second, newOwner.load())
                }
            } finally {
                release.countDown()
            }
        }
}
