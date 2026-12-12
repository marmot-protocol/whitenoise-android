package dev.ipf.whitenoise.android

import android.content.Intent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import dev.ipf.whitenoise.android.amber.AmberActivityCoordinator
import dev.ipf.whitenoise.android.state.AppLockController

/** Registers the NIP-55 approval launcher gated on unlocked, started foreground state (#5126). */
internal fun AppCompatActivity.registerGatedAmberLauncher(appLock: AppLockController): ActivityResultLauncher<Intent> {
    val launcher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            AmberActivityCoordinator.deliverResult(result.resultCode == AppCompatActivity.RESULT_OK, result.data)
        }
    AmberActivityCoordinator.attach(applicationContext, launcher) {
        lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && appLock.foregroundWorkAllowed
    }
    return launcher
}
