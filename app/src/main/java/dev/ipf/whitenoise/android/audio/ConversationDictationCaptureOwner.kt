package dev.ipf.whitenoise.android.audio

import android.os.Handler
import android.os.Looper

/** Native recorder closure never mutates controller ownership from a capture thread. */
internal fun mainThreadDictationCaptureClosure(onClosed: () -> Unit): () -> Unit =
    {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            onClosed()
        } else {
            Handler(Looper.getMainLooper()).post(onClosed)
        }
    }

/** Closed PCM can leave the active slot without being discarded or acquiring a microphone. */
internal interface ConversationDictationParkedAudio {
    fun restore(): Boolean

    fun discard()
}

/** Recorders that only buffer audio beside the session capture, keyed by their future session id. */
internal interface ConversationDictationFollowUpCaptures {
    fun beginFollowUp(sessionId: Long): Boolean

    /** Observes the end of an open recorder, which can also stop by itself: a full buffer or a lost microphone. */
    fun onFollowUpClosed(
        sessionId: Long,
        onClosed: () -> Unit,
    ) = Unit

    fun finishFollowUp(
        sessionId: Long,
        onClosed: () -> Unit,
    ): Boolean

    fun discardFollowUp(
        sessionId: Long,
        onClosed: () -> Unit,
    ): Boolean

    /** A follow-up becomes the session capture only when the previous one has left the slot. */
    fun adoptFollowUp(sessionId: Long): Boolean
}

/** Main-looper owner retains a discarded recorder until its native closure is acknowledged. */
@Suppress("TooManyFunctions")
internal class ConversationDictationCaptureOwner(
    private val create: () -> ConversationDictationCallerAudio?,
) : ConversationDictationFollowUpCaptures {
    private var current: ConversationDictationCallerAudio? = null
    private var closing: ConversationDictationCallerAudio? = null
    private val followUps = LinkedHashMap<Long, ConversationDictationCallerAudio>()

    /** Whether this gesture's session recorded through an app-owned capture. */
    var usedThisSession = false
        private set

    /** Old closure callbacks remain registered, but cannot claim a replacement session. */
    fun beginSession() {
        closing = null
        usedThisSession = false
    }

    /** Preserve a retained recording even if a later provider lookup cannot authorize a new one. */
    fun acquire(allowCreate: Boolean = true): ConversationDictationCallerAudio? {
        val capture =
            current ?: if (allowCreate) {
                create().also { current = it }
            } else {
                null
            }
        if (capture != null) usedThisSession = true
        return capture
    }

    /** Records beside the session capture without attaching a provider stream. */
    override fun beginFollowUp(sessionId: Long): Boolean {
        val capture = if (sessionId !in followUps) create() else null
        if (capture == null) return false
        val started = capture.start()
        if (started) {
            followUps[sessionId] = capture
        } else {
            capture.discard()
        }
        return started
    }

    /** Also runs [onClosed] on the main thread when the recorder stops by itself, such as at a full buffer. */
    override fun onFollowUpClosed(
        sessionId: Long,
        onClosed: () -> Unit,
    ) {
        followUps[sessionId]?.onCaptureClosed(mainThreadDictationCaptureClosure(onClosed))
    }

    override fun finishFollowUp(
        sessionId: Long,
        onClosed: () -> Unit,
    ): Boolean {
        val capture = followUps[sessionId] ?: return false
        capture.finish(mainThreadDictationCaptureClosure(onClosed))
        return true
    }

    override fun discardFollowUp(
        sessionId: Long,
        onClosed: () -> Unit,
    ): Boolean {
        val capture = followUps.remove(sessionId) ?: return false
        capture.discard(mainThreadDictationCaptureClosure(onClosed))
        return true
    }

    override fun adoptFollowUp(sessionId: Long): Boolean {
        val capture = (if (current == null) followUps.remove(sessionId) else null) ?: return false
        closing = null
        current = capture
        usedThisSession = true
        return true
    }

    fun hasPending(): Boolean = current?.hasPending() == true

    /** Transfers only closed captures and speech without a result; the caller owns the returned bounded PCM lease. */
    fun park(): ConversationDictationParkedAudio? {
        val capture = current?.takeIf { it.closed && it.hasPending() } ?: return null
        capture.forgetRecognized()
        current = null
        return object : ConversationDictationParkedAudio {
            private var owned = true

            override fun restore(): Boolean {
                if (!owned || current != null || closing != null) return false
                current = capture
                owned = false
                return true
            }

            override fun discard() {
                if (!owned) return
                owned = false
                capture.discard {}
            }
        }
    }

    /** Zero without a current recording. Parked and follow-up recordings are not included. */
    fun pendingMillis(): Long = current?.pendingMillis() ?: 0L

    /** Meaningful only while the controller records: nobody asked for an end then. */
    fun captureEnded(): Boolean = current?.isFinishing() == true

    fun silenceMillis(): Long? = current?.silenceMillis()

    /** Consumes only the terminal failure already reported by the current retained recorder. */
    fun acknowledgeRetainedFailure(): ConversationDictationCallerAudioFailure? = current?.acknowledgeRetainedFailure()

    fun finish(onClosed: () -> Unit): Boolean {
        val capture = current ?: closing ?: return false
        capture.finish(mainThreadDictationCaptureClosure(onClosed))
        return true
    }

    /** Lets Retry drain completed PCM without waiting for native microphone release. */
    fun whenSealed(onSealed: () -> Unit): Boolean {
        val capture = current ?: return false
        capture.onCaptureSealed(mainThreadDictationCaptureClosure(onSealed))
        return true
    }

    fun forceClose(onClosed: () -> Unit): Boolean {
        val capture = current ?: closing ?: return false
        capture.forceFinish(mainThreadDictationCaptureClosure(onClosed))
        return true
    }

    fun discard(onClosed: () -> Unit): Boolean {
        val capture = current ?: closing ?: return false
        current = null
        closing = capture
        capture.discard(
            mainThreadDictationCaptureClosure {
                if (closing === capture) closing = null
                onClosed()
            },
        )
        return true
    }
}
