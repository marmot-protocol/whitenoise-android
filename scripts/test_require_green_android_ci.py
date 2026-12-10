"""Verify exact-source full CI qualification without live GitHub calls."""

import unittest
from unittest.mock import patch

from scripts import require_green_android_ci as ci


SHA = 'a' * 40


def full_run(**overrides):
    """Build a completed full develop run with authentic scope fields."""
    return {
        'id': 8, 'run_attempt': 2, 'event': 'push', 'head_branch': 'develop',
        'head_sha': SHA, 'path': ci.WORKFLOW, 'updated_at': '2026-12-10T09:01:00Z',
        'status': 'completed', 'conclusion': 'success',
        'repository': {'full_name': ci.REPOSITORY}, 'head_repository': {'full_name': ci.REPOSITORY},
    } | overrides


class GreenAndroidCiTest(unittest.TestCase):
    """A release cannot rely on stale, partial, or unrelated evidence."""

    def test_exact_source_requires_the_successful_aggregate_from_latest_attempt(self):
        """Use the selected run attempt and require the ready aggregate."""
        run = full_run()
        passed = {'name': ci.REQUIRED_JOB, 'status': 'completed', 'conclusion': 'success'}
        with patch.object(ci, 'api', side_effect=[{'workflow_runs': [run]}, {'jobs': [passed]}]) as api:
            self.assertEqual(ci.require_green('develop', SHA), 8)
        self.assertEqual(api.call_args.args[0], 'actions/runs/8/attempts/2/jobs?per_page=100')
        for jobs in ([], [{**passed, 'conclusion': 'skipped'}], [passed, passed]):
            with self.subTest(jobs=jobs), patch.object(ci, 'api', side_effect=[
                    {'workflow_runs': [run]}, {'jobs': jobs},
            ]), self.assertRaisesRegex(ValueError, 'no passing required aggregate'):
                ci.require_green('develop', SHA)

    def test_newer_red_result_blocks_earlier_green_result_for_same_commit(self):
        """A red develop commit cannot retain its staging eligibility through an older green run."""
        latest = full_run(id=9, conclusion='failure', updated_at='2026-12-10T09:20:00Z')
        with patch.object(ci, 'api', return_value={'workflow_runs': [full_run(), latest]}) as api:
            with self.assertRaisesRegex(ValueError, 'run 9 is failure'):
                ci.require_green('develop', SHA)
        self.assertEqual(api.call_count, 1)

    def test_unrelated_and_pr_runs_are_not_release_evidence(self):
        """Exclude PR checks, the wrong repository and current-base mismatches."""
        for overrides in ({'event': 'pull_request'}, {'head_sha': 'b' * 40}, {'head_branch': 'master'},
                          {'head_repository': {'full_name': 'other/repo'}}, {'path': '.github/workflows/other.yml'}):
            with self.subTest(overrides=overrides), patch.object(
                    ci, 'api', return_value={'workflow_runs': [full_run(**overrides)]}):
                with self.assertRaisesRegex(ValueError, 'No completed full Android CI'):
                    ci.require_green('develop', SHA)

    def test_exact_master_merge_group_can_qualify_release(self):
        """A matching full master integration run qualifies before the redundant push run."""
        group = full_run(event='merge_group', head_branch='gh-readonly-queue/master/pr-1-fixture')
        self.assertTrue(ci.full_run_for_source(group, 'master', SHA))
        self.assertFalse(ci.full_run_for_source(group, 'develop', SHA))

    def test_cancelled_master_push_preserves_green_queue_evidence(self):
        """A newer cancellation cannot hide the passing result for the same source."""
        group = full_run(event='merge_group', head_branch='gh-readonly-queue/master/pr-1-fixture')
        cancelled = full_run(id=9, head_branch='master', conclusion='cancelled', updated_at='2026-12-10T09:20:00Z')
        passed = {'name': ci.REQUIRED_JOB, 'status': 'completed', 'conclusion': 'success'}
        cancelled_jobs = [{'name': 'Unit tests', 'conclusion': 'cancelled'}, {**passed, 'conclusion': 'failure'}]
        with patch.object(ci, 'api', side_effect=[
            {'workflow_runs': [cancelled, group]}, {'jobs': cancelled_jobs}, {'jobs': [passed]},
        ]):
            self.assertEqual(ci.require_green('master', SHA), group['id'])

    def test_real_failure_before_queue_cancellation_blocks_older_green(self):
        """The merge queue's fail-fast cancellation cannot conceal a failed job."""
        group = full_run(event='merge_group', head_branch='gh-readonly-queue/master/pr-1-fixture')
        cancelled = {**group, 'id': 9, 'conclusion': 'cancelled', 'updated_at': '2026-12-10T09:20:00Z'}
        jobs = [{'name': 'Unit tests', 'conclusion': 'failure'}, {'name': 'Android lint', 'conclusion': 'cancelled'}]
        with patch.object(ci, 'api', side_effect=[{'workflow_runs': [cancelled, group]}, {'jobs': jobs}]) as api:
            with self.assertRaisesRegex(ValueError, 'run 9 failed before cancellation'):
                ci.require_green('master', SHA)
        self.assertEqual(api.call_count, 2)

    def test_wait_retries_absent_evidence_and_never_retries_red(self):
        """An early production run can wait for CI while a failing result stops it."""
        pending = ci.PendingAndroidCi('pending')
        red = ValueError('failure')
        for outcome in (8, red):
            with self.subTest(outcome=outcome), patch.object(ci, 'require_green', side_effect=[pending, outcome]) as check, \
                    patch.object(ci.time, 'monotonic', side_effect=[0, 1]), patch.object(ci.time, 'sleep') as sleep:
                if isinstance(outcome, Exception):
                    with self.assertRaisesRegex(ValueError, 'failure'):
                        ci.wait_for_green('master', SHA, 60)
                else:
                    self.assertEqual(ci.wait_for_green('master', SHA, 60), outcome)
                self.assertEqual(check.call_count, 2)
                sleep.assert_called_once_with(30)

    def test_pending_result_stops_at_deadline(self):
        with patch.object(ci, 'require_green', side_effect=ci.PendingAndroidCi('pending')) as check, \
                patch.object(ci.time, 'monotonic', side_effect=[0, 10]), patch.object(ci.time, 'sleep') as sleep:
            with self.assertRaises(ci.PendingAndroidCi):
                ci.wait_for_green('master', SHA, 10)
            check.assert_called_once_with('master', SHA)
            sleep.assert_not_called()
