package dev.ipf.whitenoise.android.core

import org.junit.rules.TestWatcher
import org.junit.runner.Description

/** Pins [AppNetworkRoute.Direct] for JVM/Robolectric tests that exercise direct-route policy checks without MDK JNI. */
class DirectNetworkPolicyRule : TestWatcher() {
    /** Pins the process network route to Direct before a test runs. */
    override fun starting(description: Description) {
        AppNetworkPolicy.setRouteForTest(AppNetworkRoute.Direct)
    }

    /** Clears the test route override after a test finishes. */
    override fun finished(description: Description) {
        AppNetworkPolicy.clearRouteForTest()
    }
}
