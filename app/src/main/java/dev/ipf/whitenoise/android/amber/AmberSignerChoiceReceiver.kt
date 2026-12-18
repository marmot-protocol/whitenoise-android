package dev.ipf.whitenoise.android.amber

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.chooser.ChooserResult
import androidx.core.content.IntentCompat
import dev.ipf.whitenoise.android.readableInboundIntent

/** Receives the system chooser's trusted component selection for NIP-55 login. */
class AmberSignerChoiceReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val safeIntent = readableInboundIntent(intent) ?: return
        val requestId = safeIntent.getStringExtra(AmberSignerRelay.EXTRA_CHOOSER_REQUEST_ID)
        val component = chosenSignerComponent(safeIntent)
        AmberSignerRelay.recordHandledSignerPackage(requestId, component?.packageName)
    }
}

internal fun chosenSignerComponent(intent: Intent): ComponentName? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
        val result = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_CHOOSER_RESULT, ChooserResult::class.java)
        if (result?.type == ChooserResult.CHOOSER_RESULT_SELECTED_COMPONENT) {
            return result.selectedComponent
        }
    }
    return IntentCompat.getParcelableExtra(intent, Intent.EXTRA_CHOSEN_COMPONENT, ComponentName::class.java)
}
