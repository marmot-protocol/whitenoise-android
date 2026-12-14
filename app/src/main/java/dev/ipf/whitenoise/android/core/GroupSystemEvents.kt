package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.GroupSystemEventFfi
import dev.ipf.marmotkit.GroupSystemEventProvenanceFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi

/**
 * How a chat-list preview names the member a system row affected: [selfAccountIdHex] is the reader, so
 * their own change takes the localized "You" form, and [subjectName] resolves anyone else's local label
 * (nickname, cached profile name or a shortened npub). It is only ever asked about an authenticated
 * subject id, never about a name or id claimed by a member-authored payload.
 */
class GroupSystemPreviewNames(
    val selfAccountIdHex: String?,
    val subjectName: (accountIdHex: String) -> String?,
)

data class GroupRenameDiffNames(
    val oldName: String,
    val newName: String,
)

/**
 * Localized format strings for group system rows, threaded in from string
 * resources the same way as [MessageTextCopy]. Active forms take the actor's
 * resolved display name; passive forms cover unattributed changes (e.g. a
 * convergence reorg where the committer isn't resolved).
 */
data class GroupSystemCopy(
    val upgraded: String,
    val memberAddedFormat: String,
    val memberAddedPassiveFormat: String,
    val memberRemovedFormat: String,
    val memberRemovedPassiveFormat: String,
    val memberLeftFormat: String,
    val adminAddedFormat: String,
    val adminAddedPassiveFormat: String,
    val adminRemovedFormat: String,
    val adminRemovedPassiveFormat: String,
    val renamedFormat: String,
    val renamedPassiveFormat: String,
    // Rename diff forms used when the previous name is known. %1$s = actor,
    // %2$s = old name, %3$s = new name (active); %1$s = old, %2$s = new
    // (passive). Both names are sanitized and rendered inside explicit visual
    // delimiters so peer-supplied text can't impersonate the surrounding row.
    val renamedDiffFormat: String,
    val renamedDiffPassiveFormat: String,
    val namedFormat: String,
    val namedPassiveFormat: String,
    val avatarChangedFormat: String,
    val avatarChangedPassive: String,
    // Dedicated self forms rather than substituting a pronoun into the name
    // slot — inflected locales conjugate around the pronoun (passive voice,
    // verb agreement), so "You" can't just replace %1$s.
    val youMemberAddedFormat: String,
    val memberAddedYouFormat: String,
    val memberAddedYouPassive: String,
    val youMemberRemovedFormat: String,
    val memberRemovedYouFormat: String,
    val memberRemovedYouPassive: String,
    val youMemberLeft: String,
    val youAdminAddedFormat: String,
    val adminAddedYouFormat: String,
    val adminAddedYouPassive: String,
    val youAdminRemovedFormat: String,
    val adminRemovedYouFormat: String,
    val adminRemovedYouPassive: String,
    val youRenamedFormat: String,
    // Self rename diff: %1$s = old name, %2$s = new name.
    val youRenamedDiffFormat: String,
    val youNamedFormat: String,
    val youAvatarChanged: String,
    val disappearingSetFormat: String,
    val disappearingSetYouFormat: String,
    val disappearingSetPassiveFormat: String,
    val disappearingOffFormat: String,
    val disappearingOffYou: String,
    val disappearingOffPassive: String,
    val someone: String,
    val fallback: String,
) {
    companion object {
        val Default =
            GroupSystemCopy(
                upgraded = "This chat was upgraded",
                memberAddedFormat = "%1\$s added %2\$s",
                memberAddedPassiveFormat = "%1\$s was added",
                memberRemovedFormat = "%1\$s removed %2\$s",
                memberRemovedPassiveFormat = "%1\$s was removed",
                memberLeftFormat = "%1\$s left",
                adminAddedFormat = "%1\$s made %2\$s an admin",
                adminAddedPassiveFormat = "%1\$s was made an admin",
                adminRemovedFormat = "%1\$s removed %2\$s as admin",
                adminRemovedPassiveFormat = "%1\$s is no longer an admin",
                renamedFormat = "%1\$s renamed the group to “%2\$s”",
                renamedPassiveFormat = "The group was renamed to “%1\$s”",
                renamedDiffFormat = "%1\$s renamed the group from “%2\$s” to “%3\$s”",
                renamedDiffPassiveFormat = "The group was renamed from “%1\$s” to “%2\$s”",
                namedFormat = "%1\$s named the group “%2\$s”",
                namedPassiveFormat = "The group was named “%1\$s”",
                avatarChangedFormat = "%1\$s changed the group avatar",
                avatarChangedPassive = "The group avatar changed",
                youMemberAddedFormat = "You added %1\$s",
                memberAddedYouFormat = "%1\$s added you",
                memberAddedYouPassive = "You were added",
                youMemberRemovedFormat = "You removed %1\$s",
                memberRemovedYouFormat = "%1\$s removed you",
                memberRemovedYouPassive = "You were removed",
                youMemberLeft = "You left",
                youAdminAddedFormat = "You made %1\$s an admin",
                adminAddedYouFormat = "%1\$s made you an admin",
                adminAddedYouPassive = "You are now an admin",
                youAdminRemovedFormat = "You removed %1\$s as admin",
                adminRemovedYouFormat = "%1\$s removed you as admin",
                adminRemovedYouPassive = "You are no longer an admin",
                youRenamedFormat = "You renamed the group to “%1\$s”",
                youRenamedDiffFormat = "You renamed the group from “%1\$s” to “%2\$s”",
                youNamedFormat = "You named the group “%1\$s”",
                youAvatarChanged = "You changed the group avatar",
                disappearingSetFormat = "%1\$s set messages to disappear after %2\$s",
                disappearingSetYouFormat = "You set messages to disappear after %1\$s",
                disappearingSetPassiveFormat = "Messages now disappear after %1\$s",
                disappearingOffFormat = "%1\$s turned off disappearing messages",
                disappearingOffYou = "You turned off disappearing messages",
                disappearingOffPassive = "Disappearing messages are off",
                someone = "Someone",
                fallback = "Group updated",
            )
    }
}

object GroupSystemEvents {
    private const val TypeMemberAdded = "member_added"
    private const val TypeMemberRemoved = "member_removed"
    private const val TypeMemberLeft = "member_left"
    private const val TypeAdminAdded = "admin_added"
    private const val TypeAdminRemoved = "admin_removed"
    private const val TypeGroupRenamed = "group_renamed"
    private const val TypeGroupAvatarChanged = "group_avatar_changed"
    private const val TypeDisappearingTimerChanged = "disappearing_timer_changed"

    /**
     * Parses kind-1210 JSON content. Null when [plaintext] isn't a group
     * system payload — the caller still must not fall back to chat-body
     * rendering for a kind-1210 record; use [GroupSystemCopy.fallback].
     *
     * This fallback handles anything that is not an authenticated state-change
     * projection, including member-authored kind-1210 messages even when
     * Marmot successfully schema-parsed them into GroupSystemEventFfi. The
     * payload's `data.actor` / `data.subject` are unauthenticated claims and
     * are deliberately NOT surfaced — `actor` stays null so [actorHex]
     * attributes the row to the MLS-authenticated envelope sender, and
     * `subject` stays null so [summary] can never name (or "you"-address)
     * whoever the payload claims was acted on. Display fields are retained only
     * to backfill an older authenticated projection; fallback-only events render
     * as neutral [GroupSystemCopy.fallback]. See #985 and #1318.
     */
    fun parse(plaintext: String): GroupSystemEvent? = GroupSystemEventJson.parse(plaintext)

    /**
     * MarmotKit 0.10.1 states provenance rather than leaving the host to infer it. A member-authored row
     * that merely schema-parsed is no longer treated as an authenticated state change, which is the
     * distinction #985 and #1318 are about; its actor and subject are dropped with it so a summary can
     * never name whoever the payload claims acted. Prepared display names ride along as a fallback for a
     * reader with no local name for that account.
     */
    private fun fromFfi(ffi: GroupSystemEventFfi): GroupSystemEvent {
        val authenticated = ffi.provenance == GroupSystemEventProvenanceFfi.AUTHENTICATED_GROUP_STATE
        return GroupSystemEvent(
            systemType = ffi.systemType,
            text = ffi.text,
            actor = ffi.actorAccountIdHex.takeIf { authenticated },
            subject = ffi.subjectAccountIdHex.takeIf { authenticated },
            name = ffi.name,
            oldName = ffi.oldName?.takeIf { it.isNotBlank() },
            oldNameKnown = ffi.oldName != null,
            oldRetentionSeconds = ffi.oldRetentionSeconds,
            newRetentionSeconds = ffi.newRetentionSeconds,
            fromAuthenticatedStateProjection = authenticated,
            actorDisplayName = ProfileSanitizer.displayName(ffi.actorDisplayName)?.takeIf { authenticated },
            subjectDisplayName = ProfileSanitizer.displayName(ffi.subjectDisplayName)?.takeIf { authenticated },
        )
    }

    /**
     * The name a system row should show for one participant. A local name wins, because the reader's own
     * nickname or a cached profile is what they recognise. When the local lookup only produced an identity
     * (an npub or a raw key, which is what [WhiteNoiseAppState.displayName] falls back to), MarmotKit's
     * prepared label from the authenticated projection reads better, so it is preferred instead.
     */
    fun preferredName(
        localName: String?,
        preparedName: String?,
    ): String? {
        val local = localName?.trim()?.takeIf { it.isNotEmpty() }
        if (local != null && !IdentityFormatter.isNostrIdentityFallback(local)) return local
        // With nothing better, the caller's own value comes back untouched, blank included: [summary]
        // distinguishes a blank name from an absent one, and this helper must not change that outcome.
        return preparedName?.trim()?.takeIf { it.isNotEmpty() } ?: localName
    }

    /**
     * Resolve a timeline kind-1210 row without treating successful schema
     * parsing as state authentication. Marmot synthesizes real MLS state rows
     * with `direction == "system"` and no source message; ordinary sent/received
     * app messages always have another direction and are rendered neutrally.
     *
     * Trusted projections now carry the previous name, but for older rows we
     * still backfill `oldName` from their trusted synthesized JSON payload.
     */
    fun resolve(
        record: TimelineMessageRecordFfi,
        structured: GroupSystemEventFfi? = record.groupSystem,
    ): GroupSystemEvent? {
        if (record.kind != 1210uL) return null
        if (record.direction != "system" || record.sourceMessageIdHex != null) {
            return parse(record.plaintext)
        }
        return resolveAuthenticatedStateProjection(record.plaintext, structured)
    }

    /** App-record equivalent; `direction` is the engine-controlled provenance. */
    fun resolve(
        record: AppMessageRecordFfi,
        structured: GroupSystemEventFfi?,
    ): GroupSystemEvent? {
        if (record.kind != 1210uL) return null
        if (record.direction != "system") return parse(record.plaintext)
        return resolveAuthenticatedStateProjection(record.plaintext, structured)
    }

    private fun resolveAuthenticatedStateProjection(
        plaintext: String,
        structured: GroupSystemEventFfi?,
    ): GroupSystemEvent? =
        structured?.let { ffi ->
            val structuredEvent = fromFfi(ffi)
            val parsed = parse(plaintext)
            if (!structuredEvent.oldNameKnown && parsed?.oldNameKnown == true) {
                structuredEvent.copy(oldName = parsed.oldName, oldNameKnown = true)
            } else {
                structuredEvent
            }
        } ?: parse(plaintext)

    /** Resolve raw kind-1210 content without authenticated state provenance. */
    fun resolve(plaintext: String): GroupSystemEvent? = parse(plaintext)

    /**
     * The hex pubkey to attribute the change to: the structured projection's
     * `actor` when named, otherwise the event signer — a row that omits the
     * actor but was authored by the committing member still names the actor
     * via the envelope. JSON-fallback events always take the signer branch
     * ([parse] never trusts a payload-claimed actor). Null (passive voice)
     * only when neither is present, e.g. a synthesized row for a convergence
     * reorg.
     */
    fun actorHex(
        event: GroupSystemEvent,
        senderHex: String,
    ): String? = event.actor ?: senderHex.takeIf { it.isNotBlank() }

    /**
     * The actor name to render for a membership event, given what could be resolved locally.
     *
     * Every one of these events but one can honestly fall back to "Someone" when the actor has no
     * locally known name. The removal of the reader cannot: [summary] already has a truthful
     * actorless form for it — "You were removed" — and substituting "Someone" first defeats that
     * branch while adding nothing the notification's own title has not already said. Returning null
     * lets the passive form do its job; every other event keeps the fallback it has always had.
     */
    fun actorNameOrSomeone(
        event: GroupSystemEvent,
        resolvedActorName: String?,
        subjectIsSelf: Boolean,
        someone: String,
    ): String? =
        resolvedActorName
            ?: someone.takeUnless { subjectIsSelf && event.systemType == TypeMemberRemoved }

    /** Sanitized old/new rename names when a real previous name is known. */
    fun renameDiffNames(event: GroupSystemEvent): GroupRenameDiffNames? =
        if (event.fromAuthenticatedStateProjection && event.systemType == TypeGroupRenamed) {
            ProfileSanitizer.displayName(event.name)?.let { name -> renameDiffNames(event, name) }
        } else {
            null
        }

    private fun renameDiffNames(
        event: GroupSystemEvent,
        newName: String,
    ): GroupRenameDiffNames? =
        ProfileSanitizer
            .displayName(event.oldName)
            ?.takeIf { it != newName }
            ?.let { oldName -> GroupRenameDiffNames(oldName = oldName, newName = newName) }

    /** Names the actor only when the authenticated projection provides one. */
    private fun avatarSummary(
        copy: GroupSystemCopy,
        actorName: String?,
        actorIsSelf: Boolean,
    ): String =
        when {
            actorIsSelf -> copy.youAvatarChanged
            actorName != null -> String.format(copy.avatarChangedFormat, actorName)
            else -> copy.avatarChangedPassive
        }

    /**
     * One-line summary rendered from `system_type` + `data` per the spec —
     * the embedded `text` is a last-resort fallback only, since synthesized
     * rows often carry it empty and names should re-resolve as profiles load.
     * [actorName]/[subjectName] are the caller's resolved display names;
     * [actorIsSelf]/[subjectIsSelf] select the dedicated "You" forms when the
     * active account is the one acting or acted upon.
     */
    fun summary(
        event: GroupSystemEvent,
        actorName: String?,
        subjectName: String?,
        actorIsSelf: Boolean = false,
        subjectIsSelf: Boolean = false,
        // Localized label for the new retention window (e.g. "7 days"), supplied
        // by the caller that has the duration formatter. Only used by the
        // disappearing-timer row's "set to …" forms.
        retentionLabel: String? = null,
        copy: GroupSystemCopy = GroupSystemCopy.Default,
    ): String {
        // A kind-1210 application message can be authored by any group member.
        // Only the engine projection proves that its claimed state change was
        // actually synthesized from authenticated MLS group state.
        if (!event.fromAuthenticatedStateProjection) return copy.fallback

        val subject = subjectName ?: copy.someone
        return when (event.systemType) {
            TypeMemberAdded ->
                when {
                    actorIsSelf -> String.format(copy.youMemberAddedFormat, subject)
                    subjectIsSelf && actorName != null -> String.format(copy.memberAddedYouFormat, actorName)
                    subjectIsSelf -> copy.memberAddedYouPassive
                    actorName != null -> String.format(copy.memberAddedFormat, actorName, subject)
                    else -> String.format(copy.memberAddedPassiveFormat, subject)
                }
            TypeMemberRemoved ->
                when {
                    actorIsSelf -> String.format(copy.youMemberRemovedFormat, subject)
                    subjectIsSelf && actorName != null -> String.format(copy.memberRemovedYouFormat, actorName)
                    subjectIsSelf -> copy.memberRemovedYouPassive
                    actorName != null -> String.format(copy.memberRemovedFormat, actorName, subject)
                    else -> String.format(copy.memberRemovedPassiveFormat, subject)
                }
            TypeMemberLeft ->
                when {
                    actorIsSelf || (actorName == null && subjectIsSelf) -> copy.youMemberLeft
                    else -> String.format(copy.memberLeftFormat, actorName ?: subject)
                }
            TypeAdminAdded ->
                when {
                    actorIsSelf -> String.format(copy.youAdminAddedFormat, subject)
                    subjectIsSelf && actorName != null -> String.format(copy.adminAddedYouFormat, actorName)
                    subjectIsSelf -> copy.adminAddedYouPassive
                    actorName != null -> String.format(copy.adminAddedFormat, actorName, subject)
                    else -> String.format(copy.adminAddedPassiveFormat, subject)
                }
            TypeAdminRemoved ->
                when {
                    actorIsSelf -> String.format(copy.youAdminRemovedFormat, subject)
                    subjectIsSelf && actorName != null -> String.format(copy.adminRemovedYouFormat, actorName)
                    subjectIsSelf -> copy.adminRemovedYouPassive
                    actorName != null -> String.format(copy.adminRemovedFormat, actorName, subject)
                    else -> String.format(copy.adminRemovedPassiveFormat, subject)
                }
            TypeGroupRenamed ->
                ProfileSanitizer.displayName(event.name)?.let { name ->
                    // Both names are peer-supplied; sanitize the old name the
                    // same way (strip bidi/zero-width, NFKC-fold, cap length)
                    // before comparing or rendering. Only show the "old → new"
                    // diff when a real previous name survives sanitization AND
                    // differs from the new one. A known blank previous name is a
                    // first-ever name set and gets dedicated "named the group"
                    // copy; an unknown previous name still falls back to the
                    // new-name-only form, never a fake "Unknown → New".
                    val diff = renameDiffNames(event, name)
                    val firstNameSet = event.oldNameKnown && ProfileSanitizer.displayName(event.oldName) == null
                    when {
                        diff != null && actorIsSelf -> String.format(copy.youRenamedDiffFormat, diff.oldName, diff.newName)
                        diff != null && actorName != null ->
                            String.format(copy.renamedDiffFormat, actorName, diff.oldName, diff.newName)
                        diff != null -> String.format(copy.renamedDiffPassiveFormat, diff.oldName, diff.newName)
                        firstNameSet && actorIsSelf -> String.format(copy.youNamedFormat, name)
                        firstNameSet && actorName != null -> String.format(copy.namedFormat, actorName, name)
                        firstNameSet -> String.format(copy.namedPassiveFormat, name)
                        actorIsSelf -> String.format(copy.youRenamedFormat, name)
                        actorName != null -> String.format(copy.renamedFormat, actorName, name)
                        else -> String.format(copy.renamedPassiveFormat, name)
                    }
                } ?: copy.fallback
            "group_reinitialized" -> copy.upgraded
            TypeGroupAvatarChanged -> avatarSummary(copy, actorName, actorIsSelf)
            TypeDisappearingTimerChanged -> {
                // Off only when the new window is explicitly 0; a null (absent or
                // malformed payload) must fall back, not render as "turned off".
                val turnedOff = event.newRetentionSeconds == 0uL
                when {
                    turnedOff && actorIsSelf -> copy.disappearingOffYou
                    turnedOff && actorName != null -> String.format(copy.disappearingOffFormat, actorName)
                    turnedOff -> copy.disappearingOffPassive
                    // Turned on / changed → "set to <duration>". retentionLabel is the
                    // localized new-window label from the caller; without it (name-free
                    // preview path) fall back rather than print raw seconds.
                    retentionLabel == null -> copy.fallback
                    actorIsSelf -> String.format(copy.disappearingSetYouFormat, retentionLabel)
                    actorName != null -> String.format(copy.disappearingSetFormat, actorName, retentionLabel)
                    else -> String.format(copy.disappearingSetPassiveFormat, retentionLabel)
                }
            }
            // Never render the embedded `text` for unknown (or malformed)
            // payloads: the system row visually presents content as a
            // state-derived fact, and `text` is peer-authored free text — an
            // unknown system_type carrying "X removed you" would read as a
            // spoofed authoritative event. Unknown types get the neutral
            // fallback until a known rendering exists for them.
            else -> copy.fallback
        }
    }

    /**
     * Case-insensitive self test for hex account ids — sender/actor casing
     * can drift between clients the same way reaction senders do.
     */
    fun isSelf(
        accountIdHex: String?,
        candidateHex: String?,
    ): Boolean = accountIdHex != null && candidateHex != null && candidateHex.equals(accountIdHex, ignoreCase = true)

    /**
     * Passive summary for chat-list previews and notifications. Without [names] it is name-free, as
     * notifications need. With [names], an authenticated membership or admin row names its affected
     * subject — never the actor, so "Alice removed Bob" previews as "Bob was removed" — and uses the
     * self form when that subject is the reader (#1581). Member-authored rows stay neutral either way.
     */
    fun previewText(
        plaintext: String,
        copy: GroupSystemCopy = GroupSystemCopy.Default,
        // MarmotKit 0.10.1 projects the chat-list preview's system event with its provenance; when
        // present it is preferred over parsing the row's plaintext, exactly as timeline rows do.
        structured: GroupSystemEventFfi? = null,
        names: GroupSystemPreviewNames? = null,
    ): String {
        val event = resolveAuthenticatedStateProjection(plaintext, structured) ?: return copy.fallback
        val subject = event.subject?.takeIf { names != null && it.isNotBlank() }
        return summary(
            event = event,
            actorName = null,
            subjectName =
                subject?.let {
                    preferredName(requireNotNull(names).subjectName(it), event.subjectDisplayName)
                },
            subjectIsSelf = isSelf(names?.selfAccountIdHex, subject),
            copy = copy,
        )
    }

    /** Name-free summary that preserves authenticated state projections. */
    fun previewText(
        record: TimelineMessageRecordFfi,
        copy: GroupSystemCopy = GroupSystemCopy.Default,
        structured: GroupSystemEventFfi? = record.groupSystem,
    ): String {
        val event = resolve(record, structured) ?: return copy.fallback
        return summary(event, actorName = null, subjectName = null, copy = copy)
    }
}
