package dev.ipf.whitenoise.android.updates

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel

/** Counts update notification taps the shell has not opened yet, retained so recreation keeps an unopened tap. */
internal class AppUpdateTapState : ViewModel() {
    var pending by mutableIntStateOf(0)

    /** The unopened taps as a pending route, null once none remain. */
    val route: Int? get() = pending.takeIf { it != 0 }
}
