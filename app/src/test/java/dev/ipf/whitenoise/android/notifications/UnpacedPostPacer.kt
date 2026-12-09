package dev.ipf.whitenoise.android.notifications

/**
 * A write pacer that never waits. Presenter tests post many cards back to back to check routing, flags or content,
 * not the platform rate limit; the process-wide pacer would make each write past its burst wait 220 ms of real time
 * and carry its drained bucket into the next test. NotificationPostPacerTest covers pacing itself.
 */
internal fun unpacedPostPacer(): NotificationPostPacer =
    NotificationPostPacer(burstCapacity = Int.MAX_VALUE, sleep = { error("an unpaced test pacer never waits") })
