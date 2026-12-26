package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R

/**
 * Makes an identity avatar the button that opens its picture. Like the Settings avatar, the button is named and not
 * only given a click label, so a screen reader reads "View profile picture" instead of the avatar's initials.
 */
@Composable
internal fun Modifier.viewPictureButton(
    enabled: Boolean,
    onClick: () -> Unit,
): Modifier {
    val label = stringResource(R.string.profile_view_picture)
    return clickable(enabled = enabled, onClickLabel = label, role = Role.Button, onClick = onClick).namedButton(label)
}

/** Names an avatar whose own touch target opens its picture, matching [viewPictureButton]. */
@Composable
internal fun Modifier.viewPictureName(): Modifier = namedButton(stringResource(R.string.profile_view_picture))

/** The Settings avatar's pattern: a content description and the button role on the clickable node itself. */
private fun Modifier.namedButton(label: String): Modifier =
    semantics {
        contentDescription = label
        role = Role.Button
    }
