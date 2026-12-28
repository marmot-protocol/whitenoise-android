"""Keep group-invite blob traffic out of the attachment ledger every scenario checks.

Since mdk#4686 an invite whose group tree exceeds 64 KiB uploads that tree to the blob server, and the invitee
downloads it before it can join. The probes bracket each group creation and join with two control requests, so the
host knows exactly where setup traffic sits in the ledger. A request counts as setup only by position and identity:
an upload that starts inside a window, and a GET or HEAD inside the same window for the blob that upload stored.
Anything else, including a second upload or download of an attachment, stays in the ledger and keeps failing the
exact-count checks.
"""

START = "invite_setup_start"
END = "invite_setup_end"
REQUEST_KINDS = ("upload", "get", "head")


def _partition(events):
    """Split [events] into (attachment events, setup events), deciding each event from earlier events only.

    Every decision depends on what precedes the event, so filtering a longer snapshot never changes the filtered
    prefix: runners that remember a ledger length and slice later stay aligned.
    """
    attachment, setup = [], []
    window_open = False
    window_uploads = set()
    excluded = set()
    window_tokens = set()
    for event in events:
        kind = event["kind"]
        request = event["request"]
        if request is None and kind in (START, END):
            window_open = kind == START
            window_uploads.clear()
            window_tokens.clear()
            setup.append(event)
            continue
        if request is not None and request in excluded:
            if kind == "upload_complete" and request in window_uploads:
                # A deduplicated upload completes under the existing blob's token, which is what the invitee fetches.
                window_tokens.add(event["fixture"])
            setup.append(event)
            continue
        if request is None and window_open and (
            kind == "upload" or (kind in ("get", "head") and event["fixture"] in window_tokens)
        ):
            excluded.add(event["seq"])
            if kind == "upload":
                window_uploads.add(event["seq"])
            setup.append(event)
            continue
        attachment.append(event)
    return attachment, setup


def attachment_events(events):
    """Return [events] without invite setup windows, their markers, or any event of a request they excluded."""
    return _partition(events)[0]


def invite_setup_events(events):
    """Return only the window markers and the invite-blob requests [attachment_events] left out, for evidence."""
    return _partition(events)[1]


def invite_setup_requests(events):
    """Count the invite-blob requests left out of [events], for the redacted report."""
    return sum(e["request"] is None and e["kind"] in REQUEST_KINDS for e in invite_setup_events(events))
