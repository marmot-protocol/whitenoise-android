"""Verify exact-source full CI qualification without live GitHub calls."""

import subprocess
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
        with patch.object(ci, 'collection', side_effect=[[run], [passed]]) as api:
            self.assertEqual(ci.require_green('develop', SHA), 8)
        self.assertEqual(api.call_args.args[0], 'actions/runs/8/attempts/2/jobs?per_page=100')
        for jobs in ([], [{**passed, 'conclusion': 'skipped'}], [passed, passed]):
            with self.subTest(jobs=jobs), patch.object(ci, 'collection', side_effect=[
                    [run], jobs,
            ]), self.assertRaisesRegex(ValueError, 'no passing required aggregate'):
                ci.require_green('develop', SHA)

    def test_newer_red_result_blocks_earlier_green_result_for_same_commit(self):
        """A red develop commit cannot retain its staging eligibility through an older green run."""
        latest = full_run(id=9, conclusion='failure', updated_at='2026-12-10T09:20:00Z')
        with patch.object(ci, 'collection', return_value=[full_run(), latest]) as api:
            with self.assertRaisesRegex(ValueError, 'run 9 is failure'):
                ci.require_green('develop', SHA)
        self.assertEqual(api.call_count, 1)

    def test_unrelated_and_pr_runs_are_not_release_evidence(self):
        """Exclude PR checks, the wrong repository and current-base mismatches."""
        for overrides in ({'event': 'pull_request'}, {'head_sha': 'b' * 40}, {'head_branch': 'master'},
                          {'head_repository': {'full_name': 'other/repo'}}, {'path': '.github/workflows/other.yml'}):
            with self.subTest(overrides=overrides), patch.object(ci, 'collection', return_value=[full_run(**overrides)]):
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
        cancelled = full_run(id=9, run_attempt=1, head_branch='master', conclusion='cancelled',
                             updated_at='2026-12-10T09:20:00Z')
        passed = {'name': ci.REQUIRED_JOB, 'status': 'completed', 'conclusion': 'success'}
        cancelled_jobs = [{'name': 'Unit tests and screenshots (Play, shard 0)', 'conclusion': 'cancelled'},
                          {**passed, 'conclusion': 'failure'}]
        with patch.object(ci, 'collection', side_effect=[
            [cancelled, group], cancelled_jobs, [passed],
        ]):
            self.assertEqual(ci.require_green('master', SHA), group['id'])

    def test_real_failure_before_queue_cancellation_blocks_older_green(self):
        """The merge queue's fail-fast cancellation cannot conceal a failed job."""
        group = full_run(event='merge_group', head_branch='gh-readonly-queue/master/pr-1-fixture')
        cancelled = {**group, 'id': 9, 'conclusion': 'cancelled', 'updated_at': '2026-12-10T09:20:00Z'}
        jobs = [{'name': 'Unit tests', 'conclusion': 'failure'}, {'name': 'Android lint', 'conclusion': 'cancelled'}]
        with patch.object(ci, 'collection', side_effect=[[cancelled, group], jobs]) as api:
            with self.assertRaisesRegex(ValueError, 'run 9 attempt 2 failed before cancellation'):
                ci.require_green('master', SHA)
        self.assertEqual(api.call_count, 2)

    def test_unrelated_cancellation_does_not_excuse_failed_aggregate(self):
        """A cancelled queue observer is outside the required aggregate's dependencies."""
        jobs = [{'name': 'Merge-group fail-fast', 'conclusion': 'cancelled'},
                {'name': ci.REQUIRED_JOB, 'conclusion': 'failure'}]
        self.assertTrue(ci.failed_before_cancellation(jobs))

    def test_neutral_dependency_cannot_be_excused_by_another_cancelled_dependency(self):
        """The aggregate can fail for a substantive reason even when a dependency was cancelled."""
        jobs = [{'name': 'Android lint (Play)', 'conclusion': 'cancelled'},
                {'name': 'Build contracts (tooling)', 'conclusion': 'neutral'},
                {'name': ci.REQUIRED_JOB, 'conclusion': 'failure'}]
        self.assertTrue(ci.failed_before_cancellation(jobs))

    def test_reused_master_push_does_not_supersede_newer_full_failure(self):
        """A green push without executed unit suites cannot refresh its older queue proof."""
        queue = full_run(event='merge_group', head_branch='gh-readonly-queue/master/pr-1-fixture')
        red = full_run(id=9, event='workflow_dispatch', head_branch='master', conclusion='failure',
                       updated_at='2026-12-10T09:10:00Z')
        reused = full_run(id=10, run_attempt=1, head_branch='master', updated_at='2026-12-10T09:20:00Z')
        passed = {'name': ci.REQUIRED_JOB, 'status': 'completed', 'conclusion': 'success'}
        reused_jobs = [passed, {'name': 'Unit tests and screenshots (Play, shard 0)', 'conclusion': 'skipped'}]
        with patch.object(ci, 'collection', side_effect=[[queue, red, reused], reused_jobs, [passed]]):
            with self.assertRaisesRegex(ValueError, 'run 9 is failure'):
                ci.require_green('master', SHA)
        with patch.object(ci, 'collection', side_effect=[[queue, reused], reused_jobs, [passed]]):
            self.assertEqual(ci.require_green('master', SHA), queue['id'])

    def test_master_push_with_executed_tests_can_supersede_an_older_failure(self):
        """A master push that ran both full unit suites provides fresh evidence."""
        red = full_run(id=9, event='workflow_dispatch', head_branch='master', conclusion='failure',
                       updated_at='2026-12-10T09:10:00Z')
        push = full_run(id=10, run_attempt=1, head_branch='master', updated_at='2026-12-10T09:20:00Z')
        passed = {'name': ci.REQUIRED_JOB, 'status': 'completed', 'conclusion': 'success'}
        jobs = [passed, *({**passed, 'name': f'Unit tests and screenshots ({flavor}, shard {shard})'}
                          for flavor in ('Play', 'Zapstore') for shard in range(4))]
        with patch.object(ci, 'collection', side_effect=[[red, push], jobs]):
            self.assertEqual(ci.require_green('master', SHA), push['id'])

    def test_reused_master_retry_does_not_erase_its_prior_full_failure(self):
        """A successful reuse retry leaves the earlier independent failure decisive."""
        queue = full_run(event='merge_group', head_branch='gh-readonly-queue/master/pr-1-fixture')
        failed = full_run(id=9, run_attempt=1, head_branch='master', conclusion='failure',
                          updated_at='2026-12-10T09:10:00Z')
        reused = {**failed, 'run_attempt': 2, 'conclusion': 'success', 'updated_at': '2026-12-10T09:20:00Z'}
        passed = {'name': ci.REQUIRED_JOB, 'conclusion': 'success', 'status': 'completed'}
        attempt1_failed_shard = [
            {**passed, 'name': name, 'conclusion': 'failure' if name.endswith('shard 0)') else 'success'}
            for name in sorted(ci.FULL_UNIT_SHARDS)
        ]
        with patch.object(ci, 'collection', side_effect=[[queue, reused], [passed], attempt1_failed_shard]), \
                patch.object(ci, 'api', return_value=failed) as api:
            with self.assertRaisesRegex(ValueError, r'run 9 is failure.*attempt 1'):
                ci.require_green('master', SHA)
            api.assert_called_once_with('actions/runs/9/attempts/1')

        # An explicit skip on the retry wins even when every shard passed in attempt 1.
        attempt2_skipped = [
            passed,
            *({'name': name, 'status': 'completed', 'conclusion': 'skipped'} for name in sorted(ci.FULL_UNIT_SHARDS)),
        ]
        with patch.object(ci, 'collection', side_effect=[[queue, reused], attempt2_skipped]), \
                patch.object(ci, 'api', return_value=failed) as api:
            with self.assertRaisesRegex(ValueError, r'run 9 is failure.*attempt 1'):
                ci.require_green('master', SHA)
            api.assert_called_once_with('actions/runs/9/attempts/1')

        # GitHub reports a single unexpanded skipped job when the matrix `if:` skips all shards.
        attempt1_all_passed_coverage_failed = [
            *({**passed, 'name': name} for name in sorted(ci.FULL_UNIT_SHARDS)),
            {'name': 'Screenshot ownership and coverage', 'status': 'completed', 'conclusion': 'failure'},
        ]
        attempt2_unexpanded_matrix_skip = [
            passed,
            {
                'name': 'Unit tests and screenshots (${{ matrix.flavor }}, shard ${{ matrix.shard }})',
                'status': 'completed',
                'conclusion': 'skipped',
            },
        ]
        with patch.object(
            ci,
            'collection',
            side_effect=[[queue, reused], attempt2_unexpanded_matrix_skip, attempt1_all_passed_coverage_failed],
        ) as col, patch.object(ci, 'api', return_value=failed) as api:
            with self.assertRaisesRegex(ValueError, r'run 9 is failure.*attempt 1'):
                ci.require_green('master', SHA)
            api.assert_called_once_with('actions/runs/9/attempts/1')
            self.assertEqual(col.call_count, 2)

    def test_partial_lint_only_retry_of_full_master_push_carries_passing_shards(self):
        """Re-running failed jobs carries earlier passing shards across attempts."""
        older_red = full_run(id=7, event='workflow_dispatch', head_branch='master', conclusion='failure',
                             updated_at='2026-12-10T09:05:00Z')
        retried = full_run(id=9, run_attempt=2, head_branch='master', conclusion='success',
                           updated_at='2026-12-10T09:20:00Z')
        passed = {'name': ci.REQUIRED_JOB, 'status': 'completed', 'conclusion': 'success'}
        attempt2_jobs = [
            {'name': 'Android lint (Play)', 'status': 'completed', 'conclusion': 'success'},
            passed,
        ]
        attempt1_jobs = [
            *({**passed, 'name': name} for name in sorted(ci.FULL_UNIT_SHARDS)),
            {'name': 'Android lint (Play)', 'status': 'completed', 'conclusion': 'failure'},
            {'name': ci.REQUIRED_JOB, 'status': 'completed', 'conclusion': 'failure'},
        ]
        with patch.object(ci, 'collection', side_effect=[[older_red, retried], attempt2_jobs, attempt1_jobs]) as api:
            self.assertEqual(ci.require_green('master', SHA), 9)
        self.assertEqual(
            [call.args[0] for call in api.call_args_list[1:]],
            ['actions/runs/9/attempts/2/jobs?per_page=100', 'actions/runs/9/attempts/1/jobs?per_page=100'],
        )

    def test_multi_attempt_partial_retry_uses_latest_result_per_job(self):
        """A later shard failure overrides an attempt-1 pass, while a subsequent retry restores it."""
        retried = full_run(id=9, run_attempt=3, head_branch='master', conclusion='success',
                           updated_at='2026-12-10T09:30:00Z')
        passed = {'name': ci.REQUIRED_JOB, 'status': 'completed', 'conclusion': 'success'}
        shards = sorted(ci.FULL_UNIT_SHARDS)
        attempt3_jobs = [{'name': 'Android lint (Play)', 'status': 'completed', 'conclusion': 'success'}, passed]
        attempt2_jobs = [{'name': shards[0], 'status': 'completed', 'conclusion': 'success'},
                         {'name': 'Android lint (Play)', 'status': 'completed', 'conclusion': 'failure'}]
        attempt1_jobs = [
            {'name': shards[0], 'status': 'completed', 'conclusion': 'failure'},
            *({**passed, 'name': name} for name in shards[1:]),
        ]
        with patch.object(ci, 'collection', side_effect=[[retried], attempt3_jobs, attempt2_jobs, attempt1_jobs]):
            self.assertEqual(ci.require_green('master', SHA), 9)

    def test_pending_or_cancelled_retry_cannot_restore_old_green(self):
        """Read the previous decisive attempt when a rerun hides the run's red result."""
        green = full_run(run_attempt=1)
        red = full_run(id=9, event='workflow_dispatch', run_attempt=1, conclusion='failure',
                       updated_at='2026-12-10T09:20:00Z')
        cases = [
            (dict(status='in_progress', conclusion=None), []),
            (dict(status='completed', conclusion='cancelled'),
             [[{'name': 'Android lint (Play)', 'conclusion': 'cancelled'}]]),
        ]
        for outcome, jobs in cases:
            rerunning = {**red, **outcome, 'run_attempt': 2, 'updated_at': '2026-12-10T09:25:00Z'}
            with self.subTest(outcome=outcome), patch.object(ci, 'collection', side_effect=[[green, rerunning], *jobs]), \
                    patch.object(ci, 'api', return_value=red) as api:
                with self.assertRaisesRegex(ValueError, r'run 9 is failure.*attempt 1'):
                    ci.require_green('develop', SHA)
                api.assert_called_once_with('actions/runs/9/attempts/1')

    def test_fresh_green_outweighs_previous_failed_attempt_of_running_rerun(self):
        """Order evidence by the decisive attempt's timestamp, not when its retry started."""
        failed = full_run(id=9, run_attempt=1, conclusion='failure', updated_at='2026-12-10T09:20:00Z')
        running = {**failed, 'run_attempt': 2, 'conclusion': None, 'status': 'queued',
                   'updated_at': '2026-12-10T09:40:00Z'}
        green = full_run(id=10, run_attempt=1, updated_at='2026-12-10T09:30:00Z')
        passed = {'name': ci.REQUIRED_JOB, 'status': 'completed', 'conclusion': 'success'}
        with patch.object(ci, 'collection', side_effect=[[running, green], [passed]]), \
                patch.object(ci, 'api', return_value=failed):
            self.assertEqual(ci.require_green('develop', SHA), green['id'])

    def test_collections_use_raw_pagination_and_include_every_page(self):
        with patch.object(ci.subprocess, 'check_output', return_value=b'[{"jobs":[1]},{"jobs":[2]}]') as gh:
            self.assertEqual(ci.collection('actions/runs/8/jobs', 'jobs'), [1, 2])
        self.assertEqual(gh.call_args.args[0],
                         ['gh', 'api', '--paginate', '--slurp', f'repos/{ci.REPOSITORY}/actions/runs/8/jobs'])

    def test_transient_api_error_remains_pending_and_auth_failure_stops(self):
        for detail, error in ((b'gh: bad gateway (HTTP 502)', ci.PendingAndroidCi),
                              (b'gh: forbidden (HTTP 403)', ValueError)):
            failure = subprocess.CalledProcessError(1, ['gh'], stderr=detail)
            with self.subTest(detail=detail), patch.object(ci.subprocess, 'check_output', side_effect=failure):
                with self.assertRaises(error) as caught:
                    ci.api('actions/runs/8')
                self.assertIs(type(caught.exception), error)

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
