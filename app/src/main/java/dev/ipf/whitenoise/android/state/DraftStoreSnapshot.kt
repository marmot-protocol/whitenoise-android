package dev.ipf.whitenoise.android.state

/** Snapshots every drafted-at (unix seconds) for [accountRef] under one lock acquisition. */
internal fun DraftStore.draftedAtSecondsSnapshot(accountRef: String): Map<String, ULong> =
    synchronized(lock) {
        if (draftedAtSeconds.isEmpty()) return emptyMap()
        val prefix = "$accountRef "
        var result: HashMap<String, ULong>? = null
        for ((k, seconds) in draftedAtSeconds) {
            if (k.startsWith(prefix)) {
                val map = result ?: HashMap<String, ULong>().also { result = it }
                map[k.substring(prefix.length)] = seconds.toULong()
            }
        }
        result ?: emptyMap()
    }
