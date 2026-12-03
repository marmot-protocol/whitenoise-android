package dev.ipf.whitenoise.android.media.sandbox

import android.os.Process

/**
 * Stacks the reviewed process-creation seccomp filter on the still-image and animation workers without
 * loading the FFmpeg engine. The codec-free library loads only after PR_SET_NO_NEW_PRIVS and an exact
 * TSYNC install succeed, so a failure throws before the worker returns its binder and no input arrives.
 * The filter refuses fork, so [MediaZygotePreload] must never call this: its zygote forks every worker.
 */
internal object MediaProcessRestriction {
    private var installed = false

    @Synchronized
    fun install() {
        check(Process.isIsolated()) { "Media process restriction requires an isolated UID" }
        if (!installed) {
            System.loadLibrary("media_seccomp")
            installed = true
        }
    }
}
