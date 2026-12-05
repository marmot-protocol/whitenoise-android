package dev.ipf.whitenoise.android.media.sandbox

import android.os.IBinder

/** The first result of a pair is staged separately from its final reply. */
internal object AutomaticAvPairProtocol {
    const val FIRST_RESULT = IBinder.FIRST_CALL_TRANSACTION + 2
    const val SECOND_INPUT = "sameDomainSecondInput"
}
