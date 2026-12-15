package dev.ipf.whitenoise.android.media.sandbox

import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.IBinder
import android.os.Messenger
import androidx.annotation.Keep
import dev.ipf.whitenoise.android.media.MediaPipeline
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs once in the still-image worker's application zygote, before any worker generation exists.
 * The zygote has its own isolated UID and never receives descriptors, account state or untrusted
 * bytes, each generation forks from it into a fresh isolated process, skipping APK class-loader setup.
 * An OS that exec-spawns isolated services instead (GrapheneOS by default) runs this in each new
 * worker before its service starts, still before any input. The manifest names it only through
 * android:zygotePreloadName, so it keeps its exact name and entry point in minified builds through [Keep].
 */
@Keep
class MediaZygotePreload : android.app.ZygotePreload {
    /**
     * Initializes the worker's codec-path classes so each fork starts warm. Their static state is
     * constant, they start no threads and open no files: the zygote must stay single-threaded to fork.
     */
    override fun doPreload(appInfo: ApplicationInfo) {
        listOf(
            MediaDecodeService::class.java,
            PlatformMediaDecoder::class.java,
            MediaPipeline::class.java,
            MediaDecodePolicy::class.java,
        ).forEach { Class.forName(it.name, true, it.classLoader) }
        // Initializes the animation-admission file facade that guards every still decode.
        dev.ipf.whitenoise.android.media.malformedAnimationSource
    }
}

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
