package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ConversationWindowSnapshotFfi
import dev.ipf.marmotkit.TimelinePageFfi

/** The compatibility timeline page inside a window replacement. */
internal fun ConversationWindowSnapshotFfi.toTimelinePage(): TimelinePageFfi =
    TimelinePageFfi(
        messages = messages.map { it.timeline },
        hasMoreBefore = hasMoreBefore,
        hasMoreAfter = hasMoreAfter,
    )

/** The sidecar of a window replacement, keyed for the controller's per-message lookups. */
internal fun ConversationWindowSnapshotFfi.toFrame(): ConversationWindowFrame =
    ConversationWindowFrame(
        revision = revision,
        header = header,
        identities = identities.associateBy { it.accountIdHex },
        readState = readState,
        draft = draft,
        anchor = anchor,
        references = messages.associate { it.timeline.messageIdHex to it.references },
    )
