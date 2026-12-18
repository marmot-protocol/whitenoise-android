package dev.ipf.whitenoise.android.state

import org.json.JSONArray
import org.json.JSONObject

internal const val PENDING_ERASE_CLEANUP_KEY = "erase_all_app_data_cleanup"

/**
 * Saves only unfinished accounts and their already-redacted report. Android removes the snapshot with the
 * rest of the app data. An unconfirmed run with no reported failures cannot authorize an automatic clear.
 */
internal fun WhiteNoiseAppState.savePendingEraseCleanup(outcome: EraseAllOutcome) {
    val unfinished = outcome.cleanupUnfinished
    val snapshot = if (unfinished.isNotEmpty() || outcome.everyAccountErased) encodeEraseCleanup(unfinished) else null
    preferences.edit().putString(PENDING_ERASE_CLEANUP_KEY, snapshot).commit()
}

/** Reads the last completed wipe report. A missing or unreadable snapshot is an unconfirmed outcome. */
internal fun WhiteNoiseAppState.readPendingEraseCleanup(): EraseAllOutcome? =
    runCatching {
        preferences.getString(PENDING_ERASE_CLEANUP_KEY, null)?.let(::decodeEraseCleanup)
    }.getOrNull()

/** Records the display data needed to show the unfinished cleanup after the accounts are gone. */
private fun encodeEraseCleanup(accounts: List<ErasedAccount>): String =
    JSONArray(
        accounts.map { account ->
            JSONObject()
                .put("label", account.label)
                .put("name", account.name)
                .put("report", account.report?.let(::encodeWipeReport))
        },
    ).toString()

/** Stores relay, device and local cleanup outcomes together. */
private fun encodeWipeReport(report: WipeReport): JSONObject =
    JSONObject()
        .put("devicesNotReached", report.otherDevicesNotReached)
        .put("chatsLeftToOtherDevices", report.chatsLeftToOtherDevices)
        .put("stages", JSONArray(report.stages.map(::encodeWipeStage)))

/** Stores the typed stage and its redacted failure rows. */
private fun encodeWipeStage(stage: WipeStageReport): JSONObject =
    JSONObject()
        .put("stage", stage.stage.name)
        .put("completed", stage.completedCount)
        .put(
            "failures",
            JSONArray(stage.failures.map { JSONObject().put("subject", it.subject).put("reason", it.reason) }),
        )

/** Builds the outcome shown after a fresh account read has confirmed the device has no accounts. */
private fun decodeEraseCleanup(snapshot: String): EraseAllOutcome {
    val accounts = JSONArray(snapshot)
    // Android's parser accepts trailing content. Only the exact clean record can authorize an automatic clear.
    require(accounts.length() > 0 || snapshot == "[]")
    return EraseAllOutcome(
        accounts =
            accounts.readObjects { account ->
                ErasedAccount(
                    label = account.getString("label"),
                    name = account.getString("name"),
                    erased = true,
                    report = account.optJSONObject("report")?.let(::decodeWipeReport),
                )
            },
        accountsRemain = false,
    )
}

/** Reads the recorded wipe stages and the result of notifying other devices. */
private fun decodeWipeReport(report: JSONObject): WipeReport =
    WipeReport(
        stages = report.getJSONArray("stages").readObjects(::decodeWipeStage),
        chatsLeftToOtherDevices = report.getInt("chatsLeftToOtherDevices"),
        otherDevicesNotReached = report.getBoolean("devicesNotReached"),
    )

/** Reads a recorded stage, treating a missing count or item subject as absent. */
private fun decodeWipeStage(stage: JSONObject): WipeStageReport =
    WipeStageReport(
        stage = WipeStage.valueOf(stage.getString("stage")),
        completedCount = if (stage.has("completed")) stage.getInt("completed") else null,
        failures =
            stage.getJSONArray("failures").readObjects { failure ->
                WipeFailureItem(
                    subject = if (failure.has("subject")) failure.getString("subject") else null,
                    reason = failure.getString("reason"),
                )
            },
    )

/** Reads each object or rejects the snapshot if an entry has the wrong type. */
private inline fun <T> JSONArray.readObjects(read: (JSONObject) -> T): List<T> =
    List(length()) { index ->
        read(getJSONObject(index))
    }
