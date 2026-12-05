from pathlib import Path
import json
import os
import subprocess
import tempfile
import unittest
import yaml
from scripts.check_merge_authorization_boundary import validate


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

if __name__ == '__main__':unittest.main()
