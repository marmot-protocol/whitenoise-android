package dev.ipf.whitenoise.android.media

import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.rules.ExternalResource
import org.robolectric.RuntimeEnvironment

/** Share tests use a plain Application to prevent startup from consuming the wipe journal. */
internal class ShareCleanupRule : ExternalResource() {
    /** Supply the durable scheduler normally initialized by WhiteNoiseApplication. */
    override fun before() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            RuntimeEnvironment.getApplication(),
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
    }
}
