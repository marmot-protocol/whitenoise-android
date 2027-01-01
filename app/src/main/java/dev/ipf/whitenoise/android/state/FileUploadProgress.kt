package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MediaFileTransferPhaseFfi
import dev.ipf.marmotkit.MediaFileTransferProgressFfi

/** The UI uses MDK's phase directly, including pauses and synchronous mirrors. */
internal typealias FileUploadPhase = MediaFileTransferPhaseFfi

/** Immutable snapshot of one file's current phase. A new attempt may start at zero in the same phase. */
internal data class FileUploadProgress(
    val phase: FileUploadPhase,
    val phaseBytes: Long,
    val totalBytes: Long,
    val attempt: UInt,
)

/** Copy the mutable binding record before publishing it to Compose. Byte totals belong to this phase alone. */
internal fun MediaFileTransferProgressFfi.toUploadProgress(): FileUploadProgress =
    FileUploadProgress(phase, phaseBytes.toLong(), phaseTotalBytes.toLong(), attempt)
