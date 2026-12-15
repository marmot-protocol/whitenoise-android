import unittest
from unittest.mock import patch

from scripts.report_android_ci_stability import FULL_TEST_JOBS, outcome, report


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
