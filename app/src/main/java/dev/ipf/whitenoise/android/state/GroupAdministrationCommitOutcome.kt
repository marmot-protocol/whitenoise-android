package dev.ipf.whitenoise.android.state

/** How a change of admin roles ended. */
internal enum class GroupAdministrationCommitOutcome {
    /** A relay has the change. */
    COMMITTED,

    /** MDK took the change and no relay has confirmed it, so it is neither done nor failed. */
    STILL_SENDING,

    /** The roster no longer allows it, so nothing was sent. */
    ROSTER_CHANGED,

    /** It would leave the group without an admin, so nothing was sent. */
    KEEP_ONE_ADMIN,

    /** The member already has the role, so nothing was sent. */
    NO_CHANGE,
}
