@file:Suppress("FunctionNaming") // Compose surface names follow the repository convention.

package dev.ipf.whitenoise.android.ui.profile

import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.pickImageOrElse

/** Accessible text actions remain vertically reachable at large font scales in the editor's scroll container. */
@Composable
internal fun ContactPictureControls(
    state: ContactPictureEditorState,
    source: String?,
    title: String,
    seed: String,
    onPick: () -> Unit,
    onReposition: () -> Unit,
    onClear: () -> Unit,
) {
    Column {
        Text(stringResource(R.string.contact_private_picture), style = MaterialTheme.typography.titleSmall)
        // The contact identity seeds the monogram colour exactly as every other surface does.
        Avatar(
            title,
            seed,
            64.dp,
            source.takeIf { state.preview == null },
            state.preview,
            pictureDomain = AvatarImageLoader.publicProfiles(),
        )
        TextButton(onPick, enabled = !state.busy, modifier = Modifier.testTag("contact_picture.pick")) {
            val label = if (state.hasPicture) R.string.contact_picture_replace else R.string.contact_picture_pick
            Text(stringResource(label))
        }
        if (state.hasPicture) {
            TextButton(onReposition, enabled = !state.busy, modifier = Modifier.testTag("contact_picture.crop")) {
                Text(stringResource(R.string.contact_picture_reposition))
            }
            TextButton(onClear, enabled = !state.busy, modifier = Modifier.testTag("contact_picture.clear")) {
                Text(stringResource(R.string.contact_picture_clear))
            }
        }
        Text(stringResource(R.string.contact_picture_local_only), style = MaterialTheme.typography.bodySmall)
        if (state.failed) Text(stringResource(R.string.contact_picture_failed), color = MaterialTheme.colorScheme.error)
        if (state.pickerUnavailable) {
            Text(
                stringResource(R.string.photo_picker_unavailable),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("contact_picture.picker_unavailable"),
            )
        }
    }
}

/** Opens the photo picker through [picker], or shows in the editor that the device has no photo picker (#6392). */
internal fun ContactPictureEditorController.choosePicture(picker: ActivityResultLauncher<PickVisualMediaRequest>) {
    pickerUnavailable = false
    picker.pickImageOrElse { pickerUnavailable = true }
}
