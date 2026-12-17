@file:Suppress("FunctionNaming") // Compose surface names follow the repository convention.

package dev.ipf.whitenoise.android.ui.profile

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.IdentityImageCropShape
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.DialogWindowMotion
import dev.ipf.whitenoise.android.ui.common.IdentityImageCropDialog
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.design.rememberPopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.testing.exposePerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

/** Owns the dialog insets once; only the form shrinks/scrolls when the IME reduces the safe viewport. */
@Composable
@Suppress("FunctionNaming")
internal fun ContactPrivateDetailsFrame(
    securePolicy: SecureFlagPolicy,
    onDismiss: () -> Unit,
    actions: @Composable PopupSurfaceMotion.() -> Unit,
    form: @Composable () -> Unit,
    viewportInsets: WindowInsets? = null,
    popupMotion: PopupSurfaceMotion? = null,
    dismissEnabled: () -> Boolean = { true },
) {
    val surface = popupMotion ?: rememberPopupSurfaceMotion(true, onDismiss, dismissEnabled = dismissEnabled)
    if (!surface.visible) return
    Dialog(
        onDismissRequest = surface.dismiss,
        properties =
            DialogProperties(
                securePolicy = securePolicy,
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
    ) {
        DialogWindowMotion(surface.presence)
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(viewportInsets ?: WindowInsets.safeDrawing.union(WindowInsets.ime))
                .padding(WhiteNoiseSpacing.Section)
                .exposePerformanceTestTags(),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier =
                    surface
                        .modifier()
                        .then(surface.inputModifier())
                        .widthIn(max = 560.dp)
                        .fillMaxWidth()
                        .heightIn(max = maxHeight),
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                border = amoledOutlineBorder(),
            ) {
                Column(
                    Modifier.padding(WhiteNoiseSpacing.Section),
                    verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
                ) {
                    Column(
                        Modifier
                            .weight(1f, fill = false)
                            .testTag("private_details.form")
                            .fadingVerticalScroll(rememberScrollState(), backdrop = null),
                        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
                    ) {
                        Text(
                            stringResource(R.string.profile_nickname_and_notes),
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        form()
                    }
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { actions(surface) }
                }
            }
        }
    }
}

/** Android picker/lifecycle adapter around the existing private-details editor and pure picture controls. */
@Composable
// Picker launchers and editor completion must share the same contact and popup lifetime.
@Suppress("LongMethod")
internal fun ContactPrivateDetailsRoot(
    appState: WhiteNoiseAppState,
    account: String,
    contact: String,
    profileName: String,
    nickname: String,
    notes: String,
    ownerIsCurrent: () -> Boolean,
    onDismiss: () -> Unit,
    securePolicy: SecureFlagPolicy,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller =
        remember(appState, account, contact) {
            ContactPictureEditorController(
                appState.contactPictureStore,
                appState.contactPictureStore.reference(account, contact),
                scope,
                ownerIsCurrent,
            )
        }
    DisposableEffect(controller) { onDispose { controller.dispose() } }
    val state by controller.state.collectAsStateWithLifecycle()
    val surface =
        rememberPopupSurfaceMotion(
            true,
            onDismiss = { controller.dismiss(onDismiss) },
            ownerKey = controller,
            dismissEnabled = { !state.busy },
        )
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) controller.pick(context.contentResolver, uri)
        }
    ContactPrivateDetailsDialog(
        profileName,
        nickname,
        notes,
        onDismiss = surface.dismiss,
        popupMotion = surface,
        onSave = { editedNickname, editedNotes ->
            controller.save(
                commit = { picture, current ->
                    appState.saveContactPrivateDetails(account, contact, editedNickname, editedNotes, picture, current)
                },
                onSaved = { surface.close { controller.dismiss(onDismiss) } },
            )
        },
        securePolicy = securePolicy,
        pictureState = state,
        pictureSeed = contact,
        pictureSource =
            if (state.hasPicture) {
                appState.contactAvatarSource(contact, account)
            } else {
                appState.avatarUrl(contact)
            },
        onPickPicture = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        onRepositionPicture = controller::reposition,
        onClearPicture = controller::clear,
    )
    state.crop?.let { source ->
        IdentityImageCropDialog(
            source.preview.asImageBitmap(),
            source.orientedSize,
            IdentityImageCropShape.Circle,
            ownerKey = source to state.cropPresentation,
            onDismiss = controller::dismissCrop,
            onConfirm = controller::confirm,
        )
    }
}
