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
    private class FakePendingForwardStore(
        private val onSave: (PendingForwardRequest, AtomicReference<PendingForwardRequest?>) -> Boolean = { req, ref ->
            ref.set(req)
            true
        },
        private val onLoad: (AtomicReference<PendingForwardRequest?>) -> PendingForwardRequest? = { it.get() },
        private val onRemove: (String, AtomicReference<PendingForwardRequest?>) -> Unit = { _, _ -> },
        private val onClear: (AtomicReference<PendingForwardRequest?>) -> Unit = { it.set(null) },
    ) : PendingForwardRequestStore {
        private val saved = AtomicReference<PendingForwardRequest?>()

        override fun save(request: PendingForwardRequest): Boolean = onSave(request, saved)

        override fun load(): PendingForwardRequest? = onLoad(saved)

        override fun remove(requestId: String) = onRemove(requestId, saved)

        override fun clear() = onClear(saved)
    }

    @Test
    fun stalledCallersDoNotBlockLaterStoreWork() =
        runTest {
            val delegate = FakePendingForwardStore(onSave = { req, ref -> ref.compareAndSet(null, req) })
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

    @Test
    fun removingAnUnrelatedAccountPreservesThePendingForward() =
        runBlocking {
            val delegate =
                FakePendingForwardStore(
                    onRemove = { id, ref -> if (ref.get()?.requestId == id) ref.set(null) },
                    onClear = { error("An inactive account cannot clear the store") },
                )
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

    @Test
    fun delegateConstructionAndOperationsStayOffCallerThread() =
        runBlocking {
            val callerThread = Thread.currentThread()
            val operations = mutableListOf<String>()

            fun recordOffCaller(op: String) {
                assertNotEquals(callerThread, Thread.currentThread())
                operations += op
            }
            val store =
                SerializedPendingForwardRequestStore(delegateProvider = {
                    recordOffCaller("create")
                    FakePendingForwardStore(
                        onSave = { _, _ -> error("unused") },
                        onLoad = { null.also { recordOffCaller("load") } },
                        onRemove = { _, _ -> recordOffCaller("remove") },
                        onClear = { recordOffCaller("clear") },
                    )
                })
            assertEquals(emptyList<String>(), operations)
            assertNull(store.load())
            store.remove("request")
            store.clear()
            assertEquals(listOf("create", "load", "remove", "clear"), operations)
        }

    @Test
    fun cancelledOlderSaveFinishesBeforeTheRecreatedOwnersSave() =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val first = PendingForwardRequest("first", "account", "group", emptyList(), null, emptyList())
            val second = first.copy(requestId = "second")
            val delegate =
                FakePendingForwardStore(
                    onSave = { req, ref ->
                        if (req.requestId == "first") {
                            entered.complete(Unit)
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                        ref.set(req)
                        true
                    },
                )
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
