package dev.ipf.whitenoise.android.ui.conversation.nostr

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.ui.common.formatFileSize

/**
 * Maps [this] as the conversation's card resolver does, writing a file size with the shared formatter in the test's
 * locale. Only a file event with a size tag reads the application context, so tests of other kinds need no Robolectric.
 */
internal fun NostrEvent.toCardModel(): NostrEventCardModel {
    val context = { ApplicationProvider.getApplicationContext<Context>() }
    return toCardModel { bytes -> formatFileSize(context(), bytes) }
}
