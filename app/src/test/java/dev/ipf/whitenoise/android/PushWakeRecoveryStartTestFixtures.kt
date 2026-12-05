package dev.ipf.whitenoise.android

import android.app.Application

/**
 * Stops this start watching [application], and leaves an inert one where the component factory and the providers
 * report, so a later test in the same sandbox cannot reach this test's counter.
 */
internal fun PushWakeRecoveryStart.detachFrom(application: Application) {
    application.unregisterActivityLifecycleCallbacks(this)
    val inert = PushWakeRecoveryStart {}
    inert.attach(application)
    application.unregisterActivityLifecycleCallbacks(inert)
}
