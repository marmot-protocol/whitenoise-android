package dev.ipf.whitenoise.android.state

import android.os.Build
import android.util.Log
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatListViewQueryFfi
import dev.ipf.marmotkit.ChatPinStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.RelayTelemetryResourceFfi
import dev.ipf.marmotkit.RelayTelemetryRuntimeConfigFfi
import dev.ipf.whitenoise.android.BuildConfig
import java.util.Locale

/**
 * Drops captured IDs that no longer match [folder] in any view it covers; keeps caller order, never adds. A
 * departed group the folder showed from loaded rows stays selected while MarmotKit still files it under Left.
 */
internal suspend fun ChatsController.revalidateFolderChatListIds(
    folder: ChatFolderQuery,
    groupIds: List<String>,
    owner: ChatListActionOwner,
): List<String>? {
    val revalidate = liveSubscriptions.revalidateChatListQueryIds?.takeIf { chatListActionSessionIsCurrent(owner) }
    return when {
        groupIds.isEmpty() -> emptyList()
        revalidate == null -> null
        else -> {
            val kept = hashSetOf<String>()
            folder.views.forEach { view ->
                val matching = revalidate(owner.accountRef, folder.forView(view), groupIds)
                matching.mapTo(kept) { it.lowercase(Locale.ROOT) }
            }
            val outside = groupIds.filter { it.lowercase(Locale.ROOT) !in kept }
            // Deliberately unfiltered, like the plain path: a departed chat the folder showed was matched by the
            // loaded-rows evaluator, and MarmotKit's Left scope cannot re-evaluate rules such as Unread there, so
            // a selected departed chat stays selected for as long as it is still departed.
            if (outside.isNotEmpty()) {
                revalidate(owner.accountRef, ChatListViewQueryFfi(ChatListViewFfi.LEFT, emptyList()), outside)
                    .mapTo(kept) { it.lowercase(Locale.ROOT) }
            }
            groupIds.filter { it.lowercase(Locale.ROOT) in kept }.takeIf { chatListActionSessionIsCurrent(owner) }
        }
    }
}

internal suspend fun ChatsController.resolveChatListActionRow(
    groupIdHex: String,
    owner: ChatListActionOwner,
): PresentedChatRowFfi? {
    val lookup =
        liveSubscriptions.presentedRowByGroup?.takeIf {
            chatListActionIsCurrent(owner) && owner.activeAccountRef == owner.accountRef
        } ?: return null
    val revision = materializedGroupsRevision
    val rows =
        runCatchingCancellable {
            readAfterRemovals { listOfNotNull(lookup(owner.accountRef, groupIdHex)) }
        }.getOrNull()
    return rows?.singleOrNull()?.takeIf {
        chatListActionIsCurrent(owner) &&
            materializedGroupsRevision == revision &&
            it.row.groupIdHex.equals(groupIdHex, ignoreCase = true)
    }
}

/** Updates retained native rows without inserting an off-window command result into the bounded list. */
internal fun ChatsController.applyChatListActionRow(row: ChatListRowFfi?) {
    if (row != null && containsGroup(row.groupIdHex)) applyChatListRow(row) else scheduleRecompute()
}

/** Boxes a native result so a null row still counts as admitted. */
internal class AdmittedChatListAction<T>(
    val value: T,
)

/**
 * Runs one chat-list row command: [command] only while [owner] is still current, and [apply]
 * only while its session still owns the result. Failures stay quiet for the user and are
 * logged in debug builds, since these are idempotent affordances.
 */
internal suspend fun <T> ChatsController.runAdmittedChatListAction(
    owner: ChatListActionOwner,
    label: String,
    command: suspend MarmotInterface.() -> T,
    apply: suspend (T) -> Unit,
): Boolean =
    runCatchingCancellable {
        val admitted =
            appState.marmotIo {
                if (chatListActionIsCurrent(owner)) AdmittedChatListAction(command()) else null
            }
        if (admitted == null || !chatListActionSessionIsCurrent(owner)) {
            false
        } else {
            apply(admitted.value)
            true
        }
    }.onFailure {
        if (BuildConfig.DEBUG) Log.w("DMChatsController", "$label failed", it)
    }.getOrDefault(false)

/**
 * Fold the engine's normalized pin order into the held rows so the list
 * reorders immediately; the PIN_ORDER_CHANGED trigger (or a snapshot)
 * re-delivers the same state authoritatively moments later.
 */
internal fun ChatsController.applyPinState(state: ChatPinStateFfi) {
    val positionByGroup =
        state.orderedGroupIds
            .withIndex()
            .associate { (index, id) -> id.lowercase() to index.toUInt() }
    var changed = false
    chatRowsByGroup.keys.toList().forEach { key ->
        val position = positionByGroup[key]
        val optimisticState = optimisticChatListPreviewByGroup[key]
        val row = optimisticState?.baselineRow ?: chatRowsByGroup[key] ?: return@forEach
        val updated =
            if (position != null) {
                row.copy(pinned = true, pinnedPosition = position)
            } else if (row.pinned) {
                row.copy(pinned = false, pinnedPosition = null)
            } else {
                row
            }
        if (updated == row) return@forEach
        changed = true
        if (optimisticState == null) {
            chatRowsByGroup[key] = updated
        } else {
            optimisticState.baselineRow = updated
            materializeOptimisticChatListPreview(key, optimisticState)
        }
    }
    if (changed) scheduleRecompute()
}

/** Installs the independent OTLP destination; native usage consent remains authoritative. */
internal suspend fun MarmotInterface.configureTelemetryRuntime() {
    val installId = runCatchingCancellable { telemetryInstallId() }.getOrNull().orEmpty()
    setRelayTelemetryRuntimeConfig(
        RelayTelemetryRuntimeConfigFfi(
            otlpEndpoint = BuildConfig.WHITENOISE_OTLP_ENDPOINT.nonBlankOrNull(),
            authorizationBearerToken = BuildConfig.WHITENOISE_OTLP_AUTH_TOKEN.nonBlankOrNull(),
            resource =
                RelayTelemetryResourceFfi(
                    serviceVersion = telemetryServiceVersion(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
                    serviceInstanceId = installId,
                    deploymentEnvironment =
                        telemetryDeploymentEnvironment(BuildConfig.WHITENOISE_DEPLOYMENT_ENVIRONMENT),
                    tenant = BuildConfig.WHITENOISE_TELEMETRY_TENANT.ifBlank { "whitenoise-android" },
                    osType = "linux",
                    osVersion = Build.VERSION.RELEASE.ifBlank { Build.VERSION.SDK_INT.toString() },
                    deviceModelIdentifier = telemetryDeviceModelIdentifier(Build.MODEL),
                ),
        ),
    )
}

internal fun telemetryServiceVersion(
    versionName: String,
    versionCode: Int,
): String = "${versionName.trim()}+$versionCode"

internal fun telemetryDeploymentEnvironment(value: String): String =
    when (val normalized = value.trim().lowercase(Locale.ROOT)) {
        "production", "staging", "development", "test" -> normalized
        "android-release" -> "production"
        "dev" -> "development"
        else -> "production"
    }

internal fun telemetryDeviceModelIdentifier(model: String): String? = model.trim().takeIf { it.isNotEmpty() }
