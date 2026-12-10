from pathlib import Path
import json
import os
import re
import subprocess
import tempfile
import unittest
import yaml
from scripts.check_merge_authorization_boundary import validate

REPO_ROOT = Path(__file__).resolve().parents[1]
WORKFLOWS_DIR = REPO_ROOT / '.github/workflows'


class AuthorizationBoundaryTest(unittest.TestCase):
    def test_readonly_normal_matrix_and_empty_permissions_allowed(self):
        for permissions in [{'contents':'read'},{}]:
            validate('normal.yml',{'permissions':permissions,'jobs':{
                'test':{'name':'Unit tests (${{ matrix.flavor }})'}}})

    def test_status_write_all_or_job_override_cannot_authorize(self):
        for permissions in ['write-all','read-all',None,{'statuses':'write'},{'checks':'write'},
                            {'contents':'write'},{'contents':'unknown'}]:
            for job in [False,True]:
                workflow={'permissions':{'contents':'read'},'jobs':{'test':{}}}
                (workflow['jobs']['test'] if job else workflow)['permissions']=permissions
                with self.assertRaises(ValueError):validate('normal.yml',workflow)

    def test_publish_allowlist_does_not_grant_status_or_other_job_write(self):
        for name,job,permissions in [('android-pr-preview-publish.yml','publish',{'contents':'write'}),
                                    ('codeql.yml','analyze',{'security-events':'write'})]:
            validate(name,{'permissions':{},'jobs':{job:{'permissions':permissions}}})
            permissions['statuses']='write'
            with self.assertRaises(ValueError):validate(name,{'permissions':{},'jobs':{job:{'permissions':permissions}}})
        with self.assertRaises(ValueError):validate('android-pr-preview-publish.yml',{
            'permissions':{},'jobs':{'other':{'permissions':{'contents':'write'}}}})

    def test_preview_cleanup_write_is_limited_to_its_release_job(self):
        workflow_name = 'android-pr-preview-cleanup.yml'
        trigger = {'pull_request_target': {'types': ['closed']}}
        release_write = {'contents': 'write', 'pull-requests': 'read'}
        validate(workflow_name, {'on': trigger, 'permissions': {}, 'jobs': {
            'prune': {'permissions': release_write}}})
        with self.assertRaisesRegex(ValueError, 'unreviewed write permission: contents'):
            validate(workflow_name, {'on': trigger, 'permissions': release_write, 'jobs': {'prune': {}}})
        with self.assertRaisesRegex(ValueError, 'unreviewed write permission: contents'):
            validate(workflow_name, {'on': trigger, 'permissions': {}, 'jobs': {
                'other': {'permissions': release_write}}})
        with self.assertRaisesRegex(ValueError, 'unreviewed write permission: pull-requests'):
            validate(workflow_name, {'on': trigger, 'permissions': {}, 'jobs': {
                'prune': {'permissions': {'contents': 'write', 'pull-requests': 'write'}}}})

    def test_fail_fast_watcher_alone_may_write_actions(self):
        """Only Android CI's merge-group fail-fast job may hold actions write, never statuses or checks."""
        watcher = {'permissions': {'actions': 'write'}}
        validate('android-ci.yml', {'permissions': {}, 'jobs': {'merge-group-fail-fast': watcher}})
        for name, job in [('android-ci.yml', 'other'), ('normal.yml', 'merge-group-fail-fast')]:
            with self.assertRaises(ValueError):
                validate(name, {'permissions': {}, 'jobs': {job: watcher}})
        for extra in ('statuses', 'checks'):
            widened = {'permissions': {'actions': 'write', extra: 'write'}}
            with self.assertRaises(ValueError):
                validate('android-ci.yml', {'permissions': {}, 'jobs': {'merge-group-fail-fast': widened}})

    def test_reserved_or_unbounded_dynamic_job_names_are_rejected(self):
        for name in ['Android merge authorization','Android merge authorization (${{ matrix.x }})',
                     '${{ inputs.name }}','Android merge ${{ matrix.name }}','android MERGE authorization',
                     'Android merge queue canary hold']:
            with self.assertRaises(ValueError):validate('normal.yml',{'permissions':{},'jobs':{'test':{'name':name}}})


    def test_queue_workflows_cannot_use_privileged_secrets(self):
        for event in [{'merge_group':{}},['pull_request','merge_group'],'merge_group',{'push':{}},'pull_request_target']:
            for job in [{'steps':[{'env':{'TOKEN':'${{ secrets.MERGE_TOKEN }}'}}]},
                        {'uses':'organization/repo/.github/workflows/build.yml@main','secrets':'inherit'}]:
                with self.assertRaisesRegex(ValueError,'secrets'):
                    validate('normal.yml',{'on':event,'permissions':{'contents':'read'},'jobs':{'test':job}})
        # Release/signing workflows that never run queue candidates retain their
        # existing secrets and reviewed non-status publishing permissions.
        validate('normal.yml',{'on':{'workflow_dispatch':{}},'permissions':{},'jobs':{'test':{
            'steps':[{'env':{'KEY':'${{ secrets.SIGNING_KEY }}'}}]}}})

    def test_bare_secret_context_cannot_be_serialized(self):
        for expression in ['${{ toJSON(secrets) }}','${{ fromJSON(toJSON(secrets)) }}','${{ secrets }}']:
            with self.assertRaisesRegex(ValueError,'secrets'):
                validate('normal.yml',{'on':'merge_group','permissions':{},'jobs':{'test':{'if':expression}}})

    def test_staging_nightly_schedule_and_dispatch_stay_off_push_triggers(self):
        staging = 'android-staging-apk.yml'
        workflow = {'permissions': {}, 'jobs': {'test': {'steps': [
            {'env': {'KEY': '${{ secrets.SIGNING_KEY }}'}},
        ]}}}
        validate(staging, {**workflow, 'on': {'schedule': [{'cron': '7 3 * * *'}], 'workflow_dispatch': {}}})
        for name, events in (
            ('other.yml', {'push': {'branches': ['develop']}}),
            (staging, {'push': {'branches': ['develop']}}),
            (staging, {'push': {'branches': ['develop*']}}),
            (staging, {'push': {'branches': ['develop', 'gh-readonly-queue/**']}}),
            (staging, {'schedule': [{'cron': '7 3 * * *'}], 'merge_group': {}}),
            (staging, {'schedule': [{'cron': '7 3 * * *'}], 'pull_request': {}}),
        ):
            with self.subTest(name=name, events=events), self.assertRaisesRegex(ValueError, 'secrets'):
                validate(name, {**workflow, 'on': events})

        # Confirm the live staging workflow only runs on a nightly schedule and manual dispatch.
        staging_path = Path(__file__).resolve().parents[1] / '.github/workflows/android-staging-apk.yml'
        live = yaml.safe_load(staging_path.read_text())
        live_events = live.get('on', live.get(True))
        self.assertEqual(set(live_events), {'schedule', 'workflow_dispatch'})
        self.assertTrue(live_events['schedule'])

    def test_staging_tag_write_is_limited_to_the_secret_free_tag_job(self):
        name = 'android-staging-apk.yml'
        trigger = {'schedule': [{'cron': '7 3 * * *'}], 'workflow_dispatch': {}}
        validate(name, {'on': trigger, 'permissions': {'contents': 'read'}, 'jobs': {
            'tag-staging': {'permissions': {'contents': 'write'}}}})
        for job in ('build', 'background-fixture'):
            with self.subTest(job=job), self.assertRaisesRegex(ValueError, 'unreviewed write permission: contents'):
                validate(name, {'on': trigger, 'permissions': {'contents': 'read'}, 'jobs': {
                    job: {'permissions': {'contents': 'write'}}}})

        # The live tag job tags only signed develop builds and never sees signing or telemetry secrets.
        staging_path = Path(__file__).resolve().parents[1] / '.github/workflows/android-staging-apk.yml'
        live = yaml.safe_load(staging_path.read_text())
        tag_job = live['jobs']['tag-staging']
        self.assertEqual(tag_job['needs'], 'build')
        # The APK is uploaded before tagging; a tag failure must leave the run successful for delivery.
        self.assertIs(tag_job['continue-on-error'], True)
        self.assertIn("github.ref == 'refs/heads/develop'", tag_job['if'])
        self.assertNotIn('secrets.', json.dumps(tag_job))
        self.assertNotIn('actions/checkout', json.dumps(tag_job))
        writers = {job_id for job_id, job in live['jobs'].items()
                   if 'write' in (job.get('permissions') or {}).values()}
        self.assertEqual(writers, {'tag-staging'})

    def test_staging_tag_job_tags_each_commit_once_and_never_on_lookup_failure(self):
        """Run the live tag script with stub git/gh/date: one bookmark per commit, exact-name collisions only."""
        staging_path = Path(__file__).resolve().parents[1] / '.github/workflows/android-staging-apk.yml'
        script = yaml.safe_load(staging_path.read_text())['jobs']['tag-staging']['steps'][0]['run']
        sha = 'a' * 40
        cases = {
            # An annotated tag lists its tag object, then the peeled commit with ^{}.
            'already tagged': (0, f'{"b" * 40}\trefs/tags/staging/2026.11.30-2001\n'
                                  f'{sha}\trefs/tags/staging/2026.11.30-2001^{{}}\n', 0, None),
            'lookup failure': (2, '', 'nonzero', None),
            'exact day tag exists': (0, f'{"c" * 40}\trefs/tags/staging/2026.12.04\n', 0,
                                     'ref=refs/tags/staging/2026.12.04-77'),
            'only a longer same-day name': (0, f'{"c" * 40}\trefs/tags/staging/2026.12.04-c00a640\n', 0,
                                            'ref=refs/tags/staging/2026.12.04'),
        }
        for case, (git_exit, listing, expected_exit, expected_ref) in cases.items():
            with self.subTest(case=case), tempfile.TemporaryDirectory() as tmp:
                bin_dir = Path(tmp)
                (bin_dir / 'listing').write_text(listing)
                stubs = {
                    'git': f'cat {bin_dir}/listing; exit {git_exit}',
                    'gh': f'printf "%s\\n" "$@" >> {bin_dir}/gh.log',
                    'date': 'echo 2026.12.04',
                }
                for name, body in stubs.items():
                    (bin_dir / name).write_text(f'#!/bin/sh\n{body}\n')
                    (bin_dir / name).chmod(0o755)
                env = {**os.environ, 'PATH': f'{bin_dir}:{os.environ["PATH"]}', 'GITHUB_SHA': sha,
                       'GITHUB_REPOSITORY': 'example/repo', 'GITHUB_RUN_NUMBER': '77',
                       'GITHUB_STEP_SUMMARY': str(bin_dir / 'summary')}
                result = subprocess.run(['bash', '-c', script], env=env, capture_output=True, text=True)
                if expected_exit == 0:
                    self.assertEqual(result.returncode, 0, result.stderr)
                else:
                    self.assertNotEqual(result.returncode, 0)
                calls = (bin_dir / 'gh.log').read_text() if (bin_dir / 'gh.log').exists() else ''
                if expected_ref is None:
                    self.assertEqual(calls, '')
                else:
                    self.assertIn(expected_ref + '\n', calls)
                    self.assertIn(f'sha={sha}\n', calls)

    def test_candidate_jobs_cannot_escape_through_reusable_jobs_or_environments(self):
        for job in [{'uses':'organization/repo/.github/workflows/build.yml@main'},
                    {'environment':'production','steps':[]}]:
            with self.assertRaisesRegex(ValueError,'delegate'):
                validate('normal.yml',{'on':{'merge_group':{}},'permissions':{},'jobs':{'test':job}})
        validate('normal.yml',{'on':{'push':{'branches':['master']}},'permissions':{},'jobs':{'test':{
            'steps':[{'env':{'KEY':'${{ secrets.SIGNING_KEY }}'}}]}}})

    def test_github_release_tag_workflow_has_scoped_contents_write_and_no_secrets(self):
        name = 'android-github-release.yml'
        trigger = {'push': {'tags': ['v*']}}
        validate(name, {'on': trigger, 'permissions': {'contents': 'read', 'actions': 'read'}, 'jobs': {
            'publish-github-release': {'permissions': {'contents': 'write', 'actions': 'read'}}}})
        with self.assertRaisesRegex(ValueError, 'unreviewed write permission: contents'):
            validate(name, {'on': trigger, 'permissions': {'contents': 'write'}, 'jobs': {
                'publish-github-release': {}}})
        with self.assertRaisesRegex(ValueError, 'secrets'):
            validate(name, {'on': trigger, 'permissions': {'contents': 'read'}, 'jobs': {
                'publish-github-release': {'steps': [{'env': {'K': '${{ secrets.KEY }}'}}]}}})

    def test_ref_gated_workflows_enforce_case_sensitive_github_ref_before_checkout(self):
        """Ref-gated jobs reject case-variant GITHUB_REF values before checkout or secret use."""
        cases = (
            ('marmotkit-rc-bump.yml', 'prepare', 'refs/heads/develop', None),
            ('marmotkit-rc-bump.yml', 'publish', 'refs/heads/develop', None),
            ('android-release-distribute.yml', 'github-draft', 'refs/heads/master', None),
            ('android-release-distribute.yml', 'play-internal', 'refs/heads/master', None),
            ('android-production-release.yml', 'prepare', 'refs/heads/master', None),
            ('android-production-release.yml', 'play-internal', 'refs/heads/master', None),
            ('android-zapstore-signer-test.yml', 'signer-test', 'refs/heads/master', None),
            ('android-pr-apk.yml', 'request', 'refs/heads/master', 'workflow_dispatch'),
            ('android-pr-apk.yml', 'build', 'refs/heads/master', 'workflow_dispatch'),
        )
        for filename, job_id, expected_ref, event_name in cases:
            with self.subTest(workflow=filename, job=job_id):
                workflow = yaml.safe_load((WORKFLOWS_DIR / filename).read_text())
                steps = workflow['jobs'][job_id]['steps']
                guard = steps[0]
                self.assertNotIn('uses', guard)
                self.assertNotIn('secrets.', json.dumps(guard))
                script = guard['run']
                checkout_indices = [
                    index for index, step in enumerate(steps)
                    if str(step.get('uses', '')).startswith('actions/checkout@')
                ]
                for index in checkout_indices:
                    self.assertGreater(index, 0)
                branch = expected_ref.rsplit('/', 1)[1]
                ref_cases = [
                    (expected_ref, True),
                    (f'refs/heads/{branch.capitalize()}', False),
                    (f'refs/heads/{branch.upper()}', False),
                    (f'Refs/Heads/{branch}', False),
                    (f'refs/tags/{branch}', False),
                    (f'{expected_ref}-next', False),
                    ('', False),
                ]
                for ref, allowed in ref_cases:
                    env = {'GITHUB_REF': ref, 'PATH': os.environ['PATH']}
                    if event_name is not None:
                        env['GITHUB_EVENT_NAME'] = event_name
                    result = subprocess.run(['bash', '-c', script], env=env, capture_output=True, text=True)
                    self.assertEqual(allowed, result.returncode == 0, f'{filename}:{job_id} ref={ref!r}')
                if event_name == 'workflow_dispatch':
                    pr_env = {
                        'GITHUB_EVENT_NAME': 'pull_request',
                        'GITHUB_REF': 'refs/pull/42/merge',
                        'PATH': os.environ['PATH'],
                    }
                    result = subprocess.run(['bash', '-c', script], env=pr_env, capture_output=True, text=True)
                    self.assertEqual(result.returncode, 0, result.stderr)

    def test_marmotkit_rc_bump_checks_out_protected_develop_in_prepare_and_publish(self):
        """Both prepare and publish check out refs/heads/develop, never github.sha."""
        workflow = yaml.safe_load((WORKFLOWS_DIR / 'marmotkit-rc-bump.yml').read_text())
        for job_id in ('prepare', 'publish'):
            with self.subTest(job=job_id):
                checkouts = [
                    step for step in workflow['jobs'][job_id]['steps']
                    if str(step.get('uses', '')).startswith('actions/checkout@')
                ]
                self.assertEqual(len(checkouts), 1)
                self.assertEqual(checkouts[0]['with']['ref'], 'refs/heads/develop')
                self.assertIs(checkouts[0]['with']['persist-credentials'], False)

    def test_github_release_validates_tag_ref_before_master_checkout_and_checks_ancestry(self):
        """Tag promotion validates tag format pre-checkout, loads master tools, and verifies master ancestry."""
        workflow = yaml.safe_load((WORKFLOWS_DIR / 'android-github-release.yml').read_text())
        steps = workflow['jobs']['publish-github-release']['steps']
        format_step, checkout_step, ancestry_step = steps[0], steps[1], steps[2]

        self.assertNotIn('uses', format_step)
        self.assertTrue(str(checkout_step.get('uses', '')).startswith('actions/checkout@'))
        self.assertEqual(checkout_step['with']['ref'], 'refs/heads/master')
        self.assertEqual(checkout_step['with']['fetch-depth'], 0)
        self.assertIs(checkout_step['with']['fetch-tags'], True)
        self.assertIs(checkout_step['with']['persist-credentials'], False)
        self.assertNotIn('release_bundle.py', json.dumps(steps[:3]))

        tag_format_cases = (
            ('refs/tags/v2026.12.1', True),
            ('refs/tags/v2026.1.05', True),
            ('refs/tags/v2099.12.31', True),
            ('refs/tags/V2026.12.1', False),
            ('refs/Tags/v2026.12.1', False),
            ('refs/tags/vtest', False),
            ('refs/tags/v1.0.0', False),
            ('refs/tags/v2026.12.1-rc1', False),
            ('refs/tags/v2026.12.1.2', False),
            ('refs/heads/master', False),
        )
        for ref, allowed in tag_format_cases:
            result = subprocess.run(
                ['bash', '-c', format_step['run']],
                env={'GITHUB_REF': ref, 'PATH': os.environ['PATH']},
                capture_output=True,
                text=True,
            )
            self.assertEqual(allowed, result.returncode == 0, ref)

        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            origin = tmp_path / 'origin.git'
            work = tmp_path / 'work'
            git_env = {
                **os.environ,
                'GIT_AUTHOR_NAME': 'Test',
                'GIT_AUTHOR_EMAIL': 'test@example.com',
                'GIT_COMMITTER_NAME': 'Test',
                'GIT_COMMITTER_EMAIL': 'test@example.com',
            }

            def git(cwd, *args):
                return subprocess.check_output(
                    ['git', *args], cwd=cwd, env=git_env, text=True
                ).strip()

            git(tmp_path, 'init', '--bare', str(origin))
            git(tmp_path, 'clone', str(origin), str(work))
            git(work, 'checkout', '-b', 'master')
            (work / 'a.txt').write_text('one\n')
            git(work, 'add', 'a.txt')
            git(work, 'commit', '-m', 'first')
            first_sha = git(work, 'rev-parse', 'HEAD')
            (work / 'a.txt').write_text('two\n')
            git(work, 'commit', '-am', 'second')
            second_sha = git(work, 'rev-parse', 'HEAD')
            git(work, 'push', '-u', 'origin', 'master')

            git(work, 'tag', '-a', 'v2026.12.1', '-m', 'release 1', first_sha)
            annotated_tag_obj = git(work, 'rev-parse', 'refs/tags/v2026.12.1')
            git(work, 'tag', 'v2026.12.2', second_sha)

            git(work, 'checkout', '-b', 'side-branch', first_sha)
            (work / 'side.txt').write_text('untrusted\n')
            git(work, 'add', 'side.txt')
            git(work, 'commit', '-m', 'off-master')
            side_sha = git(work, 'rev-parse', 'HEAD')
            git(work, 'tag', '-a', 'v2026.12.9', '-m', 'off-master tag', side_sha)
            git(work, 'checkout', 'master')

            ancestry_cases = (
                ('annotated tag on master ancestor (commit sha)', 'v2026.12.1', 'refs/tags/v2026.12.1', first_sha, True),
                ('annotated tag on master ancestor (tag object sha)', 'v2026.12.1', 'refs/tags/v2026.12.1', annotated_tag_obj, True),
                ('lightweight tag on master head', 'v2026.12.2', 'refs/tags/v2026.12.2', second_sha, True),
                ('tag on off-master branch', 'v2026.12.9', 'refs/tags/v2026.12.9', side_sha, False),
                ('mismatched GITHUB_SHA', 'v2026.12.1', 'refs/tags/v2026.12.1', second_sha, False),
                ('mismatched TAG_NAME vs GITHUB_REF', 'v2026.12.2', 'refs/tags/v2026.12.1', second_sha, False),
            )
            for label, tag_name, ref, sha, allowed in ancestry_cases:
                with self.subTest(case=label):
                    env = {
                        'PATH': os.environ['PATH'],
                        'TAG_NAME': tag_name,
                        'GITHUB_REF': ref,
                        'GITHUB_SHA': sha,
                    }
                    result = subprocess.run(
                        ['bash', '-c', ancestry_step['run']],
                        cwd=work,
                        env=env,
                        capture_output=True,
                        text=True,
                    )
                    self.assertEqual(allowed, result.returncode == 0, f'{label}: {result.stderr}')

    def test_ci_permissions_pyyaml_install_is_hash_pinned(self):
        """android-ci installs PyYAML with strict pip hash verification and binary-only wheels."""
        workflow = yaml.safe_load((WORKFLOWS_DIR / 'android-ci.yml').read_text())
        steps = workflow['jobs']['tooling-contracts']['steps']
        step = next(s for s in steps if s.get('name') == 'Validate Actions merge authorization boundary')
        run_script = step['run']
        self.assertIn('--require-hashes', run_script)
        self.assertIn('--only-binary=:all:', run_script)
        self.assertIn('--no-deps', run_script)
        self.assertIn('-r scripts/ci-permissions-requirements.txt', run_script)
        self.assertNotIn('PyYAML==', run_script)

        req_path = REPO_ROOT / 'scripts/ci-permissions-requirements.txt'
        self.assertTrue(req_path.is_file())
        lines = [line.strip() for line in req_path.read_text().splitlines() if line.strip() and not line.lstrip().startswith('#')]
        joined = ' '.join(line.rstrip('\\').strip() for line in lines)
        self.assertTrue(joined.startswith('PyYAML==6.0.3 '), joined)
        hashes = re.findall(r'--hash=sha256:([0-9a-f]{64})', joined)
        self.assertGreaterEqual(len(hashes), 5)
        self.assertEqual(len(hashes), len(set(hashes)))
        remainder = re.sub(r'--hash=sha256:[0-9a-f]{64}', '', joined).strip()
        self.assertEqual(remainder, 'PyYAML==6.0.3')

if __name__ == '__main__':unittest.main()
