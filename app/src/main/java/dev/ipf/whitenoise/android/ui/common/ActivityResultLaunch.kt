package dev.ipf.whitenoise.android.ui.common

import android.content.ActivityNotFoundException
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/**
 * Starts this launcher with [input], or runs [onUnavailable] when no installed app can answer it, such as on a device
 * or work profile without a photo or file picker (#6392). Returns whether the request was handed to Android.
 */
internal inline fun <I> ActivityResultLauncher<I>.launchOrElse(
    input: I,
    onUnavailable: () -> Unit,
): Boolean =
    try {
        launch(input)
        true
    } catch (_: ActivityNotFoundException) {
        onUnavailable()
        false
    }

/** Opens the photo picker for one image, or runs [onUnavailable] when there is no photo picker. */
internal inline fun ActivityResultLauncher<PickVisualMediaRequest>.pickImageOrElse(onUnavailable: () -> Unit): Boolean =
    launchOrElse(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly), onUnavailable)

/** Opens the photo picker for one image, or tells the person through [appState] that no photo picker is available. */
internal fun ActivityResultLauncher<PickVisualMediaRequest>.pickImageOrNotify(appState: WhiteNoiseAppState): Boolean =
    pickImageOrElse { appState.present(R.string.photo_picker_unavailable) }

/** Opens the file picker for [mimeTypes], or tells the person through [appState] that no file picker is available. */
internal fun ActivityResultLauncher<Array<String>>.openDocumentOrNotify(
    mimeTypes: Array<String>,
    appState: WhiteNoiseAppState,
): Boolean = launchOrElse(mimeTypes) { appState.present(R.string.document_picker_unavailable) }
