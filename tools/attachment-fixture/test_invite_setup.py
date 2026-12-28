"""Invite tree blobs stay out of the attachment ledger, while every attachment request still counts exactly."""

from contextlib import closing
import http.client
import json
import tempfile
import threading
import unittest
from unittest.mock import patch

import device_runner
from fixture_server import FixtureServer, Ledger
from invite_setup import END, START, attachment_events, invite_setup_events, invite_setup_requests


def invite_setup(ledger, token="upload-invite"):
    """Record one bracketed group setup whose invitee downloads the uploaded tree blob."""
    ledger.event(None, "control", START)
    upload = ledger.event(None, token, "upload", 20512)
    ledger.event(upload, token, "upload_bytes", 20512)
    ledger.event(upload, token, "upload_complete")
    get = ledger.event(None, token, "get")
    ledger.event(get, token, "body_bytes", 20512)
    ledger.event(get, token, "complete")
    ledger.event(None, "control", END)


def attachment_upload(ledger, token):
    """Record one completed attachment upload under [token]."""
    upload = ledger.event(None, token, "upload", 1040)
    ledger.event(upload, token, "upload_bytes", 1040)
    ledger.event(upload, token, "upload_complete")


def attachment_get(ledger, token):
    """Record one completed attachment download of [token]."""
    get = ledger.event(None, token, "get")
    ledger.event(get, token, "body_bytes", 1040)
    ledger.event(get, token, "complete")


class InviteSetupLedgerTest(unittest.TestCase):
    """Exercise the shared filter through the real durable ledger and the main runner's wait."""

    def test_invite_blob_plus_one_attachment_finalizes_the_main_scenario(self):
        """An invite upload and download plus one attachment upload and download is exactly one of each."""
        with tempfile.TemporaryDirectory() as root, closing(Ledger(root)) as ledger:
            invite_setup(ledger)
            attachment_upload(ledger, "upload-attachment")
            attachment_get(ledger, "upload-attachment")
            events, finalized = device_runner.wait_for_ledger_completion(ledger, 0, timeout=0)
            self.assertTrue(finalized)
            self.assertEqual({"upload-attachment"}, {e["fixture"] for e in events})
            self.assertEqual(1, sum(e["kind"] == "upload" for e in events))
            self.assertEqual(1, sum(e["kind"] == "get" for e in events))
            self.assertEqual(2, invite_setup_requests(ledger.full_snapshot()))
            full = ledger.full_snapshot()
            self.assertEqual(len(full), len(events) + len(invite_setup_events(full)))

    def test_two_attachment_uploads_still_fail_after_an_invite(self):
        """A duplicate attachment upload outside the setup window is never mistaken for invite traffic."""
        with tempfile.TemporaryDirectory() as root, closing(Ledger(root)) as ledger:
            invite_setup(ledger)
            attachment_upload(ledger, "upload-attachment")
            attachment_upload(ledger, "upload-duplicate")
            attachment_get(ledger, "upload-attachment")
            clock = iter((0, 0, 5))
            with patch.object(device_runner.time, "monotonic", side_effect=lambda: next(clock)), \
                    patch.object(device_runner.time, "sleep"):
                events, finalized = device_runner.wait_for_ledger_completion(ledger, 0, timeout=5)
            self.assertFalse(finalized)
            self.assertEqual(2, sum(e["kind"] == "upload" for e in events))

    def test_window_keeps_downloads_of_blobs_it_did_not_upload(self):
        """Inside a window only the blob uploaded there is setup; an attachment download there still counts."""
        with tempfile.TemporaryDirectory() as root, closing(Ledger(root)) as ledger:
            attachment_upload(ledger, "upload-attachment")
            ledger.event(None, "control", START)
            attachment_get(ledger, "upload-attachment")
            ledger.event(None, "control", END)
            events = ledger.snapshot()
            self.assertEqual(1, sum(e["kind"] == "get" for e in events))
            self.assertEqual(0, invite_setup_requests(ledger.full_snapshot()))

    def test_reopened_root_reports_only_the_current_runs_setup(self):
        """A reused run root keeps an earlier run's invite, but the report counts only this run's setup."""
        with tempfile.TemporaryDirectory() as root:
            with closing(Ledger(root)) as earlier:
                invite_setup(earlier, "upload-earlier-invite")
            with closing(Ledger(root)) as ledger:
                start = len(ledger.full_snapshot())
                invite_setup(ledger, "upload-current-invite")
                attachment_upload(ledger, "upload-attachment")
                evidence = device_runner.invite_setup_evidence(ledger, start)
                self.assertEqual(2, evidence["invite_setup_requests"])
                self.assertEqual({"control", "upload-current-invite"},
                                 {e["fixture"] for e in evidence["invite_setup_ledger"]})
                self.assertEqual(4, invite_setup_requests(ledger.full_snapshot()))

    def test_filter_never_changes_an_earlier_prefix(self):
        """Runners slice by a remembered length, so a longer ledger must extend, not rewrite, the filtered prefix."""
        with tempfile.TemporaryDirectory() as root, closing(Ledger(root)) as ledger:
            attachment_get(ledger, "missing")
            invite_setup(ledger)
            invite_setup(ledger, "upload-second-invite")
            attachment_upload(ledger, "upload-attachment")
            attachment_get(ledger, "upload-attachment")
            full = ledger.full_snapshot()
            filtered = attachment_events(full)
            for end in range(len(full) + 1):
                prefix = attachment_events(full[:end])
                self.assertEqual(filtered[:len(prefix)], prefix)

    def test_server_brackets_real_invite_requests_out_of_the_exported_ledger(self):
        """The control endpoints mark the window, and /__ledger exports only the attachment requests."""
        with tempfile.TemporaryDirectory() as root:
            server = FixtureServer(root)
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                def request(method, path, body=None):
                    """Send one request on a new connection and return its status and body."""
                    client = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=5)
                    try:
                        client.request(method, path, body=body)
                        response = client.getresponse()
                        return response.status, response.read()
                    finally:
                        client.close()

                self.assertEqual(200, request("POST", "/__invite-setup-start")[0])
                invite = json.loads(request("PUT", "/upload", b"i" * 2048)[1])["sha256"]
                self.assertEqual(200, request("GET", "/" + invite)[0])
                self.assertEqual(200, request("POST", "/__invite-setup-end")[0])
                attachment = json.loads(request("PUT", "/upload", b"a" * 1024)[1])["sha256"]
                self.assertEqual(200, request("GET", "/" + attachment)[0])
                exported = json.loads(request("GET", "/__ledger")[1])
                self.assertEqual(1, sum(e["kind"] == "upload" for e in exported))
                self.assertEqual(1, sum(e["kind"] == "get" for e in exported))
                self.assertEqual(1024, sum(e["value"] for e in exported if e["kind"] == "upload_bytes"))
                self.assertEqual(2, invite_setup_requests(server.ledger.full_snapshot()))
            finally:
                server.shutdown()
                server.server_close()
                thread.join(5)


if __name__ == "__main__":
    unittest.main()
