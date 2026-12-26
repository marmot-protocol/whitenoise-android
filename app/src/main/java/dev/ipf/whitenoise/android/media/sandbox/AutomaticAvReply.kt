package dev.ipf.whitenoise.android.media.sandbox

import android.os.Bundle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/** The caller's side of one automatic request: the results of its worker and the signals that wake the caller. */
internal class AutomaticAvReply(
    val id: Int,
    val session: IsolatedAutomaticAvTransport.Session,
    val paired: Boolean,
) {
    val connected = CountDownLatch(1)
    val ready = CountDownLatch(1)
    val completed = AtomicBoolean(false)

    val firstReady = CountDownLatch(1)

    @Volatile var first: Bundle? = null

    @Volatile var result: Bundle? = null
}
