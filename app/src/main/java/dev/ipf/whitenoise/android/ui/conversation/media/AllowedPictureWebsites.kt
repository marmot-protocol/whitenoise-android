package dev.ipf.whitenoise.android.ui.conversation.media

import java.util.concurrent.ConcurrentHashMap

/**
 * Websites whose pictures an account allowed. One answer covers every HTML file it opens until the app's process ends.
 * It is never written down, so a restart asks again and the device keeps no record of the websites.
 */
internal class AllowedPictureWebsites {
    private val allowed = ConcurrentHashMap.newKeySet<Pair<String, String>>()

    /** Remembers [websites] for [account] alone, so that no website can tie two accounts together by itself. */
    fun allow(
        account: String,
        websites: Collection<String>,
    ) {
        websites.forEach { allowed += account to it }
    }

    /** True when [account] allowed exactly this [website]. A subdomain is another website. */
    fun allows(
        account: String,
        website: String,
    ): Boolean = (account to website) in allowed

    companion object {
        /** The answers of the running app. */
        val ofThisProcess = AllowedPictureWebsites()
    }
}
