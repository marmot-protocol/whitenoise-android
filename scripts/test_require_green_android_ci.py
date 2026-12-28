"""Verify exact-source full CI qualification without live GitHub calls."""

import itertools
import os
from pathlib import Path
import subprocess
import tempfile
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

    def setUp(self):
        """Provide the current six-shard workflow count for synthetic-SHA tests."""
        shard_patch = patch.object(ci, 'workflow_unit_shard_count', return_value=ci.UNIT_SHARD_COUNT)
        shard_patch.start()
        self.addCleanup(shard_patch.stop)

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
        jobs = [passed, *({**passed, 'name': name} for name in sorted(ci.FULL_UNIT_SHARDS))]
        with patch.object(ci, 'collection', side_effect=[[red, push], jobs]):
            self.assertEqual(ci.require_green('master', SHA), push['id'])

    def test_six_shard_qualification_rejects_partial_four_shard_push_while_historical_mode_accepts_only_four_shards(self):
        """Default 6-shard qualification requires all 12 shards; 4-shard mode accepts only genuine historical 4-shard runs."""
        red = full_run(id=9, event='workflow_dispatch', head_branch='master', conclusion='failure',
                       updated_at='2026-12-10T09:10:00Z')
        push = full_run(id=10, run_attempt=1, head_branch='master', updated_at='2026-12-10T09:20:00Z')
        passed = {'name': ci.REQUIRED_JOB, 'status': 'completed', 'conclusion': 'success'}
        four_shard_jobs = [passed, *({**passed, 'name': name} for name in sorted(ci.unit_shards_for_count(4)))]
        with patch.object(ci, 'collection', side_effect=[[red, push], four_shard_jobs]):
            with self.assertRaisesRegex(ValueError, 'run 9 is failure'):
                ci.require_green('master', SHA)
        with patch.object(ci, 'collection', side_effect=[[red, push], four_shard_jobs]):
            self.assertEqual(ci.require_green('master', SHA, unit_shard_count=4), push['id'])
        # Even in historical 4-shard mode, a 6-shard run with shard 4/5 present (e.g., skipped or failed) is rejected.
        partial_six_shard_jobs = [
            *four_shard_jobs,
            {'name': 'Unit tests and screenshots (Zapstore, shard 4)', 'status': 'completed', 'conclusion': 'skipped'},
        ]
        with patch.object(ci, 'collection', side_effect=[[red, push], partial_six_shard_jobs]):
            with self.assertRaisesRegex(ValueError, 'run 9 is failure'):
                ci.require_green('master', SHA, unit_shard_count=4)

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
        """A 5xx reply is a temporary, retryable error; an authorization failure stops the check."""
        for detail, error in ((b'gh: bad gateway (HTTP 502)', ci.TransientApiError),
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

    def test_exact_mode_never_waits_on_red_even_with_an_active_rerun(self):
        """Release and dispatch qualification keep failing at once on a red result."""
        red = full_run(run_attempt=1, conclusion='failure')
        rerun = {**red, 'run_attempt': 2, 'status': 'queued', 'conclusion': None}
        with patch.object(ci, 'collection', return_value=[rerun]) as runs, \
                patch.object(ci, 'api', return_value=red), patch.object(ci.time, 'sleep') as sleep:
            with self.assertRaisesRegex(ci.RedAndroidCi, r'run 8 is failure.*attempt 1'):
                ci.wait_for_green('develop', SHA, 3600)
        runs.assert_called_once()
        sleep.assert_not_called()

    def test_pending_result_stops_at_deadline(self):
        with patch.object(ci, 'require_green', side_effect=ci.PendingAndroidCi('pending')) as check, \
                patch.object(ci.time, 'monotonic', side_effect=[0, 10]), patch.object(ci.time, 'sleep') as sleep:
            with self.assertRaises(ci.PendingAndroidCi):
                ci.wait_for_green('master', SHA, 10)
            check.assert_called_once_with('master', SHA, require_idle=False)
            sleep.assert_not_called()


OLDER, OLDEST = 'b' * 40, 'c' * 40
GREEN, RED = 8, ci.RedAndroidCi('Full Android CI run 9 is failure')


class ScheduledFallbackTest(unittest.TestCase):
    """A scheduled staging build may use the newest green develop commit, never a red or foreign one."""

    def select(self, outcomes, *, history=(SHA, OLDER, OLDEST), wait=0):
        """Run the selection with per-commit CI outcomes and stubbed history.

        An outcome list is consumed one read at a time.
        """
        def check(branch, source, *, require_idle=False):
            """Return or raise the next stubbed CI outcome for the commit."""
            self.assertEqual(branch, 'develop')
            self.assertEqual(require_idle, source == SHA)
            outcome = outcomes[source]
            if isinstance(outcome, list):
                outcome = outcome.pop(0)
            if isinstance(outcome, Exception):
                raise outcome
            return outcome
        with patch.object(ci, 'require_green', side_effect=check) as gate, \
                patch.object(ci, 'first_parent_history', return_value=list(history)) as walk, \
                patch.object(ci.time, 'monotonic', side_effect=itertools.count()), \
                patch.object(ci.time, 'sleep') as sleep, patch('builtins.print'):
            try:
                return ci.select_green('develop', SHA, wait, 50)
            finally:
                self.gate, self.walk, self.sleep = gate, walk, sleep

    def test_green_head_is_built_without_reading_history(self):
        """A green head needs no ancestry walk."""
        self.assertEqual(self.select({SHA: GREEN}), (SHA, GREEN))
        self.walk.assert_not_called()

    def test_scheduled_selection_waits_for_new_ci_on_a_previously_green_head(self):
        """A new same-SHA dispatch can qualify the head or make staging fall back."""
        prior = full_run(run_attempt=1)
        active = full_run(id=9, run_attempt=1, event='workflow_dispatch', status='in_progress',
                          conclusion=None, updated_at='2026-12-10T09:30:00Z')
        ancestor = full_run(id=10, run_attempt=1, head_sha=OLDER)
        for conclusion, expected in (('success', (SHA, 9)), ('failure', (OLDER, 10))):
            head_runs = [prior, active]

            def read_collection(path, key):
                if key == 'jobs':
                    return [{'name': ci.REQUIRED_JOB, 'status': 'completed', 'conclusion': 'success'}]
                return [ancestor] if f'head_sha={OLDER}&' in path else head_runs

            def finish_run(_seconds):
                head_runs[1] = {**active, 'status': 'completed', 'conclusion': conclusion}

            with self.subTest(conclusion=conclusion), patch.object(ci, 'collection', side_effect=read_collection), \
                    patch.object(ci, 'first_parent_history', return_value=[SHA, OLDER]) as walk, \
                    patch.object(ci.time, 'monotonic', side_effect=itertools.count()), \
                    patch.object(ci.time, 'sleep', side_effect=finish_run) as sleep, patch('builtins.print'):
                self.assertEqual(ci.wait_for_green('develop', SHA, 0), prior['id'])
                sleep.assert_not_called()
                self.assertEqual(ci.select_green('develop', SHA, 3600, 50), expected)
                sleep.assert_called_once_with(30)
                self.assertEqual(walk.call_count, int(conclusion == 'failure'))

    def test_red_head_falls_back_to_newest_green_ancestor(self):
        """A red ancestor is skipped even when it once had a successful run."""
        outcome = self.select({SHA: RED, OLDER: RED, OLDEST: 11}, wait=3600)
        self.assertEqual(outcome, (OLDEST, 11))
        self.sleep.assert_not_called()
        self.walk.assert_called_once_with(SHA, 50)

    def test_cancelled_or_missing_head_ci_falls_back_without_waiting(self):
        """No active head run means nothing to wait for, even with an hour of budget."""
        pending = ci.PendingAndroidCi('No completed full Android CI result')
        self.assertEqual(self.select({SHA: pending, OLDER: 10}, wait=3600), (OLDER, 10))
        self.sleep.assert_not_called()

    def test_running_head_ci_is_awaited_before_falling_back(self):
        """A queued or running head run is awaited; one still running at the deadline falls back."""
        active = ci.ActiveAndroidCi('Full Android CI is still active')
        self.assertEqual(self.select({SHA: [active, GREEN], OLDER: 10}, wait=3600), (SHA, GREEN))
        self.sleep.assert_called_once_with(30)
        self.walk.assert_not_called()
        # A head whose run is still active when the budget ends falls back like a cancelled one.
        self.assertEqual(self.select({SHA: active, OLDER: 10}), (OLDER, 10))

    def test_scheduled_selection_waits_for_a_rerun_of_red_ci(self):
        """An active rerun gets a chance to qualify the scheduled head."""
        red = full_run(run_attempt=1, conclusion='failure')
        active = {**red, 'run_attempt': 2, 'status': 'queued', 'conclusion': None}
        green = {**active, 'status': 'completed', 'conclusion': 'success'}
        jobs = [{'name': ci.REQUIRED_JOB, 'status': 'completed', 'conclusion': 'success'}]
        with patch.object(ci, 'collection', side_effect=[[active], [green], jobs]), \
                patch.object(ci, 'api', return_value=red) as prior_attempt, \
                patch.object(ci.time, 'sleep') as sleep:
            self.assertEqual(ci.select_green('develop', SHA, 3600, 50), (SHA, GREEN))
        prior_attempt.assert_not_called()
        sleep.assert_called_once_with(30)

    def test_temporary_api_error_on_the_head_is_retried_not_a_fallback(self):
        """An API outage says nothing about the head's run, so a green head still wins."""
        outage = ci.TransientApiError('GitHub CI evidence temporarily unavailable: HTTP 502')
        self.assertEqual(self.select({SHA: [outage, GREEN], OLDER: 10}, wait=3600), (SHA, GREEN))
        self.sleep.assert_called_once_with(30)
        self.walk.assert_not_called()
        # An outage that outlasts the wait fails the run instead of building an older commit.
        with self.assertRaises(ci.TransientApiError):
            self.select({SHA: outage, OLDER: 10}, wait=0)
        self.walk.assert_not_called()

    def test_temporary_api_error_on_an_ancestor_is_retried_never_skipped(self):
        """A green ancestor hit by an outage is retried; a lasting outage fails rather than skipping it."""
        outage = ci.TransientApiError('GitHub CI evidence request timed out')
        self.assertEqual(self.select({SHA: RED, OLDER: [outage, 10], OLDEST: 11}), (OLDER, 10))
        self.sleep.assert_called_once_with(30)
        with self.assertRaises(ci.TransientApiError):
            self.select({SHA: RED, OLDER: outage, OLDEST: 11})
        self.assertEqual([call.args[1] for call in self.gate.call_args_list], [SHA, OLDER, OLDER, OLDER])
        self.assertEqual(self.sleep.call_count, 2)

    def test_temporary_api_error_after_active_head_read_is_retried(self):
        """An outage after active CI was observed still allows the scheduled build to retry."""
        active = ci.ActiveAndroidCi('Full Android CI is still active')
        outage = ci.TransientApiError('GitHub CI evidence temporarily unavailable: HTTP 502')
        self.assertEqual(self.select({SHA: [active, outage, GREEN], OLDER: 10}, wait=3600), (SHA, GREEN))
        self.assertEqual([call.args for call in self.sleep.call_args_list], [(30,), (30,)])
        self.walk.assert_not_called()

    def test_transient_api_error_after_active_head_respects_wait_budget(self):
        """An outage that consumes the remaining time fails without sleeping again or falling back."""
        active = ci.ActiveAndroidCi('Full Android CI is still active')
        outage = ci.TransientApiError('GitHub CI evidence request timed out')
        with patch.object(ci, 'require_green', side_effect=[active, outage]), \
                patch.object(ci, 'first_parent_history') as walk, \
                patch.object(ci.time, 'monotonic', side_effect=[0, 1, 60]), \
                patch.object(ci.time, 'sleep') as sleep:
            with self.assertRaises(ci.TransientApiError):
                ci.select_green('develop', SHA, 60, 50)
        sleep.assert_called_once_with(30)
        walk.assert_not_called()

    def test_every_ancestor_gets_the_exact_check_newest_first(self):
        """No run-list prefilter: an ancestor whose newest run attempt is not a success still gets the exact check."""
        self.assertEqual(self.select({SHA: RED, OLDER: ci.PendingAndroidCi('pending'), OLDEST: 12}), (OLDEST, 12))
        self.assertEqual([call.args[1] for call in self.gate.call_args_list], [SHA, OLDER, OLDEST])

    def test_no_green_commit_in_range_fails_with_the_checked_range(self):
        """The failure names the head and the oldest commit checked."""
        with self.assertRaisesRegex(
                ValueError, f'No full Android CI success for {SHA} or its 2 first-parent ancestors checked back to {OLDEST}'):
            self.select({SHA: RED, OLDER: RED, OLDEST: ci.PendingAndroidCi('pending')})

    def test_unexpected_errors_stop_instead_of_falling_back(self):
        """An API rejection is not a red result and must not quietly pick an older commit."""
        rejected = ValueError('GitHub rejected the CI evidence request: HTTP 403')
        with self.assertRaisesRegex(ValueError, 'HTTP 403'):
            self.select({SHA: rejected, OLDER: 10})
        self.walk.assert_not_called()

    def test_red_results_are_distinguishable_from_other_errors(self):
        """Only a decisive red result is a RedAndroidCi; invalid input is a plain ValueError."""
        run = full_run(conclusion='failure')
        with patch.object(ci, 'collection', return_value=[run]), self.assertRaises(ci.RedAndroidCi):
            ci.require_green('develop', SHA)
        with self.assertRaises(ValueError) as caught:
            ci.require_green('feature', SHA)
        self.assertNotIsInstance(caught.exception, ci.RedAndroidCi)

    def test_first_parent_history_must_start_at_the_head(self):
        """The walk reads head plus the limit, and rejects history that does not start at the head."""
        with patch.object(ci.subprocess, 'check_output', return_value=f'{SHA}\n{OLDER}\n') as git:
            self.assertEqual(ci.first_parent_history(SHA, 50), [SHA, OLDER])
        self.assertEqual(git.call_args.args[0], ['git', 'rev-list', '--first-parent', '--max-count=51', SHA])
        for output in ('', f'{OLDER}\n{SHA}\n', f'{SHA}\nnot-a-sha\n'):
            with self.subTest(output=output), patch.object(ci.subprocess, 'check_output', return_value=output):
                with self.assertRaisesRegex(ValueError, 'does not start at'):
                    ci.first_parent_history(SHA, 50)

    def test_scheduled_selection_does_not_wait_for_pr_ci(self):
        """An active pull_request run cannot block the exact develop head."""
        pr_run = full_run(id=9, event='pull_request', status='in_progress', conclusion=None)
        jobs = [{'name': ci.REQUIRED_JOB, 'status': 'completed', 'conclusion': 'success'}]
        with patch.object(ci, 'collection', side_effect=[[pr_run, full_run()], jobs]), \
                patch.object(ci.time, 'sleep') as sleep:
            self.assertEqual(ci.select_green('develop', SHA, 3600, 50), (SHA, GREEN))
        sleep.assert_not_called()


class MainOutputTest(unittest.TestCase):
    """The workflow reads the qualified commit from the step output."""

    def run_main(self, *args):
        """Run the CLI for the head with extra arguments; return the exit code and the output file."""
        with tempfile.NamedTemporaryFile('r', suffix='.out') as output, \
                patch.object(ci.sys, 'argv', ['require_green_android_ci.py', 'develop', SHA, *args, '--output', output.name]), \
                patch('builtins.print'):
            code = ci.main()
            return code, output.read()

    def test_dispatch_mode_qualifies_only_the_exact_head(self):
        """Without fallback ancestors the CLI checks only the head and writes nothing when it is red."""
        with patch.object(ci, 'wait_for_green', return_value=GREEN) as wait, patch.object(ci, 'select_green') as select:
            self.assertEqual(self.run_main('--wait-seconds', '3600', '--fallback-ancestors', '0'), (0, f'sha={SHA}\n'))
        wait.assert_called_once_with('develop', SHA, 3600)
        select.assert_not_called()
        with patch.object(ci, 'wait_for_green', side_effect=RED), patch.object(ci, 'select_green') as select:
            self.assertEqual(self.run_main(), (1, ''))
        select.assert_not_called()

    def test_scheduled_mode_reports_the_selected_ancestor(self):
        """With fallback ancestors the CLI writes the selected commit, and nothing when none qualifies."""
        with patch.object(ci, 'select_green', return_value=(OLDER, GREEN)) as select:
            self.assertEqual(self.run_main('--wait-seconds', '3600', '--fallback-ancestors', '50'), (0, f'sha={OLDER}\n'))
        select.assert_called_once_with('develop', SHA, 3600, 50)
        with patch.object(ci, 'select_green', side_effect=ValueError('No full Android CI success')):
            self.assertEqual(self.run_main('--fallback-ancestors', '50'), (1, ''))


class WorkflowShardCountDetectionTest(unittest.TestCase):
    """Unflagged master-push qualification reads the expected shard count from the source commit's workflow."""

    @staticmethod
    def _git(cwd, *args):
        """Run git inside the temporary fixture repository."""
        return subprocess.check_output(
            ['git', '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid',
             '-c', 'commit.gpgSign=false', '-c', 'tag.gpgSign=false', *args],
            cwd=cwd, text=True,
        ).strip()

    @staticmethod
    def _commit_workflow(root, content, message):
        """Commit one android-ci.yml fixture variant and return its SHA."""
        workflow = root / ci.WORKFLOW
        workflow.parent.mkdir(parents=True, exist_ok=True)
        workflow.write_text(content)
        WorkflowShardCountDetectionTest._git(root, 'add', ci.WORKFLOW)
        WorkflowShardCountDetectionTest._git(root, 'commit', '-m', message)
        return WorkflowShardCountDetectionTest._git(root, 'rev-parse', 'HEAD')

    def test_unflagged_qualification_uses_source_commit_workflow_and_rejects_ambiguous_configs(self):
        """Historical four-shard commits pass unflagged with eight shards; six-shard commits reject eight shards."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self._git(root, 'init', '-q', '-b', 'master')
            four_sha = self._commit_workflow(
                root,
                "      ORG_GRADLE_PROJECT_ciTestShardCount: '4'\n        shard: [0, 1, 2, 3]\n",
                'four-shard workflow',
            )
            six_sha = self._commit_workflow(
                root,
                "      ORG_GRADLE_PROJECT_ciTestShardCount: '6'\n        shard: [0, 1, 2, 3, 4, 5]\n",
                'six-shard workflow',
            )
            missing_sha = self._commit_workflow(root, "name: Android CI\n", 'missing shard count')
            ambiguous_sha = self._commit_workflow(
                root,
                "      ORG_GRADLE_PROJECT_ciTestShardCount: '4'\n"
                "      ORG_GRADLE_PROJECT_ciTestShardCount: '6'\n"
                "        shard: [0, 1, 2, 3]\n",
                'ambiguous shard count',
            )
            mismatched_sha = self._commit_workflow(
                root,
                "      ORG_GRADLE_PROJECT_ciTestShardCount: '6'\n        shard: [0, 1, 2, 3]\n",
                'mismatched matrix',
            )
            previous = os.getcwd()
            os.chdir(root)
            self.addCleanup(os.chdir, previous)

            passed = {'name': ci.REQUIRED_JOB, 'status': 'completed', 'conclusion': 'success'}
            eight_shards = [passed, *({**passed, 'name': name} for name in sorted(ci.unit_shards_for_count(4)))]
            twelve_shards = [passed, *({**passed, 'name': name} for name in sorted(ci.unit_shards_for_count(6)))]

            # Complete historical 4-shard master push qualifies without --unit-shards even when HEAD is 6 shards.
            four_push = full_run(id=11, run_attempt=1, head_branch='master', head_sha=four_sha)
            with patch.object(ci, 'collection', side_effect=[[four_push], eight_shards]):
                self.assertEqual(ci.require_green('master', four_sha), 11)

            # Partial 6-shard master push (only 8 shards) is rejected without --unit-shards.
            six_push = full_run(id=12, run_attempt=1, head_branch='master', head_sha=six_sha)
            with patch.object(ci, 'collection', side_effect=[[six_push], eight_shards]):
                with self.assertRaisesRegex(ValueError, 'No completed full Android CI'):
                    ci.require_green('master', six_sha)

            # Complete 6-shard master push passes without --unit-shards.
            with patch.object(ci, 'collection', side_effect=[[six_push], twelve_shards]):
                self.assertEqual(ci.require_green('master', six_sha), 12)

            # Missing, ambiguous, mismatched, or unreadable workflow configs fail closed.
            for bad_sha in (missing_sha, ambiguous_sha, mismatched_sha, '0' * 40):
                with self.subTest(bad_sha=bad_sha):
                    with self.assertRaises(ValueError):
                        ci.workflow_unit_shard_count(bad_sha)
