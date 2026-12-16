package dev.ipf.whitenoise.android.core

/**
 * External destinations opened from settings.
 */
internal object WhiteNoiseUrls {
    const val DONATE =
        "https://ipf.dev/donate/?utm_source=whitenoise_android&utm_medium=app&utm_campaign=donations"

    // GitHub's issue-template picker — opens a pre-filled bug report.
    const val BUG_REPORT = "https://github.com/marmot-protocol/whitenoise-android/issues/new/choose"

    const val PRIVACY_POLICY = "https://www.whitenoise.chat/privacy"
    const val MARMOT_APPS = "https://marmot.build/apps.html"
    const val DOWNLOAD = "https://www.whitenoise.chat/download"

    // Follow the latest reviewed agent setup guidance without requiring an Android release. People read the
    // rendered guide; the setup prompt points the agent at the raw text of the same file.
    const val AGENT_SETUP_GUIDE = "https://github.com/marmot-protocol/marmot-agents/blob/canary/INSTALL.md"
    const val AGENT_SETUP_GUIDE_RAW =
        "https://raw.githubusercontent.com/marmot-protocol/marmot-agents/canary/INSTALL.md"
}

/** The canonical support identity Settings' "Chat with support" opens a direct conversation with. */
object SupportContact {
    const val NPUB = "npub1zymqqmvktw8lkr5dp6zzw5xk3fkdqcynj4l3f080k3amy28ses6setzznv"
}
