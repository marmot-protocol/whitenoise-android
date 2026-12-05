package dev.ipf.whitenoise.android

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Intent
import androidx.core.app.AppComponentFactory

/**
 * Tells [PushWakeRecoveryStart] when Android creates a service or a manifest receiver in this process. Android gives
 * the Application no reason for a process start, and delivers the component that caused it only after
 * `Application.onCreate` returns, so the component being created is the sign that the start has no screen. Library
 * components (the job service that runs workers, the push receiver) pass through here too, so no entry point has to
 * remember to report itself.
 */
class WhiteNoiseComponentFactory : AppComponentFactory() {
    /** Reports the service, then creates it as the platform would. */
    override fun instantiateServiceCompat(
        cl: ClassLoader,
        className: String,
        intent: Intent?,
    ): Service {
        PushWakeRecoveryStart.serviceOrReceiverCreated()
        return super.instantiateServiceCompat(cl, className, intent)
    }

    /** Reports the receiver, then creates it as the platform would. */
    override fun instantiateReceiverCompat(
        cl: ClassLoader,
        className: String,
        intent: Intent?,
    ): BroadcastReceiver {
        PushWakeRecoveryStart.serviceOrReceiverCreated()
        return super.instantiateReceiverCompat(cl, className, intent)
    }
}
