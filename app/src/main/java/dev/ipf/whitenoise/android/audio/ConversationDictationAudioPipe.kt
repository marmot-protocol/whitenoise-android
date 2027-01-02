package dev.ipf.whitenoise.android.audio

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants

/** Holds the provider's read descriptor and the caller's nonblocking write descriptor. */
internal class ConversationDictationAudioPipe private constructor(
    val providerEnd: ParcelFileDescriptor,
    val writeEnd: ParcelFileDescriptor,
) {
    fun close() {
        runCatching(writeEnd::close)
        runCatching(providerEnd::close)
    }

    companion object {
        fun open(): ConversationDictationAudioPipe? =
            runCatching {
                val (readEnd, writeEnd) = ParcelFileDescriptor.createPipe()
                val pipe = ConversationDictationAudioPipe(readEnd, writeEnd)
                runCatching {
                    // A blocked writer must be able to detect a stalled provider.
                    val descriptor = writeEnd.fileDescriptor
                    val flags = Os.fcntlInt(descriptor, OsConstants.F_GETFL, 0)
                    Os.fcntlInt(descriptor, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
                }.onFailure { pipe.close() }.getOrThrow()
                pipe
            }.onFailure {
                conversationDictationDiagnostic("event=caller_audio_pipe_failed type=${it.javaClass.simpleName}")
            }.getOrNull()
    }
}
