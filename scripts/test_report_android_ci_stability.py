import unittest
from unittest.mock import patch

from scripts.report_android_ci_stability import CORE_TEST_JOBS, FULL_TEST_JOBS, outcome, report
from scripts.require_green_android_ci import unit_shards_for_count


def first_attempt(run_id, conclusion):
    """Build a completed first-attempt response for the given outcome."""
    return {
        'id': run_id, 'head_sha': f'{run_id:040x}', 'status': 'completed', 'conclusion': conclusion,
        'run_started_at': '2026-12-14T01:00:00Z', 'updated_at': '2026-12-14T01:45:00Z',
        'html_url': f'https://github.com/marmot-protocol/whitenoise-android/actions/runs/{run_id}',
    }


class AndroidCiStabilityTest(unittest.TestCase):
    @patch('scripts.report_android_ci_stability.attempt_jobs')
    def test_a_green_aggregate_without_the_complete_matrix_does_not_count(self, jobs):
        """A missing matrix job prevents a nominal success from counting."""
        jobs.return_value = [{'name': name, 'conclusion': 'success'} for name in sorted(FULL_TEST_JOBS)[1:]]
        self.assertEqual('incomplete matrix', outcome(first_attempt(3, 'success')))
        jobs.assert_called_once_with(3, 1)

    @patch('scripts.report_android_ci_stability.attempt_jobs')
    @patch('scripts.report_android_ci_stability.scheduled_attempt')
    def test_retries_and_cancellations_do_not_extend_the_first_attempt_streak(self, fetch, jobs):
        """Preserve first-attempt outcomes even when later attempts pass."""
        fetch.side_effect = [first_attempt(4, 'success'), first_attempt(3, 'failure'),
                             first_attempt(2, 'cancelled'), first_attempt(1, 'success')]
        jobs.return_value = [{'name': name, 'conclusion': 'success'} for name in FULL_TEST_JOBS]
        recent = [{'id': run_id, 'run_attempt': attempt}
                  for run_id, attempt in ((4, 1), (3, 2), (2, 1), (1, 1))]
        lines = []
        report(recent, first_attempt(10, 'cancelled'), out=lines.append)
        self.assertIn('45.0 min (cancelled)', lines[0])
        self.assertIn('/4/attempts/1) | success | 45.0 min | — | 0 |', lines[3])
        self.assertIn('/3/attempts/1) | failure | 45.0 min | — | 1 |', lines[4])
        self.assertIn('/2/attempts/1) | cancelled | 45.0 min | — | 0 |', lines[5])
        self.assertEqual('\nConsecutive first-attempt full passes: 1.', lines[-1])

    @patch('scripts.report_android_ci_stability.attempt_jobs')
    @patch('scripts.report_android_ci_stability.scheduled_attempt')
    def test_delta_compares_two_successful_full_first_attempts(self, fetch, jobs):
        """Only a pair of full first-attempt successes gets a timing comparison."""
        fetch.return_value = first_attempt(2, 'success')
        jobs.return_value = [{'name': name, 'conclusion': 'success'} for name in FULL_TEST_JOBS]
        baseline = {**first_attempt(1, 'success'), 'updated_at': '2026-12-14T01:47:00Z'}
        lines = []
        report([{'id': 2, 'run_attempt': 1}], baseline, out=lines.append)
        self.assertIn('| success | 45.0 min | -2.0 min | 0 |', lines[3])

    @patch('scripts.report_android_ci_stability.attempt_jobs')
    def test_historical_four_shard_runs_are_distinguishable_from_six_shard_and_incomplete_runs(self, jobs):
        """Four-shard historical runs report explicitly, while missing shards in a six-shard run stay incomplete."""
        four_shard_names = CORE_TEST_JOBS | unit_shards_for_count(4)
        jobs.return_value = [{'name': name, 'conclusion': 'success'} for name in sorted(four_shard_names)]
        self.assertEqual('success (4 shards)', outcome(first_attempt(11, 'success')))

        # A six-shard run missing shard 5 (Play) or with shard 4 skipped must not be mistaken for a 4-shard pass.
        missing_shard_five = [
            {'name': name, 'conclusion': 'success'}
            for name in sorted(FULL_TEST_JOBS)
            if name != 'Unit tests and screenshots (Play, shard 5)'
        ]
        jobs.return_value = missing_shard_five
        self.assertEqual('incomplete matrix', outcome(first_attempt(12, 'success')))

        jobs.return_value = [
            *[{'name': name, 'conclusion': 'success'} for name in sorted(four_shard_names)],
            {'name': 'Unit tests and screenshots (Zapstore, shard 4)', 'conclusion': 'skipped'},
        ]
        self.assertEqual('incomplete matrix', outcome(first_attempt(13, 'success')))

    @patch('scripts.report_android_ci_stability.attempt_jobs')
    @patch('scripts.report_android_ci_stability.scheduled_attempt')
    def test_delta_compares_six_shard_run_against_historical_four_shard_baseline(self, fetch, jobs):
        """A six-shard full pass compares wall time against a historical four-shard baseline while labeling the baseline."""
        fetch.return_value = first_attempt(20, 'success')
        four_shard_jobs = [
            {'name': name, 'conclusion': 'success'} for name in sorted(CORE_TEST_JOBS | unit_shards_for_count(4))
        ]
        six_shard_jobs = [{'name': name, 'conclusion': 'success'} for name in sorted(FULL_TEST_JOBS)]
        jobs.side_effect = [four_shard_jobs, six_shard_jobs]
        baseline = {**first_attempt(10, 'success'), 'updated_at': '2026-12-14T01:55:00Z'}
        lines = []
        report([{'id': 20, 'run_attempt': 1}], baseline, out=lines.append)
        self.assertIn('55.0 min (success (4 shards))', lines[0])
        self.assertIn('| success | 45.0 min | -10.0 min | 0 |', lines[3])
        self.assertEqual('\nConsecutive first-attempt full passes: 1.', lines[-1])
