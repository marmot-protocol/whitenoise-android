package dev.ipf.whitenoise.android.detektprobe

import kotlinx.coroutines.delay
import java.io.File
import java.io.FileInputStream

// One known violation per type-resolved rule. scripts/check_type_resolved_detekt_probes.py adds this file to
// :app:detektDevZapstoreDebug and expects the task to report each of them, so a gate that silently stops resolving
// types fails CI. Never compiled into the app.

/** SuspendFunSwallowedCancellation: the suspend delay sits inside runCatching. */
internal suspend fun probeSwallowedCancellation(): Int? =
    runCatching {
        delay(1)
        1
    }.getOrNull()

/** SuspendFunInFinallySection: a suspend call in finally without NonCancellable. */
internal suspend fun probeSuspendInFinally() {
    try {
        println("probe")
    } finally {
        delay(1)
    }
}

/** MissingUseCall: a Closeable opened without use. */
internal fun probeMissingUse(file: File): Int = FileInputStream(file).read()
