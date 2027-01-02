package dev.ipf.whitenoise.android.notifications

import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

/**
 * Days to look ahead for a schedule's next start. One week covers every weekday set; the second week covers
 * a start skipped because its window collapsed in a DST gap.
 */
private const val SCHEDULE_LOOKAHEAD_DAYS = 15L

private const val ONE_HOUR_MS = 60L * 60L * 1_000L

/** How long a profile the user turns on by hand stays on. */
internal enum class NotificationProfileDuration { ONE_HOUR, UNTIL_SCHEDULE_END, UNTIL_TURNED_OFF }

/**
 * When a profile turned on at [nowMs] for [duration] turns off again; null keeps it on until turned off.
 * Read [nowMs] when the user chooses, so the end is never in the past. Until-schedule-end falls back to one
 * hour if [profile] no longer has a running schedule.
 */
internal fun notificationProfileManualUntilMs(
    profile: NotificationProfile,
    duration: NotificationProfileDuration,
    nowMs: Long,
    zone: ZoneId,
): Long? {
    val scheduleEnd = profile.schedule?.takeIf { it.enabled && it.isValid }?.endMinuteOfDay
    return when (duration) {
        NotificationProfileDuration.ONE_HOUR -> nowMs + ONE_HOUR_MS
        NotificationProfileDuration.UNTIL_SCHEDULE_END ->
            scheduleEnd?.let { nextLocalTimeMs(it, nowMs, zone) } ?: (nowMs + ONE_HOUR_MS)
        NotificationProfileDuration.UNTIL_TURNED_OFF -> null
    }
}

/**
 * The profile in force at [nowMs] in [zone]. A live manual choice wins. A live pause hides windows already
 * open when it began. Among eligible windows, the latest start wins, with ties going to the earlier profile.
 */
internal fun activeNotificationProfile(
    state: NotificationProfilesState,
    nowMs: Long,
    zone: ZoneId,
): ActiveNotificationProfile? {
    val manual = state.manual
    val on = (manual as? NotificationProfileManual.On)?.takeIf { it.untilMs == null || nowMs < it.untilMs }
    val manualProfile = on?.let { choice -> state.profiles.firstOrNull { it.id == choice.profileId } }
    val pause = (manual as? NotificationProfileManual.Paused)?.takeIf { nowMs < it.untilMs }
    return when {
        manualProfile != null -> ActiveNotificationProfile(manualProfile, NotificationProfileSource.MANUAL, on.untilMs)
        pause != null && pause.startedAtMs == null -> null
        else -> scheduledNotificationProfile(state, nowMs, zone, pause?.startedAtMs)
    }
}

/** The open scheduled window that started last; ties go to the earlier listed profile. */
private fun scheduledNotificationProfile(
    state: NotificationProfilesState,
    nowMs: Long,
    zone: ZoneId,
    pausedAtMs: Long?,
): ActiveNotificationProfile? {
    val open =
        state.profiles.mapNotNull { profile ->
            profile.schedule
                ?.let { scheduleWindowContaining(it, nowMs, zone) }
                ?.takeUnless { pausedAtMs != null && pausedAtMs in it.startMs until it.endMs }
                ?.let { profile to it }
        }
    // maxByOrNull keeps the first of equal keys, so list order breaks ties.
    return open.maxByOrNull { it.second.startMs }?.let { (profile, window) ->
        ActiveNotificationProfile(profile, NotificationProfileSource.SCHEDULE, window.endMs)
    }
}

/** How long after a held-back message a second one from the same person may notify. */
private val GroupChangeTriggers =
    setOf(
        NotificationTriggerFfi.GROUP_INVITE,
        NotificationTriggerFfi.REMOVED_FROM_GROUP,
        NotificationTriggerFfi.MADE_ADMIN,
        NotificationTriggerFfi.REMOVED_AS_ADMIN,
    )

/** A new text message rather than a reaction or a membership event: the only kind that counts as repeated. */
internal fun isNotificationProfileMessage(update: NotificationUpdateFfi): Boolean =
    update.trigger == NotificationTriggerFfi.NEW_MESSAGE && !LocalNotificationFormatter.isReaction(update)

/**
 * Whether an active profile keeps [update] from being posted. Own messages are left to the existing policy.
 * An allowed chat or person, and each exception the profile switches on (direct messages, mentions, invites
 * and group changes, or a [repeated] message from someone just held back), lets the update through.
 * Everything else is held back, including reactions and membership events.
 */
internal fun notificationProfileSuppresses(
    active: NotificationProfile?,
    update: NotificationUpdateFfi,
    repeated: Boolean = false,
    directConversation: Boolean = update.isDm,
    allowedChatAliases: Set<String> = emptySet(),
): Boolean {
    val profile = active?.takeUnless { update.isFromSelf } ?: return false
    val sender =
        update.sender.accountIdHex
            .trim()
            .lowercase(Locale.ROOT)
    val person = NotificationProfilePerson(update.accountRef, sender)
    val message = isNotificationProfileMessage(update)
    val chat = NotificationProfileChat(update.accountRef, update.groupIdHex.lowercase(Locale.ROOT))
    val allowedAlias =
        allowedChatAliases.any { id ->
            NotificationProfileChat(update.accountRef, id.lowercase(Locale.ROOT)) in profile.allowedChats
        }
    val allowed =
        chat in profile.allowedChats ||
            allowedAlias ||
            person in profile.allowedPeople ||
            (profile.allowAllDirectMessages && directConversation) ||
            (profile.allowMentions && message && update.isMention) ||
            (profile.allowGroupChanges && update.trigger in GroupChangeTriggers) ||
            (profile.allowRepeatedMessages && message && repeated)
    return !allowed
}

/** The next instant after [nowMs] at which [activeNotificationProfile] may change, or null if none is scheduled. */
internal fun nextNotificationProfileTransitionMs(
    state: NotificationProfilesState,
    nowMs: Long,
    zone: ZoneId,
): Long? {
    val candidates = mutableListOf<Long>()
    when (val manual = state.manual) {
        is NotificationProfileManual.On -> manual.untilMs?.let(candidates::add)
        is NotificationProfileManual.Paused -> candidates += manual.untilMs
        null -> Unit
    }
    state.profiles.mapNotNull { it.schedule }.filter { it.enabled && it.isValid }.forEach { schedule ->
        scheduleWindowContaining(schedule, nowMs, zone)?.let { candidates += it.endMs }
        nextScheduleStartMs(schedule, nowMs, zone)?.let(candidates::add)
    }
    return candidates.filter { it > nowMs }.minOrNull()
}

/** The occurrence of [schedule] containing [nowMs], or null when it is off, invalid or outside every window. */
internal fun scheduleWindowContaining(
    schedule: NotificationProfileSchedule,
    nowMs: Long,
    zone: ZoneId,
): NotificationProfileWindow? {
    if (!schedule.enabled || !schedule.isValid) return null
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    return listOf(today, today.minusDays(1))
        .mapNotNull { day -> scheduleWindowStartingOn(schedule, day, zone) }
        .filter { nowMs >= it.startMs && nowMs < it.endMs }
        .maxByOrNull { it.startMs }
}

/** The next local occurrence of [minuteOfDay] strictly after [nowMs]. */
internal fun nextLocalTimeMs(
    minuteOfDay: Int,
    nowMs: Long,
    zone: ZoneId,
): Long {
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val time = localTime(minuteOfDay)
    val candidate = ZonedDateTime.of(today, time, zone).toInstant().toEpochMilli()
    return if (candidate > nowMs) {
        candidate
    } else {
        ZonedDateTime.of(today.plusDays(1), time, zone).toInstant().toEpochMilli()
    }
}

/** The window of [schedule] that starts on [day], or null when [day] is not selected or the window collapses. */
private fun scheduleWindowStartingOn(
    schedule: NotificationProfileSchedule,
    day: LocalDate,
    zone: ZoneId,
): NotificationProfileWindow? {
    if (day.dayOfWeek !in schedule.days) return null
    // ZonedDateTime.of moves a time in a DST gap forward by the gap and takes the earlier offset in an overlap.
    val start = ZonedDateTime.of(day, localTime(schedule.startMinuteOfDay), zone).toInstant().toEpochMilli()
    val endDay = if (schedule.endsNextDay) day.plusDays(1) else day
    val end = ZonedDateTime.of(endDay, localTime(schedule.endMinuteOfDay), zone).toInstant().toEpochMilli()
    return if (end > start) NotificationProfileWindow(start, end) else null
}

/** The first start of [schedule] strictly after [nowMs] within the next two weeks. */
private fun nextScheduleStartMs(
    schedule: NotificationProfileSchedule,
    nowMs: Long,
    zone: ZoneId,
): Long? {
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    return (0L..SCHEDULE_LOOKAHEAD_DAYS)
        .asSequence()
        .mapNotNull { offset -> scheduleWindowStartingOn(schedule, today.plusDays(offset), zone) }
        .map { it.startMs }
        .firstOrNull { it > nowMs }
}

private fun localTime(minuteOfDay: Int): LocalTime {
    val minutes = minuteOfDay.coerceIn(0, MINUTES_PER_DAY - 1).toLong()
    return LocalTime.MIDNIGHT.plusMinutes(minutes)
}
