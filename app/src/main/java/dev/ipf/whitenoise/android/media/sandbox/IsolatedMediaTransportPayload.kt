package dev.ipf.whitenoise.android.media.sandbox

import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import java.io.File

/** One still-image request's IPC payload: its decode spec and the input and output capabilities lent to the worker. */
internal fun IsolatedMediaTransport.requestPayload(
    input: ParcelFileDescriptor,
    output: SharedMemory,
    request: MediaDecodeRequest,
): Bundle =
    Bundle().apply {
        if (dev.ipf.whitenoise.android.BuildConfig.DEBUG) {
            val canary = File(context.filesDir, "media-containment-canary")
            if (canary.isFile) putString("canaryPath", canary.absolutePath)
        }
        putInt("version", MediaDecodePolicy.VERSION)
        putInt("operation", request.operation)
        putInt("edge", request.edge)
        putInt("pdfPage", request.pdfPage)
        putBoolean("oriented", request.option)
        putLong("offset", request.offset)
        putLong("length", request.length ?: input.statSize)
        request.svgRegion?.let {
            check(request.operation == MediaDecodePolicy.VIEWER_SVG_REGION && request.region == null)
            putDouble("svgLeft", it.left)
            putDouble("svgTop", it.top)
            putDouble("svgRight", it.right)
            putDouble("svgBottom", it.bottom)
        }
        request.region?.let {
            putInt("left", it.left)
            putInt("top", it.top)
            putInt("right", it.right)
            putInt("bottom", it.bottom)
        }
        putParcelable("input", input)
        putParcelable("output", output)
    }
