"""Exercise the trusted cancellation step with recorded API calls."""

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import textwrap
import unittest

import yaml


ROOT = Path(__file__).resolve().parents[1]
REPO = 'marmot-protocol/whitenoise-android'
WORKFLOW = '.github/workflows/android-ci.yml'
TIP = 'f' * 40
ANCESTOR = 'a' * 40
NEXT_TIP = 'b' * 40
DIVERGED = 'c' * 40

RECORDING_GH = textwrap.dedent("""
    import json
    from pathlib import Path
    import subprocess
    import sys

    arguments = sys.argv[1:]
    configuration = json.loads(Path("responses.json").read_text())
    with Path("calls.jsonl").open("a") as calls:
        print(json.dumps(arguments), file=calls)
    if arguments[-1].endswith("/cancel"):
        sys.exit(0)
    endpoint = arguments[arguments.index("--paginate") + 1] if "--paginate" in arguments else arguments[1]
    if "/git/ref/heads/develop" in endpoint:
        index = int(Path("ref-reads").read_text()) if Path("ref-reads").exists() else 0
        Path("ref-reads").write_text(str(index + 1))
        tips = configuration["tips"]
        response = tips[min(index, len(tips) - 1)]
    elif "/compare/" in endpoint:
        before = endpoint.split("/compare/")[1].split("...")[0]
        response = {"status": configuration["ancestry"].get(before, "diverged")}
    else:
        response = None if configuration["fail_listing"] else {"workflow_runs": configuration["runs"]}
    if response is None:
        sys.exit(1)
    jq = arguments[arguments.index("--jq") + 1]
    sys.exit(subprocess.run(["jq", "-r", jq], input=json.dumps(response), text=True).returncode)
""")


def push_run(run_id, sha, **overrides):
    """Model GitHub's run identity and scope fields, with explicit case overrides."""
    return dict(id=run_id, head_sha=sha, status='queued', event='push', head_branch='develop', path=WORKFLOW,
                repository={'full_name': REPO}, head_repository={'full_name': REPO}) | overrides


class DevelopSupersessionTest(unittest.TestCase):
    """Only the current develop tip can cancel active ancestor runs."""

    def run_step(self, tips, runs, *, fail_listing=False, scope=None):
        """Run the actual inline Bash against a local API recorder."""
        workflow = yaml.safe_load((ROOT / '.github/workflows/android-develop-ci-supersession.yml').read_text())
        script = workflow['jobs']['supersede']['steps'][0]['run']
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'responses.json').write_text(json.dumps({
                'tips': [None if tip is None else {'object': {'sha': tip}} for tip in tips],
                'runs': runs,
                'ancestry': {ANCESTOR: 'ahead', NEXT_TIP: 'behind'},
                'fail_listing': fail_listing,
            }))
            gh = root / 'gh'
            gh.write_text(f'#!{sys.executable}\n' + RECORDING_GH)
            gh.chmod(0o755)
            env = {**os.environ, 'PATH': f'{directory}:{os.environ["PATH"]}', 'TIP_RUN_ID': '81',
                   'TIP_SHA': TIP, 'TIP_BRANCH': 'develop', 'TIP_WORKFLOW': WORKFLOW, 'TIP_REPOSITORY': REPO,
                   'GITHUB_REPOSITORY': REPO, **(scope or {})}
            result = subprocess.run(['bash', '-c', script], cwd=directory, env=env, capture_output=True, text=True)
            calls = root / 'calls.jsonl'
            return result, [json.loads(line) for line in calls.read_text().splitlines()] if calls.exists() else []

    def test_tip_cancels_only_active_ancestor_pushes_from_this_workflow(self):
        """Preserve the tip, newer or unrelated histories, and non-develop jobs."""
        runs = [
            push_run(91, ANCESTOR),
            push_run(70, ANCESTOR, status='in_progress'),
            push_run(81, TIP),
            push_run(80, TIP),
            push_run(79, NEXT_TIP),
            push_run(78, DIVERGED),
            push_run(77, ANCESTOR, status='completed'),
            push_run(76, ANCESTOR, head_branch='master'),
            push_run(75, ANCESTOR, event='pull_request'),
            push_run(74, ANCESTOR, head_repository={'full_name': 'someone/fork'}),
            push_run(73, ANCESTOR, path='.github/workflows/android-production-release.yml'),
        ]
        result, calls = self.run_step([TIP], runs)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual({call[-1] for call in calls if call[-1].endswith('/cancel')},
                         {f'repos/{REPO}/actions/runs/{run}/cancel' for run in (70, 91)})

    def test_tip_must_still_match_before_each_cancel(self):
        """A stale event or a tip movement during candidate selection writes nothing."""
        for tips in ([NEXT_TIP], [None], [TIP, NEXT_TIP], [TIP, None]):
            with self.subTest(tips=tips):
                result, calls = self.run_step(tips, [push_run(80, ANCESTOR)])
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertFalse(any(call[-1].endswith('/cancel') for call in calls))

    def test_listing_failure_and_wrong_source_never_cancel(self):
        """Fail before writes when an API listing or the source scope is unusable."""
        result, calls = self.run_step([TIP], [push_run(80, ANCESTOR)], fail_listing=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(any(call[-1].endswith('/cancel') for call in calls))
        result, calls = self.run_step([TIP], [push_run(80, ANCESTOR)], scope={'TIP_BRANCH': 'Develop'})
        self.assertEqual(result.returncode, 0)
        self.assertEqual(calls, [])
