package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.marmotkit.AccountRelayListsFfi
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/** Records each list written to MarmotKit and holds its reply until the test releases it. */
internal class HeldRelaySetter {
    val writes = mutableListOf<Pair<String, List<String>>>()
    val accounts = mutableSetOf<String>()
    private var reply: Continuation<AccountRelayListsFfi>? = null

    /** Suspends one native setter call after recording what it publishes. */
    fun hold(
        list: String,
        args: Array<out Any?>,
    ): Any {
        @Suppress("UNCHECKED_CAST")
        reply = args.last() as Continuation<AccountRelayListsFfi>
        accounts += args[0] as String
        writes += list to (args[1] as List<*>).map { it as String }
        return COROUTINE_SUSPENDED
    }

    /** Answers the held call. */
    fun release(result: Result<AccountRelayListsFfi>) {
        val held = checkNotNull(reply)
        reply = null
        held.resumeWith(result)
    }
}
