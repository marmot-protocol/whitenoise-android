package dev.ipf.whitenoise.android.media

import android.content.Context
import android.os.PowerManager
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

/**
 * Optional pressure pass for the existing background receipt fixture. The subsequent held download
 * exercises the forced platform stop. Changes are restricted to the disposable fixture emulator.
 */
internal suspend fun <T> measureReceiptUnderPressure(
    context: Context,
    receive: suspend () -> T,
): T {
    val mode = InstrumentationRegistry.getArguments().getString("fixtureReceiptPressure") ?: return receive()
    check(context.packageName == "dev.ipf.whitenoise.android.medialatency")

    fun shell(command: String) = PlatformBackgroundAttachmentProbe.shell(command).trim()

    check(shell("getprop ro.kernel.qemu") == "1")
    val app = context.packageName
    return when (mode) {
        "restricted" -> {
            val previous = shell("am get-standby-bucket $app").toInt()
            try {
                shell("am set-standby-bucket $app restricted")
                check(shell("am get-standby-bucket $app") == "45")
                receive()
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
                val received = receive()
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
