package dev.ipf.whitenoise.android.ui.navigation

import android.content.Intent
import android.os.Bundle
import android.os.Parcel
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController

/** Recreates the shell from parcelled saved state and the original task intent without retaining its ViewModels. */
internal fun restoreShellAfterProcessDeath(
    activity: ActivityController<MainActivity>,
    launch: Intent,
    inspectSavedState: (Parcel) -> Unit = {},
): ActivityController<MainActivity> {
    val saved = Bundle()
    activity.pause().stop()
    activity.saveInstanceState(saved)
    activity.destroy()
    ApplicationProvider.getApplicationContext<WhiteNoiseApplication>().mainShellProcessState.release()
    val restored =
        Parcel.obtain().run {
            try {
                writeBundle(saved)
                inspectSavedState(this)
                setDataPosition(0)
                requireNotNull(readBundle(MainActivity::class.java.classLoader))
            } finally {
                recycle()
            }
        }
    return Robolectric.buildActivity(MainActivity::class.java, Intent(launch)).setup(restored)
}
