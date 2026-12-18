package dev.ipf.whitenoise.android.media.sandbox

import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.Messenger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/** One binding generation, bound to at most one domain for its whole life. */
internal class MediaWorker(
    val generation: Int,
    val instance: String,
) {
    lateinit var connection: ServiceConnection
    lateinit var deathRecipient: IBinder.DeathRecipient
    var binder: IBinder? = null
    var remote: Messenger? = null
    var linked = false
    var bound = false
    var bindComplete = false
    var retiring = false
    var retireSent = false
    var escalationRequested = false
    var unbound = false
    var disposed = false
    var holdReported = false
    var abandoned = false

    /** The domain this generation serves, set once at its first claim, null while it is a clean spare. */
    var domain: Any? = null

    /** Whether [domain] may send further inputs here, false for a single-use generation. */
    var reusable = false

    /** Claimed for an input now in flight. */
    var busy = false

    /** Its domain was retired while this request was in flight, so it retires when the request is released. */
    var retireOnRelease = false

    /** Sent at least one input; a generation that never was can return to being a clean spare. */
    var served = false
    var inputs = 0
    var useStamp = 0
    var lastUsedNanos = 0L
    var reservedAtNanos = 0L
    var retiredAtNanos = 0L
    val connected = CountDownLatch(1)
    val dead = CountDownLatch(1)

    /** The one request this generation may answer now, its reply capability is revoked with it. */
    var exchange: MediaExchange? = null

    /** Connected with a death witness, never bound to a domain and not retiring. */
    fun clean(): Boolean = linked && !retiring && domain == null && dead.count != 0L

    /** Bound and still waiting for its first connection callback. */
    fun starting(): Boolean = !retiring && domain == null && connected.count != 0L && dead.count != 0L

    /** Fails the in-flight request without a result, when this generation disconnects or dies. Under the lock. */
    fun abortExchange() {
        exchange?.abort()
    }
}

/** One request's single-use reply slot, identified by [id] on the wire. */
internal class MediaExchange(
    val id: Int,
) {
    val ready = CountDownLatch(1)
    val completed = AtomicBoolean(false)

    @Volatile var result: Bundle? = null

    /** Ends the request with no result, a later reply finds it completed. */
    fun abort() {
        completed.set(true)
        result = null
        ready.countDown()
    }
}
