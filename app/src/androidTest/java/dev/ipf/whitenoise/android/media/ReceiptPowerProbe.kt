package dev.ipf.whitenoise.android.media

import android.content.Context
import android.os.PowerManager
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import dev.ipf.whitenoise.android.state.AttachmentTransferRequest
import dev.ipf.whitenoise.android.state.attachmentDownloadWorkName
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

/**
 * Optional pressure pass for the existing background receipt fixture. The subsequent held download
 * exercises the forced platform stop. Changes are restricted to the disposable fixture emulator.
 */
internal suspend fun <T> measureReceiptUnderPressure(
    context: Context,
    requests: (T) -> List<AttachmentTransferRequest>,
    receive: suspend () -> T,
): T {
    val mode = InstrumentationRegistry.getArguments().getString("fixtureReceiptPressure") ?: return receive()
    check(context.packageName == "dev.ipf.whitenoise.android.medialatency")

    fun shell(command: String) = PlatformBackgroundAttachmentProbe.shell(command).trim()

    check(shell("getprop ro.kernel.qemu") == "1")
    val app = context.packageName

    // Projection alone can win the race with the runtime listener. Wait for each work record
    // while pressure is active, without requiring Android to execute the worker in deep idle.
    suspend fun receiveAndQueue(): T {
        val result = receive()
        val manager = WorkManager.getInstance(context)
        val names = requests(result).map(::attachmentDownloadWorkName)
        check(names.isNotEmpty())
        awaitWithin(BackgroundReceiptWait.NetworkWorkQueued, 30_000L) {
            while (names.any { manager.getWorkInfosForUniqueWork(it).get().isEmpty() }) delay(50L)
        }
        return result
    }

    return when (mode) {
        "restricted" -> {
            val previous = shell("am get-standby-bucket $app").toInt()
            try {
                shell("am set-standby-bucket $app restricted")
                check(shell("am get-standby-bucket $app") == "45")
                receiveAndQueue().also { check(shell("am get-standby-bucket $app") == "45") }
            } finally {
                shell("am set-standby-bucket $app $previous")
            }
        }
        "doze" -> {
            val power = requireNotNull(context.getSystemService(PowerManager::class.java))
            check(!power.isDeviceIdleMode)
            try {
                shell("dumpsys deviceidle force-idle")
                check(power.isDeviceIdleMode)
                val received = receiveAndQueue()
                check(power.isDeviceIdleMode)
                shell("dumpsys deviceidle step deep")
                withTimeout(5_000L) {
                    while (power.isDeviceIdleMode) delay(50L)
                }
                received
            } finally {
                shell("dumpsys deviceidle unforce")
            }
        }
        else -> error("Unexpected receipt pressure mode")
    }
}
