package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * The draft whose Send a model change held. When the person then chooses the model the agent reports instead, the
 * composer sends that draft, if it is still the draft Send held. A draft the person never tried to send stays put.
 */
@Stable
internal class AgentModelHeldSend {
    private var held by mutableStateOf<String?>(null)

    /** Counts releases, so the composer sends the held draft once for each. */
    var releases by mutableLongStateOf(0L)
        private set

    /** Records that Send for [outgoing] was held. */
    fun hold(outgoing: String) {
        held = outgoing
    }

    /** Asks the composer to send the held draft, when there is one. */
    fun release() {
        if (held != null) releases += 1L
    }

    /** Takes the held draft, so it is sent at most once; null when none is held. */
    fun take(): String? = held.also { held = null }

    /** Forgets the held draft once it was sent or the choice that held it is gone. */
    fun clear() {
        held = null
    }
}
