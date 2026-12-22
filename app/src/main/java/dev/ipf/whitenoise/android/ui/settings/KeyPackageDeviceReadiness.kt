package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.marmotkit.AccountKeyPackageFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.QuantumSafeReadiness

/** The answer Key packages opens with: can others invite this device to quantum-safe chats. */
internal enum class KeyPackageDeviceReadiness(
    @param:StringRes val titleRes: Int,
    @param:StringRes val detailRes: Int?,
    @param:DrawableRes val iconRes: Int,
) {
    /** No status has been read yet, or a new read is replacing one that failed. */
    Checking(R.string.key_package_device_checking, null, R.drawable.ic_info),

    /** MDK reports a published quantum-safe slot backed by an account key. */
    Ready(R.string.quantum_safe_ready, R.string.key_package_device_ready_detail, R.drawable.ic_quantum_safe_lock),

    /** The status was read and holds no such slot. */
    NotPublished(
        R.string.key_package_device_not_published,
        R.string.key_package_device_not_published_detail,
        R.drawable.ic_info,
    ),

    /** The read succeeded without a status, so nothing is known about this device. */
    Unavailable(
        R.string.key_package_device_unavailable,
        R.string.key_package_device_refresh_detail,
        R.drawable.ic_info,
    ),

    /** The read failed. */
    Failed(R.string.key_package_device_failed, R.string.key_package_device_refresh_detail, R.drawable.ic_error),
}

/** Resolves the answer from the last status [read], a confirmed status stays while a refresh is [loading]. */
internal fun keyPackageDeviceReadiness(
    read: DeviceSecurityReadOutcome?,
    loading: Boolean,
): KeyPackageDeviceReadiness =
    when {
        QuantumSafeReadiness.isReady(read?.status) -> KeyPackageDeviceReadiness.Ready
        read?.status != null -> KeyPackageDeviceReadiness.NotPublished
        read == null || loading -> KeyPackageDeviceReadiness.Checking
        read.failed -> KeyPackageDeviceReadiness.Failed
        else -> KeyPackageDeviceReadiness.Unavailable
    }

/** Shows [readiness] as one row that screen readers announce when the answer changes. */
@Composable
internal fun KeyPackageDeviceReadinessRow(readiness: KeyPackageDeviceReadiness) {
    SettingsGroup {
        row("device_readiness") { context ->
            SettingsGroupPanel(context) {
                SettingsRichRow(
                    headlineContent = { Text(stringResource(readiness.titleRes)) },
                    supportingContent =
                        readiness.detailRes?.let { detail ->
                            {
                                Text(
                                    stringResource(detail),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                    leadingContent = { SettingsLeadingIcon(readiness.iconRes) },
                    modifier =
                        Modifier
                            .testTag("key_packages.device_readiness")
                            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }
}

/** Emits this device's own key packages below its readiness, then what they do and do not change. */
internal fun LazyListScope.currentDeviceKeyPackageItems(
    presentation: KeyPackagesPresentation,
    actionsEnabled: Boolean,
    onDelete: (AccountKeyPackageFfi) -> Unit,
) {
    itemsIndexed(
        presentation.currentSlots,
        key = { index, slot -> "slot-${slot.ciphersuite}:$index" },
    ) { _, slot ->
        CurrentKeyPackageSlotCard(
            slot = slot,
            actionsEnabled = actionsEnabled,
            onDelete = onDelete,
        )
    }
    item { SettingsExplainer(stringResource(R.string.key_package_device_help)) }
}
