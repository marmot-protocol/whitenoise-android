package dev.ipf.whitenoise.android.media

/** Hydrated cache membership distinguishing an authoritative miss from a transient startup header-read failure. */
internal enum class DiskByteCachePresence {
    Present,
    Absent,
    Unresolved,
}
