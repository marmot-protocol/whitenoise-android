package dev.ipf.whitenoise.android.media.sandbox

import android.content.Context
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SharedMemory

/** One request and its exclusive input/output capabilities. */
internal data class AutomaticAvInput(
    val input: ParcelFileDescriptor,
    val output: SharedMemory,
    val request: MediaDecodeRequest,
) {
    /** Marshal this operation only after the worker's input-free identity was accepted. */
    fun bundle(context: Context): Bundle =
        // Constructs the bounded operation fields and selected descriptor capabilities for automatic decoding.
        MediaDecodeReply.decodeRequestBundle(
            context = context,
            input = input,
            output = output,
            request = request,
            includeAvFields = true,
        )
}

/** One validated reply and whether its absence is attributable to a source refusal. */
internal data class AutomaticAvResult(
    val bundle: Bundle?,
    val refused: Boolean,
    val responded: Boolean,
)
