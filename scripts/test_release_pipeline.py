"""Network-free regression coverage for artifact promotion and public-release guards."""
import copy
import hashlib
import importlib.util
import io
import json
import os
import re
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import zipfile
import xml.etree.ElementTree as ET
import zlib

ROOT = Path(__file__).resolve().parent.parent


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, ROOT / path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


bundle = load('release_bundle', 'scripts/release_bundle.py')
metadata = load('release_metadata', 'scripts/check-release-metadata.py')
apk_signature = load('apk_signature', 'scripts/verify_apk_signature.py')
publisher = load('zapstore_publish', 'scripts/zapstore_publish.py')
with patch.dict(sys.modules, {"verify_apk_signature": apk_signature}):
    comparison = load("compare_signed_apk", "scripts/compare_signed_apk.py")
VERSION = '2026.9.9'
SOURCE = 'a' * 40
RUN_ID = '12345'


class BundleTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name)
        self.policy = bundle.properties()
        names = [f'whitenoise-android-{VERSION}-arm64-v8a.apk', f'whitenoise-android-{VERSION}-play.aab',
                 f'mapping-{VERSION}-play.txt', f'mapping-{VERSION}-zapstore.txt', 'release-notes-en-US.txt', f'store-assets-{VERSION}.zip']
        files = {}
        for name in names:
            path = self.path / name
            path.write_bytes(('fixture ' + name).encode())
            files[name] = {'bytes': path.stat().st_size, 'sha256': bundle.sha256(path)}
        self.manifest = dict(schemaVersion=2, sourceCommit=SOURCE, versionName=VERSION, versionCode=13,
                             buildRunId=RUN_ID, buildRunAttempt='1', worktreeDirty=False,
                             productionRuntimeConfigurationComplete=True, missingProductionRuntimeConfiguration=[],
                             applicationId=self.policy['APPLICATION_ID'],
                             appSigningCertificateSha256=self.policy['APP_SIGNING_SHA256'],
                             playUploadCertificateSha256=self.policy['PLAY_UPLOAD_SHA256'],
                             zspVersion=self.policy['ZSP_VERSION'], files=files)
        self.write_manifest()

    def write_manifest(self):
        (self.path / 'release-manifest.json').write_text(json.dumps(self.manifest))
        self.digest = bundle.sha256(self.path / 'release-manifest.json')
        (self.path / 'checksums-sha256.txt').write_text(''.join(
            f'{bundle.sha256(self.path / name)}  ./{name}\n'
            for name in sorted(set(self.manifest['files']) | {'release-manifest.json'})
            if '/' not in name))

    def verify(self):
        return bundle.verify_bundle(self.path, self.digest, VERSION, SOURCE, RUN_ID, 1, self.policy)

    def test_complete_candidate_is_accepted(self):
        self.assertEqual(self.verify()['versionCode'], 13)

    def direct_apk(self, tag, source=SOURCE, digest=None):
        """Provide a local tag and no access to GitHub or signing material."""
        body = f"Manifest SHA-256: {digest or self.digest}\n"
        with patch.object(bundle, "command", side_effect=[source.encode(), body.encode()]):
            return comparison.release_apk(tag, self.path, self.policy)

    def test_direct_apk_is_bound_to_release_tag_and_exact_payload(self):
        """Both generations of release tags must pin one manifest and one APK."""
        for tag in (f"v{VERSION}", f"android-v{VERSION}"):
            apk, metadata = self.direct_apk(tag)
            self.assertEqual(metadata, self.manifest)
            self.assertEqual(apk.name, f"whitenoise-android-{VERSION}-arm64-v8a.apk")
        for tag, source, digest in ((f"rc/{VERSION}", SOURCE, None), ("v2026.9.8", SOURCE, None),
                                    (f"v{VERSION}", "b" * 40, None), (f"v{VERSION}", SOURCE, "f" * 64)):
            with self.assertRaises(ValueError):
                self.direct_apk(tag, source, digest)
        apk.write_bytes(b"altered")
        with self.assertRaisesRegex(ValueError, "digest/size"):
            self.direct_apk(f"v{VERSION}")

    def test_final_bytes_must_still_match_the_tagged_apk(self):
        """A valid signature from another build by the same publisher is insufficient."""
        tag = f"v{VERSION}"
        reference = self.direct_apk(tag)
        with patch.object(comparison, "release_apk", return_value=reference), \
                patch.object(comparison, "check_variant"), patch.object(comparison, "compare") as compare:
            compare.return_value = "f" * 64
            with self.assertRaisesRegex(ValueError, "Final APK digest"):
                comparison.verify_release(tag, self.path, self.path / "unsigned.apk", self.path)
            reference[0].write_bytes(b"swapped")
            with self.assertRaisesRegex(ValueError, "changed before comparison"):
                comparison.verify_release(tag, self.path, self.path / "unsigned.apk", self.path)
            compare.assert_called_once()

    def test_direct_apk_rejects_incomplete_production_or_wrong_identity(self):
        """Even a matching tag digest cannot override production policy."""
        for field, value in (("productionRuntimeConfigurationComplete", False),
                             ("missingProductionRuntimeConfiguration", ["push"]),
                             ("worktreeDirty", True), ("applicationId", "staging"),
                             ("appSigningCertificateSha256", "a" * 64)):
            with self.subTest(field=field), patch.dict(self.manifest, {field: value}):
                self.write_manifest()
                with self.assertRaises(ValueError):
                    self.direct_apk(f"v{VERSION}")

    def test_direct_apk_checks_package_version_and_abi_inside_artifact(self):
        """A renamed Play split, other ABI or staging APK cannot qualify."""
        identity = self.policy["APPLICATION_ID"]
        valid = (f"package: name='{identity}' versionCode='13' versionName='{VERSION}'\n"
                 "native-code: 'arm64-v8a'\n")
        with patch.object(subprocess, "check_output", return_value=valid) as badging:
            comparison.check_variant("aapt2", "app.apk", self.manifest)
            for change in (valid.replace(identity, identity + ".staging"), valid.replace("13", "14"),
                           valid.replace("arm64-v8a", "x86"), valid.replace("arm64-v8a", "arm64-v8a' 'x86")):
                badging.return_value = change
                with self.assertRaises(ValueError):
                    comparison.check_variant("aapt2", "app.apk", self.manifest)

    def test_reviewed_manifest_digest_is_required(self):
        (self.path / 'release-manifest.json').write_text('{}')
        with self.assertRaisesRegex(ValueError, 'reviewed SHA'):
            self.verify()

    def test_modified_payload_is_rejected(self):
        (self.path / f'whitenoise-android-{VERSION}-play.aab').write_bytes(b'other build')
        with self.assertRaisesRegex(ValueError, 'digest/size'):
            self.verify()

    def test_rehearsal_wrong_source_signer_and_attempt_are_rejected(self):
        cases = [('sourceCommit', 'b' * 40), ('buildRunAttempt', '2'), ('buildRunId', '12346'),
                 ('versionName', '2026.9.10'), ('worktreeDirty', True),
                 ('productionRuntimeConfigurationComplete', False), ('missingProductionRuntimeConfiguration', ['TOKEN']),
                 ('appSigningCertificateSha256', 'c' * 64), ('playUploadCertificateSha256', 'c' * 64)]
        for field, value in cases:
            with self.subTest(field=field):
                original = self.manifest[field]
                self.manifest[field] = value
                self.write_manifest()
                with self.assertRaises(ValueError):
                    self.verify()
                self.manifest[field] = original

    def test_missing_mapping_or_extra_apk_is_rejected(self):
        for distribution in ('play', 'zapstore'):
            mapping = self.path / f'mapping-{VERSION}-{distribution}.txt'
            mapping.unlink()
            with self.assertRaisesRegex(ValueError, 'bundle files'):
                self.verify()
            mapping.write_bytes(b'fixture ' + mapping.name.encode())
        (self.path / 'unexpected.apk').write_bytes(b'other build')
        with self.assertRaisesRegex(ValueError, 'bundle files'):
            self.verify()

    def test_symlinked_payload_is_rejected(self):
        apk = self.path / f'whitenoise-android-{VERSION}-arm64-v8a.apk'
        apk.unlink()
        apk.symlink_to('release-notes-en-US.txt')
        with self.assertRaisesRegex(ValueError, 'regular files'):
            self.verify()

    def test_checksum_inventory_is_verified(self):
        (self.path / 'checksums-sha256.txt').write_text('')
        with self.assertRaisesRegex(ValueError, 'Checksum inventory'):
            self.verify()

    def test_source_version_mismatch_is_rejected(self):
        policy = f'ZSP_VERSION={self.manifest["zspVersion"]}\n'.encode()
        gradle = (f'applicationId = "{self.manifest["applicationId"]}"\n'
                  f'versionCode = {self.manifest["versionCode"]}\nversionName = "2026.1.1"\n').encode()
        with patch.object(bundle, 'command', side_effect=[policy, gradle]) as calls:
            with self.assertRaisesRegex(ValueError, 'Bundle identity differs'):
                bundle.verify_source_metadata(self.path, self.manifest)
        self.assertEqual(calls.call_count, 2)


    def test_producer_tool_version_must_match_immutable_source_policy(self):
        with patch.object(bundle, 'command', return_value=b'ZSP_VERSION=0.4.17\n'):
            with self.assertRaisesRegex(ValueError, 'Producer ZSP version differs'):
                bundle.verify_source_metadata(self.path, self.manifest)

    def test_github_draft_exposes_only_apk_manifest_and_matching_checksums(self):
        published = {}
        def fake_command(*args):
            if args[:2] == ('gh', 'api'):
                return b'[[]]'
            self.assertEqual(args[:3], ('gh', 'release', 'create'))
            self.assertIn('--draft', args)
            for name in args[-3:]:
                path = Path(name)
                published[path.name] = path.read_bytes()
            return b''
        with patch.object(bundle, 'check_tag', return_value=f'v{VERSION}'), patch.object(bundle, 'command', side_effect=fake_command):
            bundle.github_draft(SimpleNamespace(directory=self.path))
        apk = f'whitenoise-android-{VERSION}-arm64-v8a.apk'
        self.assertEqual(set(published), {apk, 'release-manifest.json', 'checksums-sha256.txt'})
        expected = {f'{hashlib.sha256(published[name]).hexdigest()}  ./{name}'
                    for name in (apk, 'release-manifest.json')}
        self.assertEqual(set(published['checksums-sha256.txt'].decode().splitlines()), expected)

    def test_github_draft_rejects_published_wrong_source_and_private_assets(self):
        release = dict(tag_name=f'v{VERSION}', draft=True, target_commitish=SOURCE, assets=[])
        for changes, message in ((dict(draft=False), 'published'),
                                 (dict(target_commitish='master'), 'target'),
                                 (dict(assets=[dict(name=f'whitenoise-android-{VERSION}-play.aab')]), 'Unexpected')):
            with self.subTest(changes=changes), patch.object(bundle, 'check_tag', return_value=f'v{VERSION}'):
                with patch.object(bundle, 'command', return_value=json.dumps([[{**release, **changes}]]).encode()) as command:
                    with self.assertRaisesRegex(ValueError, message):
                        bundle.github_draft(SimpleNamespace(directory=self.path))
                    self.assertEqual(command.call_count, 1)

    def test_github_draft_resume_requires_identical_asset_bytes(self):
        apk = f'whitenoise-android-{VERSION}-arm64-v8a.apk'
        release = dict(tag_name=f'v{VERSION}', draft=True, target_commitish=SOURCE,
                       assets=[dict(name=apk, id=1)])
        for matches in (False, True):
            with self.subTest(matches=matches):
                def download(*args, stdout, **kwargs):
                    stdout.write((self.path / apk).read_bytes() if matches else b'other candidate')
                def command(*args):
                    return json.dumps([[release]]).encode() if args[:2] == ('gh', 'api') else b''
                with patch.object(bundle, 'check_tag', return_value=f'v{VERSION}'), patch.object(bundle, 'command', side_effect=command) as calls:
                    with patch.object(bundle.subprocess, 'run', side_effect=download):
                        if matches:
                            bundle.github_draft(SimpleNamespace(directory=self.path))
                            self.assertEqual(calls.call_args.args[:3], ('gh', 'release', 'upload'))
                        else:
                            with self.assertRaisesRegex(ValueError, 'another candidate'):
                                bundle.github_draft(SimpleNamespace(directory=self.path))
                            self.assertEqual(calls.call_count, 1)

    def test_github_release_requires_existing_tag_and_passing_repro_verify(self):
        tag = f'v{VERSION}'
        with patch.object(bundle, 'resolve_remote_tag', return_value=None):
            with self.assertRaisesRegex(ValueError, 'must already exist'):
                bundle.github_release(SimpleNamespace(directory=self.path))

        # A merge_group repro run skips the byte comparison and must not satisfy the gate.
        merge_group_repro = dict(id=776, path=bundle.REPRO_WORKFLOW, conclusion='success', head_sha=SOURCE,
                                 repository={'full_name': bundle.REPOSITORY}, head_repository={'full_name': bundle.REPOSITORY},
                                 event='merge_group')
        with patch.object(bundle, 'resolve_remote_tag', return_value=SOURCE), \
             patch.object(bundle, 'api', return_value={'workflow_runs': [merge_group_repro]}):
            with self.assertRaisesRegex(ValueError, 'Reproducible Release Verify'):
                bundle.github_release(SimpleNamespace(directory=self.path))

        repro = dict(id=777, path=bundle.REPRO_WORKFLOW, conclusion='success', head_sha=SOURCE,
                     repository={'full_name': bundle.REPOSITORY}, head_repository={'full_name': bundle.REPOSITORY},
                     event='push')
        with patch.object(bundle, 'resolve_remote_tag', return_value=SOURCE), \
             patch.object(bundle, 'api', return_value={'workflow_runs': [repro]}), \
             patch.object(bundle, 'command', side_effect=[b'[[]]', b'']) as calls:
            bundle.github_release(SimpleNamespace(directory=self.path))
        self.assertEqual(calls.call_args.args[:4], ('gh', 'release', 'create', tag))
        self.assertIn('--verify-tag', calls.call_args.args)
        self.assertNotIn('--draft', calls.call_args.args)

    def test_github_release_rerun_succeeds_only_when_published_assets_match(self):
        tag = f'v{VERSION}'
        repro = dict(id=777, path=bundle.REPRO_WORKFLOW, conclusion='success', head_sha=SOURCE,
                     repository={'full_name': bundle.REPOSITORY}, head_repository={'full_name': bundle.REPOSITORY},
                     event='push')
        with tempfile.TemporaryDirectory() as tmp:
            public_files = bundle._stage_public_release_files(self.path, Path(tmp), VERSION)
            expected_bytes = {name: path.read_bytes() for name, path in public_files.items()}
        assets = [{'id': idx + 1, 'name': name} for idx, name in enumerate(sorted(expected_bytes))]
        published = dict(tag_name=tag, draft=False, target_commitish=SOURCE, assets=assets)
        id_to_name = {a['id']: a['name'] for a in assets}

        def download(cmd, stdout, **kwargs):
            asset_id = int(cmd[-1].rsplit('/', 1)[-1])
            stdout.write(expected_bytes[id_to_name[asset_id]])

        with patch.object(bundle, 'resolve_remote_tag', return_value=SOURCE), \
             patch.object(bundle, 'api', return_value={'workflow_runs': [repro]}), \
             patch.object(bundle, 'command', return_value=json.dumps([[published]]).encode()) as calls, \
             patch.object(bundle.subprocess, 'run', side_effect=download):
            bundle.github_release(SimpleNamespace(directory=self.path))
        self.assertEqual(calls.call_count, 1)

        def download_tampered(cmd, stdout, **kwargs):
            stdout.write(b'tampered')

        with patch.object(bundle, 'resolve_remote_tag', return_value=SOURCE), \
             patch.object(bundle, 'api', return_value={'workflow_runs': [repro]}), \
             patch.object(bundle, 'command', return_value=json.dumps([[published]]).encode()), \
             patch.object(bundle.subprocess, 'run', side_effect=download_tampered):
            with self.assertRaisesRegex(ValueError, 'another candidate'):
                bundle.github_release(SimpleNamespace(directory=self.path))


class ProvenanceTests(unittest.TestCase):
    def test_policy_reader_normalizes_whitespace_and_rejects_missing_values(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'config').mkdir()
            policy = root / 'config/android-release.properties'
            with patch.object(bundle, 'ROOT', root):
                policy.write_text('  # comment\n APP_SIGNING_SHA256 = abc123  \n\n')
                self.assertEqual(bundle.properties(), {'APP_SIGNING_SHA256': 'abc123'})
                policy.write_text('APP_SIGNING_SHA256=\n')
                with self.assertRaisesRegex(ValueError, 'Invalid release property'):
                    bundle.properties()
                policy.write_text('ZSP_VERSION=0.4.17\n ZSP_VERSION = 0.4.18\n')
                with self.assertRaisesRegex(ValueError, 'Duplicate release property'):
                    bundle.properties()

    def test_shell_and_metadata_use_the_shared_policy_parser(self):
        expected = bundle.properties()
        self.assertEqual(metadata.release_properties(), expected)
        for name in ('ZSP_VERSION', 'PLAY_UPLOAD_SHA256', 'BUNDLETOOL_SHA256'):
            result = subprocess.check_output(
                ['bash', '-c', 'repo_dir="$1"; source "$repo_dir/scripts/release-properties.sh"; release_property "$2"',
                 'fixture', str(ROOT), name], text=True)
            self.assertEqual(result.strip(), expected[name])

    def setUp(self):
        self.run = dict(id=int(RUN_ID), repository={'full_name': bundle.REPOSITORY},
                        head_repository={'full_name': bundle.REPOSITORY}, path=bundle.BUILD_WORKFLOW,
                        event='workflow_dispatch', head_branch='master', head_sha=SOURCE,
                        status='completed', conclusion='success', run_attempt=1)

    def test_successful_manual_or_push_master_build_is_accepted(self):
        for event in ('workflow_dispatch', 'push'):
            with self.subTest(event=event):
                run = copy.deepcopy(self.run)
                run['event'] = event
                bundle.validate_run(run, RUN_ID)

    def test_non_release_runs_cannot_be_promoted(self):
        for field, value in [('path', '.github/workflows/android-pr-apk.yml'), ('event', 'pull_request'),
                             ('head_branch', 'develop'), ('head_branch', 'feature'),
                             ('id', 1), ('head_repository', {'full_name': 'someone/fork'})]:
            with self.subTest(field=field):
                run = copy.deepcopy(self.run)
                run[field] = value
                with self.assertRaises(ValueError):
                    bundle.validate_run(run, RUN_ID)

    def test_producer_job_attempt_survives_failed_or_retried_play_job(self):
        # Run failed or reran Play on attempt 2, while prepare succeeded on attempt 1.
        run = {**self.run, 'status': 'completed', 'conclusion': 'failure', 'run_attempt': 2}
        jobs = {'jobs': [
            {'name': bundle.PRODUCER_JOB_NAME, 'status': 'completed', 'conclusion': 'success', 'run_attempt': 1},
            {'name': 'Upload reviewed bundle to Play internal testing', 'status': 'completed', 'conclusion': 'failure', 'run_attempt': 2},
        ]}
        artifacts = {'artifacts': [
            {'id': 42, 'name': f'android-production-{SOURCE}-{RUN_ID}-1', 'expired': False},
        ]}
        with patch.object(bundle, 'api', side_effect=[jobs, artifacts]):
            attempt, art = bundle.resolve_producer_artifacts(run)[0]
        self.assertEqual(attempt, 1)
        self.assertEqual(art['id'], 42)

        # Failed producer job must still be rejected.
        failed_jobs = {'jobs': [
            {'name': bundle.PRODUCER_JOB_NAME, 'status': 'completed', 'conclusion': 'failure', 'run_attempt': 1},
        ]}
        with patch.object(bundle, 'api', return_value=failed_jobs):
            with self.assertRaisesRegex(ValueError, 'Producer job'):
                bundle.resolve_producer_artifacts(run)

    def test_release_tag_parsing_and_existing_annotated_tag_peeling(self):
        self.assertEqual(bundle.parse_release_tag(f'v{VERSION}'), VERSION)
        for invalid in (f'android-v{VERSION}', f'staging/{VERSION}-1', f'v{VERSION}-build.29', 'latest'):
            with self.subTest(invalid=invalid):
                with self.assertRaisesRegex(ValueError, 'Invalid release tag'):
                    bundle.parse_release_tag(invalid)

        tag = f'refs/tags/v{VERSION}'
        refs = f'{"c" * 40}\t{tag}\n{SOURCE}\t{tag}^{{}}\n'.encode()
        with patch.object(bundle, 'command', return_value=refs):
            self.assertEqual(bundle.check_tag(SOURCE, VERSION), f'v{VERSION}')
            with self.assertRaisesRegex(ValueError, 'different source'):
                bundle.check_tag('b' * 40, VERSION)

    def test_resolve_production_run_requires_unique_unexpired_candidate_without_pin(self):
        older = {**self.run, 'id': 12345}
        newer = {**self.run, 'id': 12346, 'status': 'in_progress', 'conclusion': None}
        jobs_ok = {'jobs': [{'name': bundle.PRODUCER_JOB_NAME, 'status': 'completed', 'conclusion': 'success', 'run_attempt': 1}]}
        art_old = {'id': 9, 'name': f'android-production-{SOURCE}-12345-1', 'expired': False}
        art_new = {'id': 10, 'name': f'android-production-{SOURCE}-12346-1', 'expired': False}
        with patch.object(bundle, 'command', return_value=b''):
            with patch.object(bundle, 'api', side_effect=[
                {'workflow_runs': [newer]},
                jobs_ok,
                {'artifacts': [art_new]},
            ]):
                run, attempt, art = bundle.resolve_production_run(SOURCE)
                self.assertEqual(run['id'], 12346)
                self.assertEqual(attempt, 1)
                self.assertEqual(art['id'], 10)
            with patch.object(bundle, 'api', side_effect=[{'workflow_runs': []}]):
                with self.assertRaisesRegex(ValueError, 'No unexpired'):
                    bundle.resolve_production_run(SOURCE)
            with patch.object(bundle, 'api', side_effect=[
                {'workflow_runs': [older, newer]},
                jobs_ok,
                {'artifacts': [art_old]},
                jobs_ok,
                {'artifacts': [art_new]},
            ]):
                with self.assertRaisesRegex(ValueError, 'Multiple unexpired'):
                    bundle.resolve_production_run(SOURCE)

    def test_fetch_rejects_partial_explicit_run_or_manifest_digest(self):
        for run_id, digest in ((RUN_ID, ''), ('', 'a' * 64)):
            with self.subTest(run_id=run_id, digest=digest):
                args = SimpleNamespace(run_id=run_id, manifest_sha256=digest, version=VERSION, tag='', directory=ROOT / 'build/tmp')
                with self.assertRaisesRegex(ValueError, 'Provide both'):
                    bundle.fetch(args)

    def _make_bundle_zip(self, root, run_id, attempt, marker):
        src = root / f'src-{run_id}-{attempt}'
        src.mkdir()
        policy = bundle.properties()
        names = [f'whitenoise-android-{VERSION}-arm64-v8a.apk', f'whitenoise-android-{VERSION}-play.aab',
                 f'mapping-{VERSION}-play.txt', f'mapping-{VERSION}-zapstore.txt', 'release-notes-en-US.txt', f'store-assets-{VERSION}.zip']
        files = {}
        for name in names:
            p = src / name
            p.write_bytes(f'fixture {marker} {name}'.encode())
            files[name] = {'bytes': p.stat().st_size, 'sha256': bundle.sha256(p)}
        manifest = dict(schemaVersion=2, sourceCommit=SOURCE, versionName=VERSION, versionCode=28,
                        buildRunId=str(run_id), buildRunAttempt=str(attempt), worktreeDirty=False,
                        productionRuntimeConfigurationComplete=True, missingProductionRuntimeConfiguration=[],
                        applicationId=policy['APPLICATION_ID'],
                        appSigningCertificateSha256=policy['APP_SIGNING_SHA256'],
                        playUploadCertificateSha256=policy['PLAY_UPLOAD_SHA256'],
                        zspVersion=policy['ZSP_VERSION'], files=files)
        manifest_path = src / 'release-manifest.json'
        manifest_path.write_text(json.dumps(manifest))
        digest = bundle.sha256(manifest_path)
        (src / 'checksums-sha256.txt').write_text(''.join(
            f'{bundle.sha256(src / name)}  ./{name}\n' for name in sorted(set(files) | {'release-manifest.json'})))
        zip_bytes = io.BytesIO()
        with zipfile.ZipFile(zip_bytes, 'w') as z:
            for p in sorted(src.iterdir()):
                z.write(p, arcname=p.name)
        return zip_bytes.getvalue(), digest

    def test_fetch_with_pinned_tag_selects_soaked_build_even_when_newer_build_and_attempt_exist(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            # Soaked build A (run 12345, attempt 1), plus a later rerun attempt 2 on run 12345
            # and a newer unsoaked manual build B (run 12346) on the same commit.
            payload_a1, digest_a1 = self._make_bundle_zip(root, 12345, 1, 'soaked-A1')
            payload_a2, _ = self._make_bundle_zip(root, 12345, 2, 'rerun-A2')
            tag_body = (
                f'White Noise Android {VERSION} (versionCode 28)\n\n'
                f'Production build: 12345\n'
                f'Manifest SHA-256: {digest_a1}\n'
            ).encode()
            run_a = {**self.run, 'id': 12345, 'run_attempt': 2}
            jobs_a = {'jobs': [
                {'name': bundle.PRODUCER_JOB_NAME, 'status': 'completed', 'conclusion': 'success', 'run_attempt': 1},
                {'name': bundle.PRODUCER_JOB_NAME, 'status': 'completed', 'conclusion': 'success', 'run_attempt': 2},
            ]}
            artifacts_a = {'artifacts': [
                {'id': 101, 'name': f'android-production-{SOURCE}-12345-1', 'expired': False},
                {'id': 102, 'name': f'android-production-{SOURCE}-12345-2', 'expired': False},
            ]}
            payload_by_id = {101: payload_a1, 102: payload_a2}

            def fake_api(path):
                if path == 'actions/runs/12345':
                    return run_a
                if path.startswith('actions/runs/12345/jobs'):
                    return jobs_a
                if path.startswith('actions/runs/12345/artifacts'):
                    return artifacts_a
                raise AssertionError(f'Unexpected API call (must not fetch newer unsoaked run): {path}')

            def fake_download(cmd, cwd, stdout, check):
                art_id = int(cmd[-1].split('/')[-2])
                stdout.write(payload_by_id[art_id])

            def fake_command(*args):
                if args[:3] == ('git', 'rev-parse', '--verify'):
                    return SOURCE.encode()
                if args[:3] == ('git', 'tag', '-l'):
                    return tag_body
                if args[:3] == ('git', 'merge-base', '--is-ancestor'):
                    return b''
                raise AssertionError(f'Unexpected command: {args}')

            dest = root / 'out'
            args = SimpleNamespace(run_id='', manifest_sha256='', version='', tag=f'v{VERSION}', directory=dest)
            with patch.object(bundle, 'resolve_remote_tag', return_value=SOURCE), \
                 patch.object(bundle, 'check_tag', return_value=f'v{VERSION}'), \
                 patch.object(bundle, 'api', side_effect=fake_api), \
                 patch.object(bundle, 'command', side_effect=fake_command), \
                 patch.object(bundle, 'verify_source_metadata'), \
                 patch.object(bundle.subprocess, 'run', side_effect=fake_download):
                bundle.fetch(args)
            fetched_manifest = json.loads((dest / 'release-manifest.json').read_text())
            self.assertEqual(fetched_manifest['buildRunId'], '12345')
            self.assertEqual(fetched_manifest['buildRunAttempt'], '1')
            self.assertEqual(bundle.sha256(dest / 'release-manifest.json'), digest_a1)

    def test_read_tag_candidate_fails_closed_when_required_local_tag_is_missing_or_unpinned(self):
        with patch.object(bundle, 'command', side_effect=subprocess.CalledProcessError(1, 'git')):
            with self.assertRaisesRegex(ValueError, 'Local tag v2026.9.9 is missing'):
                bundle.read_tag_candidate(f'v{VERSION}', require_local=True)

        def unpinned_tag_cmd(*args):
            if args[:3] == ('git', 'rev-parse', '--verify'):
                return SOURCE.encode()
            if args[:3] == ('git', 'tag', '-l'):
                return b'Hand-created tag without pin\n'
            raise AssertionError(f'Unexpected command: {args}')

        with patch.object(bundle, 'command', side_effect=unpinned_tag_cmd):
            with self.assertRaisesRegex(ValueError, 'must specify exactly one Production build'):
                bundle.read_tag_candidate(f'v{VERSION}', require_local=True)

    def test_enforce_tag_pin_rejects_conflicting_play_candidate_after_tagging(self):
        digest_a = 'a' * 64
        digest_b = 'b' * 64
        tag_body = (
            f'White Noise Android {VERSION} (versionCode 28)\n\n'
            f'Production build: 12345, attempt 1\n'
            f'Manifest SHA-256: {digest_a}\n'
        ).encode()

        def fake_command(*args):
            if args[:3] == ('git', 'rev-parse', '--verify'):
                return SOURCE.encode()
            if args[:3] == ('git', 'tag', '-l'):
                return tag_body
            raise AssertionError(f'Unexpected command: {args}')

        with patch.object(bundle, 'resolve_remote_tag', return_value=None):
            self.assertIsNone(bundle.enforce_tag_pin(VERSION, '12346', digest_b, attempt='1'))

        with patch.object(bundle, 'resolve_remote_tag', return_value=SOURCE), \
             patch.object(bundle, 'command', side_effect=fake_command):
            self.assertEqual(bundle.enforce_tag_pin(VERSION, '12345', digest_a, attempt='1'), SOURCE)
            for run_id, digest, attempt, pattern in (
                ('12346', digest_a, '1', 'conflicts with release tag'),
                ('12345', digest_b, '1', 'conflicts with release tag'),
                ('12345', digest_a, '2', 'Explicit attempt conflicts'),
            ):
                with self.subTest(run_id=run_id, digest=digest[:4], attempt=attempt):
                    with self.assertRaisesRegex(ValueError, pattern):
                        bundle.enforce_tag_pin(VERSION, run_id, digest, attempt=attempt)

    def test_omitted_selectors_enforce_release_tag_pin_when_pinned_build_expired(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _, digest_a1 = self._make_bundle_zip(root, 12345, 1, 'soaked-A1')
            tag_body = (
                f'White Noise Android {VERSION} (versionCode 28)\n\n'
                f'Production build: 12345, attempt 1\n'
                f'Manifest SHA-256: {digest_a1}\n'
            ).encode()
            run_a = {**self.run, 'id': 12345, 'run_attempt': 1}
            jobs_a = {'jobs': [
                {'name': bundle.PRODUCER_JOB_NAME, 'status': 'completed', 'conclusion': 'success', 'run_attempt': 1},
            ]}
            expired_artifacts_a = {'artifacts': [
                {'id': 101, 'name': f'android-production-{SOURCE}-12345-1', 'expired': True},
            ]}

            def fake_command(*args):
                if args == ('git', 'rev-parse', 'origin/master'):
                    return SOURCE.encode()
                if args == ('git', 'show', f'{SOURCE}:app/build.gradle.kts'):
                    return f'versionName = "{VERSION}"\n'.encode()
                if args[:3] == ('git', 'rev-parse', '--verify'):
                    return SOURCE.encode()
                if args[:3] == ('git', 'tag', '-l'):
                    return tag_body
                if args[:3] == ('git', 'merge-base', '--is-ancestor'):
                    return b''
                raise AssertionError(f'Unexpected command: {args}')

            def fake_api(path):
                if path == 'actions/runs/12345':
                    return run_a
                if path.startswith('actions/runs/12345/jobs'):
                    return jobs_a
                if path.startswith('actions/runs/12345/artifacts'):
                    return expired_artifacts_a
                # Must never list workflow runs to fall back to a newer unsoaked build B.
                raise AssertionError(f'Unexpected API call (must not bypass expired tag pin): {path}')

            for fn in (bundle.fetch, bundle.resolve):
                with self.subTest(fn=fn.__name__):
                    args = SimpleNamespace(
                        run_id='', manifest_sha256='', version='', tag='',
                        directory=root / f'out-{fn.__name__}',
                    )
                    with patch.object(bundle, 'resolve_remote_tag', return_value=SOURCE), \
                         patch.object(bundle, 'command', side_effect=fake_command), \
                         patch.object(bundle, 'api', side_effect=fake_api):
                        with self.assertRaisesRegex(ValueError, 'unexpired producer artifact for run 12345'):
                            fn(args)

    def test_explicit_inputs_cannot_override_existing_release_tag_pin(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            payload_a1, digest_a1 = self._make_bundle_zip(root, 12345, 1, 'soaked-A1')
            _, digest_b1 = self._make_bundle_zip(root, 12346, 1, 'unsoaked-B1')
            tag_body = (
                f'White Noise Android {VERSION} (versionCode 28)\n\n'
                f'Production build: 12345, attempt 1\n'
                f'Manifest SHA-256: {digest_a1}\n'
            ).encode()

            def fake_command(*args):
                if args[:3] == ('git', 'rev-parse', '--verify'):
                    return SOURCE.encode()
                if args[:3] == ('git', 'tag', '-l'):
                    return tag_body
                if args[:3] == ('git', 'merge-base', '--is-ancestor'):
                    return b''
                raise AssertionError(f'Unexpected command: {args}')

            def fail_api(path):
                raise AssertionError(f'Conflicting inputs must fail before API call: {path}')

            # Both fetch and resolve must reject explicit build B when v<version> pins build A.
            for fn in (bundle.fetch, bundle.resolve):
                with self.subTest(fn=fn.__name__):
                    args = SimpleNamespace(
                        run_id='12346', manifest_sha256=digest_b1, version=VERSION, tag='',
                        directory=root / f'out-{fn.__name__}',
                    )
                    with patch.object(bundle, 'resolve_remote_tag', return_value=SOURCE), \
                         patch.object(bundle, 'command', side_effect=fake_command), \
                         patch.object(bundle, 'api', side_effect=fail_api):
                        with self.assertRaisesRegex(ValueError, 'conflicts with release tag'):
                            fn(args)

            # Tag-scoped fetch with conflicting explicit inputs must also fail closed.
            args_tag = SimpleNamespace(
                run_id='12346', manifest_sha256=digest_b1, version='', tag=f'v{VERSION}',
                directory=root / 'out-tag',
            )
            with patch.object(bundle, 'resolve_remote_tag', return_value=SOURCE), \
                 patch.object(bundle, 'command', side_effect=fake_command), \
                 patch.object(bundle, 'api', side_effect=fail_api):
                with self.assertRaisesRegex(ValueError, 'conflicts with release tag'):
                    bundle.fetch(args_tag)

            # Conflicting attempt via verify_candidate_bundle must also fail before API call.
            with patch.object(bundle, 'resolve_remote_tag', return_value=SOURCE), \
                 patch.object(bundle, 'command', side_effect=fake_command), \
                 patch.object(bundle, 'api', side_effect=fail_api):
                with self.assertRaisesRegex(ValueError, 'Explicit attempt conflicts'):
                    bundle.verify_candidate_bundle('12345', digest_a1, VERSION, expected_attempt='2')

            # Matching explicit inputs succeed through resolve and verify_candidate_bundle.
            run_a = {**self.run, 'id': 12345, 'run_attempt': 1}
            jobs_a = {'jobs': [
                {'name': bundle.PRODUCER_JOB_NAME, 'status': 'completed', 'conclusion': 'success', 'run_attempt': 1},
            ]}
            artifacts_a = {'artifacts': [
                {'id': 101, 'name': f'android-production-{SOURCE}-12345-1', 'expired': False},
            ]}

            def fake_api(path):
                if path == 'actions/runs/12345':
                    return run_a
                if path.startswith('actions/runs/12345/jobs'):
                    return jobs_a
                if path.startswith('actions/runs/12345/artifacts'):
                    return artifacts_a
                raise AssertionError(f'Unexpected API call: {path}')

            def fake_download(cmd, cwd, stdout, check):
                stdout.write(payload_a1)

            output_file = root / 'github-output'
            args_ok = SimpleNamespace(run_id='12345', manifest_sha256=digest_a1, version=VERSION, tag='')
            with patch.object(bundle, 'resolve_remote_tag', return_value=SOURCE), \
                 patch.object(bundle, 'check_tag', return_value=f'v{VERSION}'), \
                 patch.object(bundle, 'api', side_effect=fake_api), \
                 patch.object(bundle, 'command', side_effect=fake_command), \
                 patch.object(bundle, 'verify_source_metadata'), \
                 patch.object(bundle.subprocess, 'run', side_effect=fake_download), \
                 patch.dict(os.environ, {'GITHUB_OUTPUT': str(output_file)}):
                bundle.resolve(args_ok)
            outputs = output_file.read_text()
            self.assertIn('build_run_id=12345\n', outputs)
            self.assertIn(f'manifest_sha256={digest_a1}\n', outputs)

    def test_verify_candidate_bundle_forwards_expected_attempt_into_selection(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            payload_a1, digest_a1 = self._make_bundle_zip(root, 12345, 1, 'attempt-1')
            payload_a2, _ = self._make_bundle_zip(root, 12345, 2, 'attempt-2')
            run_a = {**self.run, 'id': 12345, 'run_attempt': 2}
            jobs_a = {'jobs': [
                {'name': bundle.PRODUCER_JOB_NAME, 'status': 'completed', 'conclusion': 'success', 'run_attempt': 1},
                {'name': bundle.PRODUCER_JOB_NAME, 'status': 'completed', 'conclusion': 'success', 'run_attempt': 2},
            ]}
            artifacts_a = {'artifacts': [
                {'id': 101, 'name': f'android-production-{SOURCE}-12345-1', 'expired': False},
                {'id': 102, 'name': f'android-production-{SOURCE}-12345-2', 'expired': False},
            ]}
            downloaded_ids = []

            def fake_api(path):
                if path == 'actions/runs/12345':
                    return run_a
                if path.startswith('actions/runs/12345/jobs'):
                    return jobs_a
                if path.startswith('actions/runs/12345/artifacts'):
                    return artifacts_a
                raise AssertionError(f'Unexpected API call: {path}')

            def fake_download(cmd, cwd, stdout, check):
                art_id = int(cmd[-1].split('/')[-2])
                downloaded_ids.append(art_id)
                stdout.write(payload_a1 if art_id == 101 else payload_a2)

            with patch.object(bundle, 'resolve_remote_tag', return_value=None), \
                 patch.object(bundle, 'check_tag', return_value=f'v{VERSION}'), \
                 patch.object(bundle, 'api', side_effect=fake_api), \
                 patch.object(bundle, 'command', return_value=b''), \
                 patch.object(bundle, 'verify_source_metadata'), \
                 patch.object(bundle.subprocess, 'run', side_effect=fake_download):
                _, _, _, _, attempt, digest = bundle.verify_candidate_bundle(
                    '12345', digest_a1, VERSION, expected_attempt='1'
                )
            self.assertEqual(attempt, 1)
            self.assertEqual(digest, digest_a1)
            self.assertEqual(downloaded_ids, [101])

    def test_network_failure_is_not_treated_as_absent_tag(self):
        with patch.object(bundle, 'command', side_effect=subprocess.CalledProcessError(1, 'git')):
            with self.assertRaises(subprocess.CalledProcessError):
                bundle.check_tag(SOURCE, VERSION)

    def test_verify_repro_passed_enforces_exact_commit_and_eligible_events(self):
        base = dict(
            id=888,
            path=bundle.REPRO_WORKFLOW,
            conclusion='success',
            head_sha=SOURCE,
            repository={'full_name': bundle.REPOSITORY},
            head_repository={'full_name': bundle.REPOSITORY},
            event='push',
        )
        for event in ('push', 'workflow_dispatch'):
            with self.subTest(accepted_event=event):
                run = {**base, 'event': event}
                with patch.object(bundle, 'api', return_value={'workflow_runs': [run]}):
                    self.assertEqual(bundle.verify_repro_passed(SOURCE)['id'], 888)
        rejected_cases = [
            ('missing', []),
            ('failed', [{**base, 'conclusion': 'failure'}]),
            ('wrong_commit', [{**base, 'head_sha': 'b' * 40}]),
            ('fork', [{**base, 'head_repository': {'full_name': 'someone/fork'}}]),
            ('deleted_fork_null_head_repo', [{**base, 'head_repository': None}]),
            ('null_repo', [{**base, 'repository': None}]),
            ('pull_request', [{**base, 'event': 'pull_request'}]),
            ('merge_group', [{**base, 'event': 'merge_group'}]),
            ('schedule', [{**base, 'event': 'schedule'}]),
        ]
        for label, runs in rejected_cases:
            with self.subTest(rejected=label):
                with patch.object(bundle, 'api', return_value={'workflow_runs': runs}):
                    with self.assertRaisesRegex(ValueError, 'Reproducible Release Verify'):
                        bundle.verify_repro_passed(SOURCE)

    def test_pre_approval_resolve_and_pinned_fetch_enforce_source_digest_and_repro(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            payload_a1, digest_a1 = self._make_bundle_zip(root, 12345, 1, 'candidate-A1')
            run_a = {**self.run, 'id': 12345, 'run_attempt': 1}
            jobs_a = {'jobs': [
                {'name': bundle.PRODUCER_JOB_NAME, 'status': 'completed', 'conclusion': 'success', 'run_attempt': 1},
            ]}
            artifacts_a = {'artifacts': [
                {'id': 101, 'name': f'android-production-{SOURCE}-12345-1', 'expired': False},
            ]}
            repro_ok = dict(
                id=901, path=bundle.REPRO_WORKFLOW, conclusion='success', head_sha=SOURCE,
                repository={'full_name': bundle.REPOSITORY}, head_repository={'full_name': bundle.REPOSITORY},
                event='workflow_dispatch',
            )

            def fake_api(path):
                if path == 'actions/runs/12345':
                    return run_a
                if path.startswith('actions/runs/12345/jobs'):
                    return jobs_a
                if path.startswith('actions/runs/12345/artifacts'):
                    return artifacts_a
                if path.startswith(f'actions/workflows/{bundle.REPRO_WORKFLOW_FILE}/runs'):
                    return {'workflow_runs': [repro_ok]}
                raise AssertionError(f'Unexpected API call: {path}')

            def fake_download(cmd, cwd, stdout, check):
                stdout.write(payload_a1)

            parent_output = root / 'parent-github-output'
            parent_summary = root / 'parent-step-summary.md'
            parent_output.write_text('parent=output\n')
            parent_summary.write_text('parent summary\n')
            resolve_output = root / 'resolve-github-output'
            resolve_summary = root / 'resolve-step-summary.md'
            args_resolve = SimpleNamespace(
                run_id='12345', manifest_sha256=digest_a1, version=VERSION, tag='',
                expected_source='', require_repro=True,
            )
            with patch.dict(os.environ, {
                'GITHUB_OUTPUT': str(parent_output),
                'GITHUB_STEP_SUMMARY': str(parent_summary),
            }):
                with patch.object(bundle, 'resolve_remote_tag', return_value=None), \
                     patch.object(bundle, 'check_tag', return_value=f'v{VERSION}'), \
                     patch.object(bundle, 'api', side_effect=fake_api), \
                     patch.object(bundle, 'command', return_value=b''), \
                     patch.object(bundle, 'verify_source_metadata'), \
                     patch.object(bundle.subprocess, 'run', side_effect=fake_download), \
                     patch.dict(os.environ, {
                         'GITHUB_OUTPUT': str(resolve_output),
                         'GITHUB_STEP_SUMMARY': str(resolve_summary),
                     }):
                    bundle.resolve(args_resolve)
            outputs = resolve_output.read_text()
            self.assertIn(f'source={SOURCE}\n', outputs)
            self.assertIn('build_run_id=12345\n', outputs)
            self.assertIn(f'manifest_sha256={digest_a1}\n', outputs)
            self.assertIn('repro_run_id=901\n', outputs)
            self.assertIn('Reproducible Release Verify: `901`', resolve_summary.read_text())
            self.assertEqual(parent_output.read_text(), 'parent=output\n')
            self.assertEqual(parent_summary.read_text(), 'parent summary\n')

            # Pinned fetch refuses omitted run/digest so an approved job can never auto-resolve.
            args_unpinned = SimpleNamespace(
                run_id='', manifest_sha256='', version=VERSION, tag='',
                expected_source=SOURCE, require_repro=True, directory=root / 'out-unpinned',
            )
            with self.assertRaisesRegex(ValueError, 'Pinned --expected-source requires both'):
                bundle.fetch(args_unpinned)

            # Pinned fetch refuses a different source commit or a different manifest digest.
            args_wrong_source = SimpleNamespace(
                run_id='12345', manifest_sha256=digest_a1, version=VERSION, tag='',
                expected_source='b' * 40, require_repro=True, directory=root / 'out-wrong-source',
            )
            with patch.object(bundle, 'resolve_remote_tag', return_value=None), \
                 patch.object(bundle, 'api', side_effect=fake_api):
                with self.assertRaisesRegex(ValueError, 'pinned source commit'):
                    bundle.fetch(args_wrong_source)

            args_wrong_digest = SimpleNamespace(
                run_id='12345', manifest_sha256='0' * 64, version=VERSION, tag='',
                expected_source=SOURCE, require_repro=True, directory=root / 'out-wrong-digest',
            )
            with patch.object(bundle, 'resolve_remote_tag', return_value=None), \
                 patch.object(bundle, 'check_tag', return_value=f'v{VERSION}'), \
                 patch.object(bundle, 'api', side_effect=fake_api), \
                 patch.object(bundle, 'command', return_value=b''), \
                 patch.object(bundle, 'verify_source_metadata'), \
                 patch.object(bundle.subprocess, 'run', side_effect=fake_download):
                with self.assertRaisesRegex(ValueError, 'Manifest does not match'):
                    bundle.fetch(args_wrong_digest)

            # Pinned fetch refuses a candidate without passing repro verify and leaves no output dir behind.
            def fake_api_no_repro(path):
                if path.startswith(f'actions/workflows/{bundle.REPRO_WORKFLOW_FILE}/runs'):
                    return {'workflow_runs': []}
                return fake_api(path)

            no_repro_dir = root / 'out-no-repro'
            args_no_repro = SimpleNamespace(
                run_id='12345', manifest_sha256=digest_a1, version=VERSION, tag='',
                expected_source=SOURCE, require_repro=True, directory=no_repro_dir,
            )
            with patch.object(bundle, 'resolve_remote_tag', return_value=None), \
                 patch.object(bundle, 'check_tag', return_value=f'v{VERSION}'), \
                 patch.object(bundle, 'api', side_effect=fake_api_no_repro), \
                 patch.object(bundle, 'command', return_value=b''), \
                 patch.object(bundle, 'verify_source_metadata'), \
                 patch.object(bundle.subprocess, 'run', side_effect=fake_download):
                with self.assertRaisesRegex(ValueError, 'Reproducible Release Verify'):
                    bundle.fetch(args_no_repro)
            self.assertFalse(no_repro_dir.exists())

            # Pinned expected_repro_run_id verifies that exact run and refuses replacement by a newer matching run.
            repro_901_ok = {**repro_ok, 'id': 901, 'status': 'completed'}
            repro_902_newer = {**repro_ok, 'id': 902, 'status': 'completed'}
            repro_901_failed = {**repro_901_ok, 'conclusion': 'failure'}

            def fake_api_pinned_ok(path):
                if path == 'actions/runs/901':
                    return repro_901_ok
                if path.startswith(f'actions/workflows/{bundle.REPRO_WORKFLOW_FILE}/runs'):
                    raise AssertionError('Pinned repro check must inspect actions/runs/901 directly, not list runs')
                return fake_api(path)

            pinned_ok_dir = root / 'out-pinned-repro-ok'
            fetch_output = root / 'fetch-github-output'
            fetch_summary = root / 'fetch-step-summary.md'
            args_pinned_ok = SimpleNamespace(
                run_id='12345', manifest_sha256=digest_a1, version=VERSION, tag='',
                expected_source=SOURCE, expected_repro_run_id='901', require_repro=True, directory=pinned_ok_dir,
            )
            with patch.dict(os.environ, {
                'GITHUB_OUTPUT': str(parent_output),
                'GITHUB_STEP_SUMMARY': str(parent_summary),
            }):
                with patch.object(bundle, 'resolve_remote_tag', return_value=None), \
                     patch.object(bundle, 'check_tag', return_value=f'v{VERSION}'), \
                     patch.object(bundle, 'api', side_effect=fake_api_pinned_ok), \
                     patch.object(bundle, 'command', return_value=b''), \
                     patch.object(bundle, 'verify_source_metadata'), \
                     patch.object(bundle.subprocess, 'run', side_effect=fake_download), \
                     patch.dict(os.environ, {
                         'GITHUB_OUTPUT': str(fetch_output),
                         'GITHUB_STEP_SUMMARY': str(fetch_summary),
                     }):
                    bundle.fetch(args_pinned_ok)
            self.assertTrue((pinned_ok_dir / 'release-manifest.json').is_file())
            self.assertIn('repro_run_id=901\n', fetch_output.read_text())
            self.assertIn('Reproducible Release Verify: `901`', fetch_summary.read_text())
            self.assertEqual(parent_output.read_text(), 'parent=output\n')
            self.assertEqual(parent_summary.read_text(), 'parent summary\n')

            # Even when a newer qualifying run 902 exists, a non-qualifying pinned run 901 must be rejected.
            def fake_api_pinned_bad(path):
                if path == 'actions/runs/901':
                    return repro_901_failed
                if path.startswith(f'actions/workflows/{bundle.REPRO_WORKFLOW_FILE}/runs'):
                    return {'workflow_runs': [repro_902_newer]}
                return fake_api(path)

            pinned_bad_dir = root / 'out-pinned-repro-bad'
            args_pinned_bad = SimpleNamespace(
                run_id='12345', manifest_sha256=digest_a1, version=VERSION, tag='',
                expected_source=SOURCE, expected_repro_run_id='901', require_repro=True, directory=pinned_bad_dir,
            )
            with patch.object(bundle, 'resolve_remote_tag', return_value=None), \
                 patch.object(bundle, 'check_tag', return_value=f'v{VERSION}'), \
                 patch.object(bundle, 'api', side_effect=fake_api_pinned_bad), \
                 patch.object(bundle, 'command', return_value=b''), \
                 patch.object(bundle, 'verify_source_metadata'), \
                 patch.object(bundle.subprocess, 'run', side_effect=fake_download):
                with self.assertRaisesRegex(ValueError, 'Pinned Android Reproducible Release Verify run 901'):
                    bundle.fetch(args_pinned_bad)
            self.assertFalse(pinned_bad_dir.exists())

            # An empty --expected-repro-run-id fails closed rather than falling back to listing runs.
            args_empty_repro = SimpleNamespace(
                run_id='12345', manifest_sha256=digest_a1, version=VERSION, tag='',
                expected_source=SOURCE, expected_repro_run_id='', require_repro=True, directory=root / 'out-empty-repro',
            )
            with self.assertRaisesRegex(ValueError, 'Invalid expected reproduction run ID'):
                bundle.fetch(args_empty_repro)

    def test_artifact_archive_cannot_escape_destination(self):
        for name in ('../escape.apk', '/escape.apk', 'nested/file.apk'):
            with self.subTest(name=name), tempfile.TemporaryDirectory() as directory:
                archive = io.BytesIO()
                with zipfile.ZipFile(archive, 'w') as z:
                    z.writestr(name, b'payload')
                archive.seek(0)
                with self.assertRaisesRegex(ValueError, 'top-level'):
                    bundle.extract_flat_archive(archive, Path(directory))


class PublicationGuardTests(unittest.TestCase):
    def test_publication_refuses_local_wrong_workflow_branch_or_confirmation(self):
        cases = [dict(), dict(GITHUB_ACTIONS='true', GITHUB_REF='refs/heads/master', GITHUB_WORKFLOW='Android Production Build'),
                 dict(GITHUB_ACTIONS='true', GITHUB_REF='refs/heads/feature', GITHUB_WORKFLOW='Android Zapstore - PUBLIC Publication'),
                 dict(GITHUB_ACTIONS='true', GITHUB_REF='refs/heads/master', GITHUB_WORKFLOW='Android Zapstore - PUBLIC Publication',
                      EXPECTED_VERSION=VERSION, CONFIRMATION='PUBLISH ZAPSTORE 2026.9.8')]
        for values in cases:
            with self.subTest(values=values):
                env = {k: v for k, v in os.environ.items() if not k.startswith(('GITHUB_', 'SIGN_WITH', 'BUNKER_', 'CONFIRMATION', 'EXPECTED_VERSION'))}
                env.update(values)
                result = subprocess.run(['bash', str(ROOT / 'scripts/publish-zapstore.sh'), '/must-not-execute'],
                                        capture_output=True, text=True, env=env)
                self.assertNotEqual(result.returncode, 0)
                self.assertNotIn('No such file', result.stderr)
                self.assertIn('error:', result.stderr)

    def test_skip_build_option_cannot_stamp_stale_artifacts(self):
        result = subprocess.run(['bash', str(ROOT / 'scripts/prepare-production-release.sh'), '--skip-build'],
                                capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('unknown argument: --skip-build', result.stderr)


class PublisherPolicyTests(unittest.TestCase):
    def test_publisher_npub_is_derived_from_single_hex_pin(self):
        self.assertEqual(publisher.publisher_npub(bundle.properties()['ZAPSTORE_PUBLISHER_PUBKEY']),
                         'npub1whtn0s68y3cs98zysa4nxrfzss5g5snhndv35tk5m2sudsr7ltms48r3ec')
        for invalid in ('', 'a' * 63, 'A' * 64, 'private-auth-url'):
            with self.assertRaises(ValueError):
                publisher.publisher_npub(invalid)

    def test_stable_v2_error_codes_are_retained_without_free_text(self):
        for code in ('invalid_arguments', 'apk_not_checked', 'apk_selection_required', 'source_failed',
                     'no_apk', 'too_many_candidates', 'publish_failed', 'signer_unavailable'):
            self.assertEqual(publisher.error_code(dict(error=dict(code=code, detail='private-auth-url'))), code)
        self.assertEqual(publisher.error_code(dict(error=dict(code='private-auth-url'))), 'unclassified_failure')
        self.assertEqual(publisher.error_code(dict(error=dict(code='invalid_config'))), 'unclassified_failure')


def starts_without_one_processor(files):
    """List each start of ZSP, or of a Go tool with a go-nostr signer client, that does not set GOMAXPROCS=1.

    `files` maps paths to text. The setting goes in front of the command in a script or workflow, or into the
    environment that Go or Python passes to ZSP together with SIGN_WITH.
    """
    files = {name: re.sub(r'(?m)^\s*(#|//).*$', '', text) for name, text in files.items()}
    clients = {Path(name).name for name, text in files.items() if name.endswith('.go') and 'nip46"' in text
               and re.search(r'\.(ConnectBunker|NewBunker)\(', text)}
    wrappers = {Path(name).name for name, text in files.items()
                if name.endswith(('.go', '.py')) and 'SIGN_WITH=' in text}
    problems = [name for name, text in files.items() if Path(name).name in wrappers
                and text.count('SIGN_WITH=') > len(re.findall('"GOMAXPROCS=1"|GOMAXPROCS="1"', text))]
    # A shell script that hands ZSP to one of those programs may receive ZSP itself.
    wrappers |= {Path(name).name for name, text in files.items()
                 if name.endswith('.sh') and any(wrapper in text for wrapper in wrappers)}
    started = set()
    for name, text in files.items():
        if name.endswith(('.go', '.py')):
            continue
        programs = {}
        for line in text.replace('\\\n', ' ').replace('"', '').splitlines():
            client = next((tool for tool in clients if tool in line), None)
            if installed := re.search(r'install-zsp\.sh (\S+)', line):
                programs[installed[1]] = 'zsp'
                continue
            if client and (built := re.search(r'go build .*-o (\S+)|build-zsp-go-tool\.sh \S+ (\S+)', line)):
                if (output := built[1] or built[2]) != '/dev/null':
                    programs[output] = client
                continue
            starts = {program: tool for program, tool in programs.items()
                      if re.search(re.escape(program) + r'(?![\w./-])', line)}
            if client and 'go run' in line:
                starts['go run'] = client
            if re.match(r'\s*(- )?(run: *)?(\w+=\S* +)*zsp ', line):
                starts['zsp '] = 'zsp'
            started |= set(starts.values())
            wrapped = set(starts.values()) == {'zsp'} and any(wrapper in line for wrapper in wrappers)
            if starts and not wrapped and not re.search(r'\bGOMAXPROCS=1 ', line[:min(map(line.find, starts))]):
                problems.append(f'{name}: {line.strip()}')
    return problems + [f'{client}: no start found' for client in sorted(clients - started)]


class ZapstoreIntegrationTests(unittest.TestCase):
    def publication_fixture(self, root, signer_matches=True, zsp_body='', readback_body='', producer_version=None):
        (root / 'scripts').mkdir()
        (root / 'config').mkdir()
        (root / 'app').mkdir()
        for name in ('publish-zapstore.sh', 'zapstore_publish.py', 'release_bundle.py', 'release-properties.sh'):
            (root / 'scripts' / name).write_bytes((ROOT / 'scripts' / name).read_bytes())
        (root / 'config/android-release.properties').write_bytes((ROOT / 'config/android-release.properties').read_bytes())
        policy = bundle.properties()
        (root / 'app/build.gradle.kts').write_text(
            f'applicationId = "{policy["APPLICATION_ID"]}"\nversionName = "{VERSION}"\nversionCode = 13\n')
        notes_name = 'fastlane/metadata/android/en-US/changelogs/13.txt'
        notes = root / notes_name
        notes.parent.mkdir(parents=True)
        notes.write_text('Release notes')
        (root / 'zapstore.yaml').write_text('release_source: ./build/production-release/*.apk\n')
        def git(*args):
            return subprocess.check_output(['git', *args], cwd=root, stderr=subprocess.DEVNULL).decode().strip()
        if producer_version:
            p = root / 'config/android-release.properties'
            p.write_text(p.read_text().replace('ZSP_VERSION='+policy['ZSP_VERSION'], 'ZSP_VERSION='+producer_version))
        git('init')
        git('add', '.')
        git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid', 'commit', '-m', 'Fixture')
        source = git('rev-parse', 'HEAD')
        (root / 'config/android-release.properties').write_bytes((ROOT / 'config/android-release.properties').read_bytes())
        git('remote', 'add', 'origin', str(root))
        out = root / 'build/production-release'
        out.mkdir(parents=True)
        for name in (f'whitenoise-android-{VERSION}-arm64-v8a.apk', f'whitenoise-android-{VERSION}-play.aab',
                     f'mapping-{VERSION}-play.txt', f'mapping-{VERSION}-zapstore.txt'):
            (out / name).write_bytes(b'synthetic fixture, never a real artifact')
        (out / 'release-notes-en-US.txt').write_text('Release notes')
        with zipfile.ZipFile(out / f'store-assets-{VERSION}.zip', 'w') as z:
            for name in (notes_name, 'zapstore.yaml'):
                z.write(root / name, name)
        manifest = dict(schemaVersion=2, sourceCommit=source, versionName=VERSION, versionCode=13,
                        buildRunId=RUN_ID, buildRunAttempt='1', worktreeDirty=False,
                        productionRuntimeConfigurationComplete=True, missingProductionRuntimeConfiguration=[],
                        applicationId=policy['APPLICATION_ID'], appSigningCertificateSha256=policy['APP_SIGNING_SHA256'],
                        playUploadCertificateSha256=policy['PLAY_UPLOAD_SHA256'], zspVersion=producer_version or policy['ZSP_VERSION'],
                        files={f.name: {'bytes': f.stat().st_size, 'sha256': bundle.sha256(f)} for f in out.iterdir()})
        (out / 'release-manifest.json').write_text(json.dumps(manifest))
        digest = bundle.sha256(out / 'release-manifest.json')
        (out / 'checksums-sha256.txt').write_text(''.join(
            f'{bundle.sha256(out / name)}  ./{name}\n' for name in sorted(set(manifest['files']) | {'release-manifest.json'})))
        npub = 'npub1whtn0s68y3cs98zysa4nxrfzss5g5snhndv35tk5m2sudsr7ltms48r3ec'
        check = dict(ok=True, operation='check', signer=npub if signer_matches else 'npub1wrong', authorized=True,
                     proof=dict(owner=npub, expires_at='2099-01-01T00:00:00Z'), published_version_code=12,
                     apk=dict(app_id=policy['APPLICATION_ID'], version_name=VERSION, version_code=13,
                              certificate_hash=policy['APP_SIGNING_SHA256'],
                              hash=manifest['files'][f'whitenoise-android-{VERSION}-arm64-v8a.apk']['sha256']))
        fake = root / 'fake-zsp'
        fake.write_text('#!/usr/bin/env python3\nimport json,os,sys,time\n'
                        f'with open({str(root / "calls")!r}, "a") as log: log.write(" ".join(sys.argv[1:])+"\\n")\n'
                        'mode = "check" if "check" in sys.argv else "publish"\n'
                        f'document = {check!r} if mode == "check" else '
                        f'dict(ok=True, operation="publish", id="d"*64, status="pending", app_id={policy["APPLICATION_ID"]!r}, version_name={VERSION!r}, version_code=13)\n'
                        f'{zsp_body}\n'
                        'print(json.dumps(document))\n')
        fake.chmod(0o755)
        readback = root / 'fake-readback'
        readback.write_text('#!/usr/bin/env python3\nimport os,sys,json\n'
                            f'with open({str(root / "calls")!r}, "a") as log: log.write("readback "+" ".join(sys.argv[1:])+"\\n")\n'
                            'mode = sys.argv[1]\n'
                            f'{readback_body}\n'
                            'print(json.dumps(dict(App="a"*64,Release="d"*64,Asset="b"*64,URL="https://cdn.zapstore.dev/fixture.apk")))\n')
        readback.chmod(0o755)
        default_repro = [dict(
            id=777,
            path='.github/workflows/android-repro-verify.yml',
            conclusion='success',
            head_sha=source,
            repository={'full_name': 'marmot-protocol/whitenoise-android'},
            head_repository={'full_name': 'marmot-protocol/whitenoise-android'},
            event='push',
        )]
        gh = root / 'gh'
        gh.write_text('#!/usr/bin/env python3\nimport os,sys,json\n'
                      'joined = " ".join(sys.argv)\n'
                      'if "android-repro-verify.yml/runs" in joined:\n'
                      '    if os.environ.get("REPRO_API_FAIL") == "true":\n'
                      '        print("error: GitHub API unavailable", file=sys.stderr)\n'
                      '        sys.exit(1)\n'
                      f'    runs = json.loads(os.environ.get("REPRO_RUNS_JSON", {json.dumps(default_repro)!r}))\n'
                      '    print(json.dumps(dict(workflow_runs=runs)))\n'
                      'elif os.environ.get("PRIOR_INTENT") != "true": print("[]")\n'
                      'elif "--paginate" in sys.argv: print(json.dumps([dict(artifacts=[dict(name="zapstore-submission-intent-"+os.environ["EXPECTED_VERSION"],workflow_run=dict(id=122))])]))\n'
                      'else: print(json.dumps(dict(path=".github/workflows/android-zapstore-publish.yml",head_branch="master")))\n')
        gh.chmod(0o755)
        env = {**os.environ, 'PYTHONDONTWRITEBYTECODE': '1', 'GITHUB_ACTIONS': 'true',
               'GITHUB_REF': 'refs/heads/master', 'GITHUB_WORKFLOW': 'Android Zapstore - PUBLIC Publication',
               'EXPECTED_VERSION': VERSION, 'CONFIRMATION': f'PUBLISH ZAPSTORE {VERSION}',
               'MANIFEST_SHA256': digest, 'SIGN_WITH': 'bunker://' + 'b' * 64,
               'BUNKER_CLIENT_KEY': 'c' * 64, 'ZSP_CALL_LOG': str(root / 'calls'),
               'PATH': str(root)+os.pathsep+os.environ['PATH'], 'GITHUB_RUN_ATTEMPT':'1',
               'GITHUB_RUN_ID':'123', 'ZSP_INTENT_RECORDED':'true',
               'ZSP_PREFLIGHT_TIMEOUT_SECONDS': '1', 'ZSP_PUBLISH_TIMEOUT_SECONDS': '1', 'ZSP_READBACK_TIMEOUT_SECONDS':'1',
               # The publisher appends to these runner files; keep its synthetic release messages in
               # the fixture so a CI run never shows them as release evidence (#3725).
               'GITHUB_STEP_SUMMARY': str(root / 'step-summary.md'), 'GITHUB_OUTPUT': str(root / 'github-output')}
        def publish(**overrides):
            fixture_env = {**env, **overrides}
            results = []
            for phase in ('prepare','publish'):
                result = subprocess.run(['bash', str(root / 'scripts/publish-zapstore.sh'), str(fake), str(readback), phase],
                                        env=fixture_env, capture_output=True, text=True, timeout=20)
                results.append(result)
                if result.returncode: break
            result.stdout = ''.join(r.stdout for r in results)
            result.stderr = ''.join(r.stderr for r in results)
            calls = (root / 'calls').read_text().splitlines() if (root / 'calls').exists() else []
            return result, calls
        return publish

    def run_with_parent_runner_files(self, readback_body='', **overrides):
        """Runs one fixture publication with sentinel parent runner files; returns (result, root, parent files)."""
        parent = Path(tempfile.mkdtemp())
        root = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, parent, True)
        self.addCleanup(shutil.rmtree, root, True)
        summary = parent / 'summary.md'
        output = parent / 'output'
        summary.write_text('parent summary\n')
        output.write_text('parent=output\n')
        with patch.dict(os.environ, GITHUB_STEP_SUMMARY=str(summary), GITHUB_OUTPUT=str(output)):
            result, _ = self.publication_fixture(root, readback_body=readback_body)(**overrides)
        return result, root, summary, output

    def assert_parent_runner_files_untouched(self, summary, output):
        """The runner's own summary and output files keep exactly their sentinel contents."""
        self.assertEqual(summary.read_text(), 'parent summary\n')
        self.assertEqual(output.read_text(), 'parent=output\n')

    def test_fixture_runner_files_stay_inside_the_fixture(self):
        """A successful fixture publication leaves the parent runner's summary and output files untouched."""
        result, root, summary, output = self.run_with_parent_runner_files()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assert_parent_runner_files_untouched(summary, output)
        self.assertIn('verified public', (root / 'step-summary.md').read_text())
        self.assertIn('submit=true', (root / 'github-output').read_text())

    def test_verification_only_fixture_writes_submit_false_inside_the_fixture(self):
        """A verification-only fixture run records submit=false only in its own output file."""
        result, root, summary, output = self.run_with_parent_runner_files(VERIFY_ONLY='true')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assert_parent_runner_files_untouched(summary, output)
        self.assertIn('submit=false', (root / 'github-output').read_text())

    def test_failed_readback_fixture_writes_nothing_outside_the_fixture(self):
        """A fixture run whose readback fails claims no success and touches no parent runner file."""
        body = 'if mode == "verify": print("error: CDN blob size differs", file=sys.stderr); sys.exit(1)'
        result, root, summary, output = self.run_with_parent_runner_files(readback_body=body, VERIFY_ONLY='true')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('CDN blob size differs', result.stderr)
        self.assertIn('submit=false', (root / 'github-output').read_text())
        self.assert_parent_runner_files_untouched(summary, output)
        fixture_summary = root / 'step-summary.md'
        self.assertFalse(fixture_summary.exists() and 'verified public' in fixture_summary.read_text())

    def test_v2_pending_submission_is_verified_once_after_matching_preflight(self):
        for matches in (False, True):
            with self.subTest(matches=matches), tempfile.TemporaryDirectory() as directory:
                result,calls=self.publication_fixture(Path(directory),matches)()
                self.assertIn('--json check',calls[0])
                if matches:
                    self.assertEqual(result.returncode,0,result.stderr)
                    self.assertEqual(len(calls),4)
                    self.assertIn('--json publish',calls[2])
                    self.assertIn('--apk-hash',calls[2])
                    self.assertIn('--no-compress',calls[2])
                    self.assertNotIn('--offline',calls[2])
                    self.assertNotIn('--skip-certificate-linking',calls[2])
                    self.assertIn('-release-id '+ 'd'*64,calls[3])
                    self.assertIn('-apk-bytes',calls[3])
                    self.assertIn('verified public',result.stdout)
                else:
                    self.assertNotEqual(result.returncode,0)
                    self.assertEqual(len(calls),1)
                    self.assertIn('signer differs',result.stderr)

    def test_every_bunker_signing_call_runs_on_one_processor(self):
        """ZSP's check and publish both get GOMAXPROCS=1, whatever the runner sets."""
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / 'processors'
            body = (f'with open({str(log)!r}, "a") as out: '
                    'out.write(f"{mode} {os.environ.get(\'GOMAXPROCS\')} {\'SIGN_WITH\' in os.environ}\\n")')
            result, _ = self.publication_fixture(Path(directory), zsp_body=body)(GOMAXPROCS='8')
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(['check 1 True', 'publish 1 True'], log.read_text().splitlines())

    def test_every_zsp_and_signer_client_start_gets_one_processor(self):
        """No script or workflow starts ZSP or a Go signer client without GOMAXPROCS=1, today or later."""
        paths = [*ROOT.glob('scripts/**/*'), *ROOT.glob('.github/**/*.yml'), ROOT / 'justfile']
        files = {str(path.relative_to(ROOT)): path.read_text() for path in paths
                 if path.suffix in ('.sh', '.go', '.py', '.yml', '') and path.is_file()
                 and not path.name.startswith('test_') and not path.name.endswith('_test.go')}
        self.assertEqual([], starts_without_one_processor(files))
        covered = [name for name, text in files.items() if re.search('GOMAXPROCS="?1', text)]
        self.assertTrue(covered)
        for name in covered:
            with self.subTest(removed_from=name):
                without = files | {name: re.sub('GOMAXPROCS(="?1)', r'OTHER\1', files[name])}
                self.assertTrue(starts_without_one_processor(without))
        tool = {'scripts/new.go': 'import "example/nip46"\nnip46.ConnectBunker(ctx)'}
        build = 'bash scripts/build-zsp-go-tool.sh scripts/new.go "$out/new"\n'
        install = 'bash scripts/install-zsp.sh "$out/zsp"\n'
        for new, accepted in [
            (tool, False),
            (tool | {'scripts/new.sh': build + '"$out/new" relay'}, False),
            (tool | {'scripts/new.sh': build + 'GOMAXPROCS=1 "$out/new" relay'}, True),
            (tool | {'scripts/new.sh': 'go run scripts/new.go relay'}, False),
            ({'scripts/new.sh': install + 'timeout 60 "$out/zsp" publish'}, False),
            ({'scripts/new.sh': install + 'GOMAXPROCS=1 "$out/zsp" publish'}, True),
            ({'scripts/new.sh': '# like rehearse-zsp.go\n"$1" publish',
              'justfile': install + 'bash scripts/new.sh "$out/zsp"'}, False),
            ({'.github/workflows/new.yml': '        run: zsp publish'}, False),
            ({'scripts/new.go': 'cmd.Env = []string{"SIGN_WITH=" + bunker}'}, False),
            ({'scripts/new.py': 'env.update(SIGN_WITH=bunker)'}, False),
        ]:
            with self.subTest(new=new):
                self.assertEqual(accepted, not starts_without_one_processor(files | new))

    def test_proof_and_candidate_failures_stop_before_public_writes(self):
        for body in [
            'if mode == "check": document["proof"] = None',
            'if mode == "check": document["authorized"] = False',
            'if mode == "check": document["proof"]["expires_at"] = "2000-01-01T00:00:00Z"',
            'if mode == "check": document["apk"]["hash"] = "0"*64',
            'if mode == "check": document["published_version_code"] = 14',
            'if mode == "check": document["next_step"] = {"requires_human":True}',
            'if mode == "check": time.sleep(10)',
        ]:
            with self.subTest(body=body), tempfile.TemporaryDirectory() as directory:
                result,calls=self.publication_fixture(Path(directory),zsp_body=body)()
                self.assertNotEqual(result.returncode,0)
                self.assertEqual(len(calls),1)

    def test_intent_must_be_retained_before_submission(self):
        with tempfile.TemporaryDirectory() as directory:
            result,calls=self.publication_fixture(Path(directory))(ZSP_INTENT_RECORDED='false')
            self.assertNotEqual(result.returncode,0)
            self.assertFalse(any('--json publish' in call for call in calls))

    def test_preflight_stderr_errors_keep_only_the_allowlisted_code(self):
        for code in ('proof_required', 'signer_unavailable', 'rate_limited'):
            with self.subTest(code=code), tempfile.TemporaryDirectory() as directory:
                body = (f'if mode == "check": print(json.dumps(dict(ok=False, operation="check", '
                        f'error=dict(code={code!r}, summary="private-auth-url", detail="private-auth-url"))), '
                        'file=sys.stderr); sys.exit(1)')
                result,calls=self.publication_fixture(Path(directory),zsp_body=body)()
                self.assertNotEqual(result.returncode,0)
                self.assertIn('ZSP read-only preflight failed: '+code,result.stderr)
                self.assertNotIn('private-auth-url',result.stdout+result.stderr)
                self.assertEqual(len(calls),1)
                self.assertIn('--json check',calls[0])

    def test_timeout_rejection_and_pending_timeout_never_resubmit(self):
        for body in ['', 'if mode == "publish": time.sleep(10)',
                     'if mode == "publish": document = dict(ok=False,operation="publish",error=dict(code="publish_rejected",detail="private-auth-url-secret")); print(json.dumps(document),file=sys.stderr); sys.exit(1)']:
            with self.subTest(body=body), tempfile.TemporaryDirectory() as directory:
                root=Path(directory)
                result,calls=self.publication_fixture(root,zsp_body=body,readback_body='if mode == "verify": sys.exit(1)')()
                self.assertNotEqual(result.returncode,0)
                self.assertEqual(sum('--json publish' in call for call in calls),1)
                self.assertIn('No automatic resubmission',result.stderr)
                receipt=(root/'build/zapstore-publication/receipt.json').read_text()
                self.assertNotIn('private-auth',result.stdout+result.stderr+receipt)
                self.assertNotIn('bunker://',receipt)
                self.assertIn('submission_unknown' if body else 'pending',receipt)
                if 'publish_rejected' in body:
                    self.assertEqual(json.loads(receipt)['error_code'],'publish_rejected')

    def test_relay_notices_do_not_hide_stderr_error_envelopes(self):
        for mode,code in (('check','signer_unavailable'),('publish','publish_rejected')):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as directory:
                root=Path(directory)
                body = (f'if mode == {mode!r}:\n'
                        '    print("NOTICE from wss://private-auth-url: pairing failed",file=sys.stderr)\n'
                        f'    print(json.dumps(dict(ok=False,operation={mode!r},error=dict(code={code!r},detail="private-auth-url"),result=dict(id="d"*64,status="partial"))),file=sys.stderr)\n'
                        '    print("NOTICE from wss://private-auth-url: disconnect",file=sys.stderr)\n'
                        '    print(json.dumps(dict(ok=False,operation="unrelated",error=dict(code="private-auth-url"))),file=sys.stderr)\n'
                        '    sys.exit(1)')
                result,calls=self.publication_fixture(root,zsp_body=body,readback_body='if mode == "verify": sys.exit(1)')()
                self.assertNotEqual(result.returncode,0)
                receipt=(root/'build/zapstore-publication/receipt.json').read_text()
                self.assertNotIn('private-auth-url',result.stdout+result.stderr+receipt)
                self.assertEqual(sum('--json publish' in call for call in calls),int(mode=='publish'))
                if mode=='check':
                    self.assertIn('ZSP read-only preflight failed: '+code,result.stderr)
                    self.assertEqual(len(calls),1)
                else:
                    self.assertEqual(json.loads(receipt)['error_code'],code)
                    self.assertEqual(json.loads(receipt)['release_id'],'d'*64)
                    self.assertIn('-release-id '+'d'*64,calls[-1])

    def test_partial_result_from_stderr_retains_release_id_without_retry(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory)
            body = ('if mode == "publish": print(json.dumps(dict(ok=False, operation="publish", '
                    'error=dict(code="publish_rejected",detail="private-auth-url"), '
                    'result=dict(id="d"*64,status="partial"))),file=sys.stderr); sys.exit(1)')
            result,calls=self.publication_fixture(root,zsp_body=body,readback_body='if mode == "verify": sys.exit(1)')()
            self.assertNotEqual(result.returncode,0)
            receipt=json.loads((root/'build/zapstore-publication/receipt.json').read_text())
            self.assertEqual(receipt['error_code'],'publish_rejected')
            self.assertEqual(receipt['release_id'],'d'*64)
            self.assertIn('-release-id '+'d'*64,calls[-1])
            self.assertEqual(sum('--json publish' in call for call in calls),1)
            self.assertNotIn('private-auth-url',result.stdout+result.stderr+json.dumps(receipt))

    def test_readback_failure_exposes_public_reason(self):
        with tempfile.TemporaryDirectory() as directory:
            body = 'if mode == "verify": print("error: CDN blob size differs from reviewed APK", file=sys.stderr); sys.exit(1)'
            result,calls=self.publication_fixture(Path(directory),readback_body=body)(VERIFY_ONLY='true')
            self.assertNotEqual(result.returncode,0)
            self.assertIn('CDN blob size differs',result.stderr)
            self.assertFalse(any('--json publish' in call for call in calls))

    def test_existing_public_candidate_is_only_verified(self):
        for overrides in (dict(), dict(REPRO_RUNS_JSON='[]'), dict(REPRO_API_FAIL='true')):
            with self.subTest(overrides=overrides), tempfile.TemporaryDirectory() as directory:
                result, calls = self.publication_fixture(
                    Path(directory),
                    zsp_body='if mode == "check": document["published_version_code"] = 13',
                )(**overrides)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(len(calls), 2)
                self.assertIn('--json check', calls[0])
                self.assertIn('readback verify', calls[1])
                self.assertFalse(any('--json publish' in call for call in calls))

    def test_reruns_and_explicit_verification_cannot_publish(self):
        for override in [dict(GITHUB_RUN_ATTEMPT='2'),dict(VERIFY_ONLY='true'),dict(PRIOR_INTENT='true')]:
            with tempfile.TemporaryDirectory() as directory:
                result,calls=self.publication_fixture(Path(directory))(**override)
                self.assertEqual(result.returncode,0,result.stderr)
                self.assertEqual(len(calls),1)
                self.assertIn('readback verify',calls[0])

    def test_immutable_v1_candidate_can_use_v2_publisher(self):
        with tempfile.TemporaryDirectory() as directory:
            result,calls=self.publication_fixture(Path(directory),producer_version='0.4.17')()
            self.assertEqual(result.returncode,0,result.stderr)
            self.assertEqual(sum('--json publish' in call for call in calls),1)

    def test_existing_partial_or_unknown_release_blocks_submission(self):
        for code in (1,3):
            with tempfile.TemporaryDirectory() as directory:
                result,calls=self.publication_fixture(Path(directory),readback_body=f'if mode == "absent": sys.exit({code})')()
                self.assertNotEqual(result.returncode,0)
                self.assertFalse(any('--json publish' in call for call in calls))

    def test_zapstore_submission_requires_passing_exact_commit_repro_while_preserving_reconciliation(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            publish = self.publication_fixture(root)
            source = json.loads((root / 'build/production-release/release-manifest.json').read_text())['sourceCommit']
            base_run = dict(
                id=777,
                path='.github/workflows/android-repro-verify.yml',
                conclusion='success',
                head_sha=source,
                repository={'full_name': 'marmot-protocol/whitenoise-android'},
                head_repository={'full_name': 'marmot-protocol/whitenoise-android'},
                event='push',
            )
            bad_cases = [
                ('missing', lambda _source: []),
                ('failed', lambda sub_source: [{**base_run, 'head_sha': sub_source, 'conclusion': 'failure'}]),
                ('wrong_commit', lambda _source: [{**base_run, 'head_sha': '0' * 40}]),
                ('pull_request', lambda sub_source: [{**base_run, 'head_sha': sub_source, 'event': 'pull_request'}]),
                ('merge_group', lambda sub_source: [{**base_run, 'head_sha': sub_source, 'event': 'merge_group'}]),
                ('schedule', lambda sub_source: [{**base_run, 'head_sha': sub_source, 'event': 'schedule'}]),
            ]
            for label, build_runs in bad_cases:
                with self.subTest(rejected=label), tempfile.TemporaryDirectory() as sub:
                    sub_path = Path(sub)
                    publish_sub = self.publication_fixture(sub_path)
                    sub_source = json.loads(
                        (sub_path / 'build/production-release/release-manifest.json').read_text()
                    )['sourceCommit']
                    result, calls = publish_sub(REPRO_RUNS_JSON=json.dumps(build_runs(sub_source)))
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn('Reproducible Release Verify', result.stderr)
                    self.assertFalse(any('--json publish' in call for call in calls))
                    self.assertFalse((sub_path / 'build/zapstore-publication/intent.json').exists())

            # Verification-only reconciliation must still succeed without a repro run (including API outage).
            for override in (
                dict(VERIFY_ONLY='true', REPRO_RUNS_JSON='[]'),
                dict(GITHUB_RUN_ATTEMPT='2', REPRO_RUNS_JSON='[]'),
                dict(GITHUB_RUN_ATTEMPT='2', REPRO_API_FAIL='true'),
                dict(PRIOR_INTENT='true', VERIFY_ONLY='false', REPRO_RUNS_JSON='[]'),
                dict(PRIOR_INTENT='true', VERIFY_ONLY='false', REPRO_API_FAIL='true'),
            ):
                with self.subTest(reconcile=override), tempfile.TemporaryDirectory() as sub:
                    result, calls = self.publication_fixture(Path(sub))(**override)
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertEqual(len(calls), 1)
                    self.assertIn('readback verify', calls[0])

            # Passing exact-commit repro succeeds and records repro_run_id in intent and receipt.
            result, calls = publish(REPRO_RUNS_JSON=json.dumps([base_run]))
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(sum('--json publish' in call for call in calls), 1)
            intent = json.loads((root / 'build/zapstore-publication/intent.json').read_text())
            receipt = json.loads((root / 'build/zapstore-publication/receipt.json').read_text())
            self.assertEqual(intent['repro_run_id'], '777')
            self.assertEqual(receipt['repro_run_id'], '777')

    def test_zapstore_repro_lookup_runs_before_intent_and_publish_validates_recorded_evidence(self):
        # 1. A GitHub repro lookup failure during prepare must abort before writing intent.json or submit=true.
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            result, calls = self.publication_fixture(root)(REPRO_API_FAIL='true')
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse(any('--json publish' in call for call in calls))
            self.assertFalse((root / 'build/zapstore-publication/intent.json').exists())
            output_path = root / 'github-output'
            self.assertFalse(output_path.exists() and 'submit=true' in output_path.read_text())

        # 2. Once prepare succeeds and intent is retained, a GitHub API outage during publish must not strand intent.
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.publication_fixture(root)
            manifest = json.loads((root / 'build/production-release/release-manifest.json').read_text())
            digest = bundle.sha256(root / 'build/production-release/release-manifest.json')
            env = {
                **os.environ,
                'PYTHONDONTWRITEBYTECODE': '1',
                'GITHUB_ACTIONS': 'true',
                'GITHUB_REF': 'refs/heads/master',
                'GITHUB_WORKFLOW': 'Android Zapstore - PUBLIC Publication',
                'EXPECTED_VERSION': VERSION,
                'CONFIRMATION': f'PUBLISH ZAPSTORE {VERSION}',
                'MANIFEST_SHA256': digest,
                'SIGN_WITH': 'bunker://' + 'b' * 64,
                'BUNKER_CLIENT_KEY': 'c' * 64,
                'PATH': str(root) + os.pathsep + os.environ['PATH'],
                'GITHUB_RUN_ATTEMPT': '1',
                'GITHUB_RUN_ID': '123',
                'ZSP_INTENT_RECORDED': 'true',
                'ZSP_PREFLIGHT_TIMEOUT_SECONDS': '1',
                'ZSP_PUBLISH_TIMEOUT_SECONDS': '1',
                'ZSP_READBACK_TIMEOUT_SECONDS': '1',
                'GITHUB_STEP_SUMMARY': str(root / 'step-summary.md'),
                'GITHUB_OUTPUT': str(root / 'github-output'),
            }
            prepare = subprocess.run(
                ['bash', str(root / 'scripts/publish-zapstore.sh'), str(root / 'fake-zsp'), str(root / 'fake-readback'), 'prepare'],
                env=env, capture_output=True, text=True, timeout=20,
            )
            self.assertEqual(prepare.returncode, 0, prepare.stderr)
            self.assertIn('submit=true', (root / 'github-output').read_text())

            publish_step = subprocess.run(
                ['bash', str(root / 'scripts/publish-zapstore.sh'), str(root / 'fake-zsp'), str(root / 'fake-readback'), 'publish'],
                env={**env, 'REPRO_API_FAIL': 'true'}, capture_output=True, text=True, timeout=20,
            )
            self.assertEqual(publish_step.returncode, 0, publish_step.stderr)
            receipt = json.loads((root / 'build/zapstore-publication/receipt.json').read_text())
            self.assertEqual(receipt['status'], 'verified_public')
            self.assertEqual(receipt['repro_run_id'], '777')

            # 3. Publish rejects tampered/mismatched recorded repro evidence in intent.json before calling zsp publish.
            intent_path = root / 'build/zapstore-publication/intent.json'
            good_intent = json.loads(intent_path.read_text())
            for label, bad_repro in (
                ('wrong_commit', {**good_intent['repro'], 'source_commit': '0' * 40}),
                ('ineligible_event', {**good_intent['repro'], 'event': 'pull_request'}),
                ('missing_repro', None),
            ):
                with self.subTest(tampered=label):
                    bad_intent = {**good_intent, 'repro': bad_repro}
                    intent_path.write_text(json.dumps(bad_intent))
                    calls_before = (root / 'calls').read_text().splitlines()
                    rejected = subprocess.run(
                        ['bash', str(root / 'scripts/publish-zapstore.sh'), str(root / 'fake-zsp'), str(root / 'fake-readback'), 'publish'],
                        env={**env, 'REPRO_API_FAIL': 'true'}, capture_output=True, text=True, timeout=20,
                    )
                    self.assertNotEqual(rejected.returncode, 0)
                    self.assertIn('Reproducible Release Verify', rejected.stderr)
                    self.assertEqual((root / 'calls').read_text().splitlines(), calls_before)
            self.assertEqual(good_intent['repro']['source_commit'], manifest['sourceCommit'])


class ApkCertificateOutputTests(unittest.TestCase):
    def test_numbered_and_sdk_range_signers_accept_only_the_pinned_identity(self):
        expected = 'a' * 64
        stamp = 'Source Stamp Signer certificate SHA-256 digest: ' + 'b' * 64
        numbered = f'Signer #1 certificate SHA-256 digest: {expected}'
        ranges = (f'Signer (minSdkVersion=33, maxSdkVersion=2147483647) certificate SHA-256 digest: {expected}\n'
                  f'Signer (minSdkVersion=28, maxSdkVersion=32) certificate SHA-256 digest: {expected}')
        dev = f'Signer (minSdkVersion=33 (dev release=true), maxSdkVersion=2147483647) certificate SHA-256 digest: {expected}'
        scheme = f'V2 Signer: certificate SHA-256 digest: {expected}'
        for output in (numbered, ranges, dev, scheme, numbered + '\n' + stamp):
            with self.subTest(output=output):
                self.assertEqual(apk_signature.verify_certificates(output, expected), expected)
        for output in ('', stamp, numbered.replace(expected, 'b' * 64),
                       ranges.replace(expected, 'b' * 64, 1),
                       numbered + '\nSigner #2 certificate SHA-256 digest: ' + 'b' * 64,
                       scheme.replace(expected, 'b' * 64),
                       scheme + '\nV3.1 Signer: certificate SHA-256 digest: ' + 'b' * 64,
                       numbered + '\nUnknown Signer certificate SHA-256 digest: ' + 'b' * 64,
                       numbered.replace(expected, 'invalid')):
            with self.subTest(output=output), self.assertRaises(ValueError):
                apk_signature.verify_certificates(output, expected)

    def test_runner_v2_output_distinguishes_certificate_from_public_key_digest(self):
        expected = 'e3ca27b35a14f3e67d0fa68c270c9a330539ac89930d89e6e5c05beba8f03b7a'
        output = ('Verifies\nVerified using v2 scheme (APK Signature Scheme v2): true\n'
                  'Number of signers: 1\n'
                  f'V2 Signer: certificate SHA-256 digest: {expected}\n'
                  'V2 Signer: key algorithm: RSA\nV2 Signer: key size (bits): 4096\n'
                  'V2 Signer: public key SHA-256 digest: b99ee1be64c78663ee09854acb45b205d3354983a2e904f980d07a9abe8b412d\n')
        self.assertEqual(apk_signature.verify_certificates(output, expected), expected)

    def test_invalid_signature_cannot_pass_with_matching_printed_certificate(self):
        expected = 'a' * 64
        result = SimpleNamespace(returncode=1, stderr='DOES NOT VERIFY',
                                 stdout=f'Signer #1 certificate SHA-256 digest: {expected}')
        with patch.object(apk_signature.subprocess, 'run', return_value=result) as run:
            with self.assertRaisesRegex(ValueError, 'signature verification failed'):
                apk_signature.verify('/sdk/apksigner', '/candidate with spaces.apk', expected)
            self.assertEqual(run.call_args.args[0],
                             ['/sdk/apksigner', 'verify', '--verbose', '--print-certs', '/candidate with spaces.apk'])


class KeystoreCertificateTests(unittest.TestCase):
    def test_certificate_identity_and_password_fail_closed(self):
        with tempfile.TemporaryDirectory() as directory:
            keystore = Path(directory) / 'fixture with spaces.p12'
            password = 'disposable-keystore-password'
            env = {**os.environ, 'RELEASE_FIXTURE_PASSWORD': password}
            subprocess.run(['keytool', '-genkeypair', '-alias', 'fixture', '-keyalg', 'RSA',
                            '-validity', '1', '-dname', 'CN=Disposable Certificate Test',
                            '-keystore', str(keystore), '-storepass:env', 'RELEASE_FIXTURE_PASSWORD'],
                           env=env, check=True, capture_output=True)
            certificate = subprocess.check_output(
                ['keytool', '-exportcert', '-alias', 'fixture', '-keystore', str(keystore),
                 '-storepass:env', 'RELEASE_FIXTURE_PASSWORD'], env=env)
            fingerprint = hashlib.sha256(certificate).hexdigest()
            for expected, supplied, success in [(fingerprint, password, True),
                                                ('0' * 64, password, False),
                                                (fingerprint, 'wrong-password', False),
                                                (fingerprint, '', False)]:
                with self.subTest(expected=expected, password_present=bool(supplied)):
                    result = subprocess.run(
                        ['bash', str(ROOT / 'scripts/verify-keystore-certificate.sh'),
                         str(keystore), 'fixture', 'RELEASE_FIXTURE_PASSWORD', expected],
                        env={**env, 'RELEASE_FIXTURE_PASSWORD': supplied},
                        text=True, capture_output=True)
                    self.assertEqual(result.returncode == 0, success, result.stderr)
                    self.assertNotIn(password, result.stdout + result.stderr)
                    if success:
                        self.assertIn(fingerprint, result.stdout)
                    elif expected != fingerprint:
                        self.assertIn(fingerprint, result.stderr)
                        self.assertIn(expected, result.stderr)


class BundleSignatureTests(unittest.TestCase):
    def test_signature_gate_rejects_unsigned_partial_tampered_and_wrong_identity(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            keystore = root / 'fixture.jks'
            def run(*args):
                return subprocess.check_output(args, stderr=subprocess.STDOUT)
            run('keytool', '-genkeypair', '-alias', 'fixture', '-keyalg', 'RSA', '-validity', '3650',
                '-dname', 'CN=Disposable Release Test', '-keystore', str(keystore),
                '-storepass', 'fixturepass', '-keypass', 'fixturepass')
            certificate = run('keytool', '-exportcert', '-alias', 'fixture', '-keystore', str(keystore),
                              '-storepass', 'fixturepass')
            fingerprint = hashlib.sha256(certificate).hexdigest()
            archive = root / 'candidate with spaces.aab'
            def verify(expected=fingerprint):
                return subprocess.run(['bash', str(ROOT / 'scripts/verify-play-bundle-signature.sh'),
                                       str(archive), expected], capture_output=True, text=True)
            with zipfile.ZipFile(archive, 'w') as z:
                z.writestr('payload.txt', 'original')
            self.assertNotEqual(verify().returncode, 0)
            run('jarsigner', '-keystore', str(keystore), '-storepass', 'fixturepass',
                '-keypass', 'fixturepass', str(archive), 'fixture')
            signed = archive.read_bytes()
            result = verify()
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), fingerprint)
            self.assertNotEqual(verify('0' * 64).returncode, 0)
            with zipfile.ZipFile(archive, 'a') as z:
                z.writestr('unsigned-extra.txt', 'extra')
            self.assertNotEqual(verify().returncode, 0)
            with zipfile.ZipFile(io.BytesIO(signed)) as original, zipfile.ZipFile(archive, 'w') as changed:
                for name in original.namelist():
                    changed.writestr(name, b'tampered' if name == 'payload.txt' else original.read(name))
            self.assertNotEqual(verify().returncode, 0)


class WorkflowBoundaryTests(unittest.TestCase):
    def test_release_ci_checks_the_verified_tag_even_after_master_advances(self):
        """A green tip cannot qualify a red tag, and an unflagged historical four-shard tag passes after master moves to six shards."""
        workflow = (ROOT / '.github/workflows/android-github-release.yml').read_text()
        verify = workflow.split('- name: Verify pushed tag commit', 1)[1].split('run: |\n', 1)[1].split('\n      - name:', 1)[0]
        check = workflow.split('- name: Require green Android CI for the tagged release commit', 1)[1]
        command = check.split('run: ', 1)[1].splitlines()[0]
        self.assertEqual(command, 'python3 scripts/require_green_android_ci.py master "$VERIFIED_TAG_COMMIT"')
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)

            def git(*args):
                """Run Git in the isolated fixture without relying on local signing settings."""
                return subprocess.check_output([
                    'git', '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid',
                    '-c', 'commit.gpgSign=false', '-c', 'tag.gpgSign=false', *args,
                ], cwd=root, text=True).strip()

            git('init', '-q', '-b', 'master')
            ci_workflow = root / '.github/workflows/android-ci.yml'
            ci_workflow.parent.mkdir(parents=True)
            ci_workflow.write_text("      ORG_GRADLE_PROJECT_ciTestShardCount: '4'\n        shard: [0, 1, 2, 3]\n")
            git('add', '.github/workflows/android-ci.yml')
            git('commit', '-m', 'release')
            tag = 'v2026.9.9'
            git('tag', '-a', tag, '-m', 'reviewed')
            tagged = git('rev-parse', 'HEAD')
            ci_workflow.write_text("      ORG_GRADLE_PROJECT_ciTestShardCount: '6'\n        shard: [0, 1, 2, 3, 4, 5]\n")
            git('add', '.github/workflows/android-ci.yml')
            git('commit', '-m', 'later')
            tip = git('rev-parse', 'HEAD')
            tip_tag = 'v2026.9.10'
            git('tag', '-a', tip_tag, '-m', 'six-shard release')
            git('update-ref', 'refs/remotes/origin/master', tip)
            # Copy current master's gate into the fixture checkout so the original unflagged command runs it directly.
            gate_copy = root / 'scripts/require_green_android_ci.py'
            gate_copy.parent.mkdir(parents=True)
            gate_copy.write_text((ROOT / 'scripts/require_green_android_ci.py').read_text())

            # Fake gh CLI serving one master push run with a configurable shard count for GREEN_SHA.
            stubs = root / 'bin'
            stubs.mkdir()
            (stubs / 'gh').write_text(
                f'#!{sys.executable}\n'
                'import json, os, sys\n'
                'path = sys.argv[-1]\n'
                'green = os.environ["GREEN"]\n'
                'shards = int(os.environ["GREEN_SHARDS"])\n'
                'if "workflow_runs" in path or "/runs?" in path:\n'
                '    runs = []\n'
                '    if f"head_sha={green}" in path:\n'
                '        runs.append({"id": 77, "run_attempt": 1, "event": "push", "head_branch": "master",\n'
                '                     "head_sha": green, "path": ".github/workflows/android-ci.yml",\n'
                '                     "updated_at": "2026-12-28T00:00:00Z", "status": "completed",\n'
                '                     "conclusion": "success",\n'
                '                     "repository": {"full_name": "marmot-protocol/whitenoise-android"},\n'
                '                     "head_repository": {"full_name": "marmot-protocol/whitenoise-android"}})\n'
                '    print(json.dumps([{"workflow_runs": runs}]))\n'
                'else:\n'
                '    jobs = [{"name": "Compile, test, ktlint, detekt, Android lint", "status": "completed", "conclusion": "success"}]\n'
                '    for flavor in ("Play", "Zapstore"):\n'
                '        for shard in range(shards):\n'
                '            jobs.append({"name": f"Unit tests and screenshots ({flavor}, shard {shard})",\n'
                '                         "status": "completed", "conclusion": "success"})\n'
                '    print(json.dumps([{"jobs": jobs}]))\n'
            )
            (stubs / 'gh').chmod(0o755)

            run_command = command.replace('python3 ', f'{sys.executable} ', 1)
            for case_tag, cases in (
                # Historical 4-shard ancestor tag passes unflagged with 4-shard evidence; green tip cannot qualify it.
                (tag, ((tagged, '4', 0), (tip, '6', 1))),
                # Six-shard tip tag passes with 6-shard evidence and rejects partial 4-shard evidence.
                (tip_tag, ((tip, '6', 0), (tip, '4', 1), (tagged, '4', 1))),
            ):
                output = root / f'env-{case_tag}'
                output.write_text('')
                env = dict(os.environ, TAG_NAME=case_tag, GITHUB_REF=f'refs/tags/{case_tag}',
                           GITHUB_SHA=git('rev-parse', case_tag), GITHUB_ENV=str(output),
                           PATH=f'{stubs}:{os.environ["PATH"]}')
                subprocess.run(['bash', '-c', verify], cwd=root, env=env, check=True)
                env.update(line.split('=', 1) for line in output.read_text().splitlines())
                for green, shards, expected in cases:
                    with self.subTest(tag=case_tag, green=green, shards=shards):
                        result = subprocess.run(
                            ['bash', '-c', run_command],
                            cwd=root,
                            env=dict(env, GREEN=green, GREEN_SHARDS=shards),
                            capture_output=True,
                            text=True,
                        )
                        self.assertEqual(result.returncode, expected, result.stderr)

    def test_hosted_release_leaves_live_promotion_validation_to_release_script(self):
        """Reject duplicate MDK API reads while keeping the early Stable pin check."""
        workflow = (ROOT / '.github/workflows/android-production-release.yml').read_text()
        before_signing, signing_step, bundle = workflow.partition('- name: Require production release secrets')
        self.assertTrue(signing_step)
        self.assertIn('run: python3 -B scripts/check_marmotkit_release_channel.py', before_signing)
        self.assertIn('run: ./scripts/prepare-production-release.sh ', bundle)
        self.assertNotIn('check_marmotkit_stable_promotion.py', workflow)

    def test_stable_marmotkit_gate_rejects_prerelease_or_mixed_coordinates(self):
        """The production pin must name one formal release and its exact Android archive."""
        current = ROOT / 'app/src/main/marmotkit/MARMOT_VERSION'
        stable = dict(line.split('=', 1) for line in current.read_text().splitlines()
                      if line.strip() and not line.lstrip().startswith('#'))
        release_root = 'https://github.com/marmot-protocol/mdk/releases/download'
        stable.update({
            'artifact-id': '0.19.0',
            'artifact-tag': 'marmotkit-v0.19.0',
            'archive-root': 'marmotkit-android-0.19.0',
            'artifact-url': release_root + '/marmotkit-v0.19.0/marmotkit-android-0.19.0.zip',
        })
        with tempfile.TemporaryDirectory() as directory:
            pin = Path(directory) / 'MARMOT_VERSION'
            for changes in (
                {},
                {'artifact-id': '0.20.0-rc.2', 'artifact-tag': 'marmotkit-v0.20.0-rc.2'},
                {'artifact-id': '0.20.0+build'},
                {'artifact-id': '0.020.0'},
                {'artifact-tag': 'marmotkit-snapshot-' + 'a' * 40},
                {'artifact-url': release_root + '/marmotkit-v0.20.0-rc.2/marmotkit-android-0.20.0-rc.2.zip'},
                {'archive-root': 'marmotkit-android-0.20.0-rc.2'},
            ):
                with self.subTest(changes=changes):
                    lock = {**stable, **changes}
                    pin.write_text(''.join(f'{key}={value}\n' for key, value in lock.items()))
                    result = subprocess.run(
                        [sys.executable, '-B', str(ROOT / 'scripts/check_marmotkit_release_channel.py'), str(pin)],
                        capture_output=True,
                        text=True,
                    )
                    self.assertEqual(result.returncode == 0, not changes, result.stderr)
                    if changes:
                        self.assertIn('Stable MarmotKit', result.stderr)

    def test_release_workflow_entrypoints_match_security_boundaries(self):
        expected = {
            'android-production-release.yml': ['push', 'workflow_dispatch'],
            'android-release-distribute.yml': ['workflow_dispatch'],
            'android-github-release.yml': ['push'],
            'android-zapstore-publish.yml': ['workflow_dispatch'],
        }
        for name, triggers in expected.items():
            with self.subTest(workflow=name):
                text = (ROOT / '.github/workflows' / name).read_text()
                trigger_block = text.split('\non:\n', 1)[1].split('\nconcurrency:', 1)[0]
                self.assertEqual(re.findall(r'^  ([a-z_]+):', trigger_block, re.MULTILINE), triggers)
                if name == 'android-production-release.yml':
                    self.assertIn('branches: [master]', trigger_block)
                elif name == 'android-github-release.yml':
                    self.assertIn("- 'v*'", trigger_block)
                    self.assertNotIn('branches:', trigger_block)

    def test_build_and_internal_distribution_cannot_reach_zapstore(self):
        """Build and internal distribution workflows have no path to Zapstore publishing."""
        build = (ROOT / '.github/workflows/android-production-release.yml').read_text()
        distribute = (ROOT / '.github/workflows/android-release-distribute.yml').read_text()
        github_release = (ROOT / '.github/workflows/android-github-release.yml').read_text()
        play_action = (ROOT / '.github/actions/upload-play-internal/action.yml').read_text()
        for text in (build, distribute, github_release, play_action):
            self.assertNotIn('zapstore-production', text)
            self.assertNotIn('SIGN_WITH', text)
            self.assertNotIn('publish-zapstore.sh', text)
        prepare_job, play_job = build.split('\n  play-internal:\n', 1)
        self.assertNotIn('upload-google-play', prepare_job)
        self.assertNotIn('upload-play-internal', prepare_job)
        self.assertNotIn('GOOGLE_PLAY_SERVICE_ACCOUNT_JSON', prepare_job)
        self.assertNotIn('gh release', prepare_job)
        self.assertIn('environment: google-play-internal', play_job)
        self.assertIn('group: google-play-internal-upload', play_job)
        self.assertNotIn('group: google-play-internal-upload', prepare_job)
        self.assertIn('rb.enforce_tag_pin(', play_job)
        self.assertIn('rb.verify_repro_passed(', play_job)
        self.assertIn('GH_TOKEN: ${{ github.token }}', play_job)
        before_distribute_play, distribute_play_job = distribute.split('\n  play-internal:\n', 1)
        _, resolve_play_job = before_distribute_play.split('\n  resolve-play-candidate:\n', 1)
        self.assertNotIn('environment:', resolve_play_job)
        self.assertIn('release_bundle.py resolve', resolve_play_job)
        self.assertIn('--require-repro', resolve_play_job)
        for out_name in ('source', 'version', 'build_run_id', 'manifest_sha256', 'repro_run_id'):
            self.assertIn(f'{out_name}: ${{{{ steps.pin.outputs.{out_name} }}}}', resolve_play_job)
        self.assertIn('needs: resolve-play-candidate', distribute_play_job)
        self.assertIn('environment: google-play-internal', distribute_play_job)
        self.assertIn('group: google-play-internal-upload', distribute_play_job)
        self.assertIn('needs.resolve-play-candidate.outputs.build_run_id', distribute_play_job)
        self.assertIn('needs.resolve-play-candidate.outputs.manifest_sha256', distribute_play_job)
        self.assertIn('needs.resolve-play-candidate.outputs.source', distribute_play_job)
        self.assertIn('needs.resolve-play-candidate.outputs.version', distribute_play_job)
        self.assertIn('needs.resolve-play-candidate.outputs.repro_run_id', distribute_play_job)
        self.assertIn('--expected-source "$EXPECTED_SOURCE"', distribute_play_job)
        self.assertIn('--expected-repro-run-id "$EXPECTED_REPRO_RUN_ID"', distribute_play_job)
        self.assertIn('--require-repro', distribute_play_job)
        self.assertNotIn('inputs.build_run_id', distribute_play_job)
        self.assertNotIn('inputs.manifest_sha256', distribute_play_job)
        self.assertIn('needs.prepare.outputs.artifact_name', play_job)
        self.assertIn('needs.prepare.outputs.bundle_attempt', play_job)
        self.assertIn('uses: ./.github/actions/upload-play-internal', play_job)
        self.assertIn('uses: ./.github/actions/upload-play-internal', distribute)
        self.assertNotIn('WHITENOISE_PRODUCTION_KEYSTORE', play_job)
        self.assertNotIn('gh release', play_job)
        self.assertEqual(re.findall(r'^        tracks: (.+)$', play_action, re.MULTILINE), ['internal', 'internal'])
        self.assertEqual(
            re.findall(r'^        changesNotSentForReview: (.+)$', play_action, re.MULTILINE), ['true']
        )
        self.assertIn("if: steps.play_deferred.outcome == 'failure'", play_action)
        self.assertNotIn('secrets.', github_release)
        self.assertEqual(
            re.findall(r'^    environment: (.+)$', github_release, re.MULTILINE), ['android-github-release']
        )
        self.assertNotIn('upload-google-play', github_release)
        public = (ROOT / '.github/workflows/android-zapstore-publish.yml').read_text()
        confirm_job, publish_job = public.split('\n  publish:\n', 1)
        self.assertIn('release_bundle.py resolve', confirm_job)
        # Repro check belongs inside publish prepare (submission-only) so reruns and dispatches with
        # retained intent still reach verification-only readback when repro evidence is unavailable.
        self.assertNotIn('--require-repro', confirm_job)
        self.assertNotIn('--require-repro', publish_job)
        self.assertIn('needs: confirm-publication', publish_job)
        self.assertIn('environment: zapstore-production', publish_job)
        self.assertIn('needs.confirm-publication.outputs.build_run_id', publish_job)
        self.assertIn('needs.confirm-publication.outputs.manifest_sha256', publish_job)
        self.assertIn('needs.confirm-publication.outputs.source', publish_job)
        self.assertIn('--expected-source "$EXPECTED_SOURCE"', publish_job)
        prepare_step_idx = publish_job.index('publish-zapstore.sh "$RUNNER_TEMP/bin/zsp" "$RUNNER_TEMP/bin/zapstore-readback" prepare')
        intent_step_idx = publish_job.index('name: zapstore-submission-intent-')
        self.assertLess(prepare_step_idx, intent_step_idx)
        self.assertNotIn('push:', public)
        self.assertNotIn('workflow_run:', public)

    def test_staging_signer_is_limited_to_the_develop_environment(self):
        """Only develop jobs in the protected environment may decode the staging signer."""
        workflow = (ROOT / '.github/workflows/android-staging-apk.yml').read_text()
        jobs_text = workflow.split('\njobs:\n', 1)[1]
        jobs = dict(re.findall(r'^  ([a-z][a-z0-9-]*):\n((?:(?:    .*)?\n)*)', jobs_text, re.M))
        self.assertIn('build', jobs)
        signer = re.compile(r'secrets\.WHITENOISE_STAGING_KEY(?:STORE)?_[A-Z_]+')
        signing_jobs = sorted(name for name, body in jobs.items() if signer.search(body))
        self.assertEqual(['build'], signing_jobs)
        build = jobs['build']
        self.assertIn('    environment: android-staging-signing\n', build)
        self.assertIn('    needs: qualify\n', build)
        qualifier = jobs['qualify']
        self.assertNotIn('secrets.', qualifier)
        self.assertIn('require_green_android_ci.py develop "$GITHUB_SHA" --wait-seconds 3600', qualifier)
        condition = qualifier.split('    if: >-\n', 1)[1].split('    name:', 1)[0]
        self.assertEqual(
            "github.repository == 'marmot-protocol/whitenoise-android' &&\n"
            "github.ref == 'refs/heads/develop' &&\n"
            "(github.event_name == 'schedule' ||\n"
            "(github.event_name == 'workflow_dispatch' && !inputs.background_fixture"
            " && inputs.responsiveness_before_sha == ''))",
            '\n'.join(line.strip() for line in condition.strip().splitlines()),
        )
        for name, body in jobs.items():
            if name != 'build':
                self.assertNotIn('android-staging-signing', body, name)

    def test_scheduled_staging_builds_one_qualified_develop_source(self):
        """Twice-daily runs may fall back to a green ancestor; every build name and check uses that commit."""
        workflow = (ROOT / '.github/workflows/android-staging-apk.yml').read_text()
        triggers = workflow.split('\non:\n', 1)[1].split('\nconcurrency:', 1)[0]
        self.assertIn("    - cron: '7 3,15 * * *'\n", triggers)
        qualify = workflow.split('\n  qualify:\n', 1)[1].split('\n  build:\n', 1)[0]
        # Only the schedule falls back; dispatch keeps exact-head qualification. The checkout
        # must hold the head and every ancestor the script may walk.
        self.assertIn("FALLBACK_ANCESTORS: ${{ github.event_name == 'schedule' && '50' || '0' }}", qualify)
        self.assertIn('          fetch-depth: 51\n', qualify)
        self.assertIn('--fallback-ancestors "$FALLBACK_ANCESTORS" --output "$GITHUB_OUTPUT"', qualify)
        self.assertIn('      sha: ${{ steps.green.outputs.sha }}\n', qualify)
        self.assertIn('        id: green\n', qualify)

        build = workflow.split('\n  build:\n', 1)[1].split('\n  tag-staging:\n', 1)[0]
        self.assertIn('      STAGING_SOURCE_SHA: ${{ needs.qualify.outputs.sha }}\n', build)
        self.assertIn('      sha: ${{ needs.qualify.outputs.sha }}\n', build)
        self.assertIn('          ref: ${{ env.STAGING_SOURCE_SHA }}\n', build)
        self.assertEqual(2, build.count('require_green_android_ci.py develop "$STAGING_SOURCE_SHA"\n'))
        for usage in ('commits/$STAGING_SOURCE_SHA/pulls', '--commit "$STAGING_SOURCE_SHA"',
                      'apk-size-staging-${{ github.run_number }}-${{ env.STAGING_SOURCE_SHA }}',
                      '"${STAGING_SOURCE_SHA::7}"',
                      'whitenoise-staging-v8a-release-${{ github.run_number }}-${{ steps.sha.outputs.short }}'):
            self.assertIn(usage, build)
        self.assertNotIn('github.sha', build)
        ancestry = build.split('      - name: Require develop history for the staging source\n', 1)[1]
        ancestry = ancestry.split('\n      - name: ', 1)[0]
        # GITHUB_SHA is only the develop head that bounds the qualified commit.
        self.assertEqual(build.count('$GITHUB_SHA'), ancestry.count('$GITHUB_SHA'))
        self.assertLess(build.index('Require develop history for the staging source'), build.index('secrets.'))
        self.assertLess(build.index('Checkout qualified staging source'),
                        build.index('Require develop history for the staging source'))

        script = '\n'.join(line[10:] for line in ancestry.split('        run: |\n', 1)[1].splitlines())
        head, older = 'a' * 40, 'b' * 40
        cases = (
            (head, head, 'identical', True), (older, older, 'ahead', True),
            (older, older, 'behind', False), (older, older, 'diverged', False),
            (older, head, 'ahead', False), ('', head, 'identical', False), ('B' * 40, 'B' * 40, 'ahead', False),
        )
        for source, checkout, status, allowed in cases:
            with self.subTest(source=source, checkout=checkout, status=status), \
                    tempfile.TemporaryDirectory() as directory:
                stubs = Path(directory)
                for name, body in (('git', f'echo {checkout}'), ('gh', f'printf "%s\\n" "$@" > {stubs}/gh.log; echo {status}')):
                    (stubs / name).write_text(f'#!/bin/sh\n{body}\n')
                    (stubs / name).chmod(0o755)
                env = {'PATH': f'{stubs}:{os.environ["PATH"]}', 'STAGING_SOURCE_SHA': source, 'GITHUB_SHA': head,
                       'GITHUB_REPOSITORY': 'example/app', 'GITHUB_STEP_SUMMARY': str(stubs / 'summary')}
                result = subprocess.run(['bash', '-c', script], env=env, capture_output=True, check=False)
                self.assertEqual(allowed, result.returncode == 0, result.stderr)
                if allowed:
                    self.assertIn(f'repos/example/app/compare/{source}...{head}\n',
                                  (stubs / 'gh.log').read_text())

    def test_staging_labels_must_name_the_built_commit(self):
        """A fallback runs the older commit's tools, so the build job sets and then checks every label."""
        workflow = (ROOT / '.github/workflows/android-staging-apk.yml').read_text()
        build = workflow.split('\n  build:\n', 1)[1].split('\n  tag-staging:\n', 1)[0]

        def step(name):
            """Return the run script of the named build step without its YAML indentation."""
            body = build.split(f'      - name: {name}\n', 1)[1].split('\n      - name: ', 1)[0]
            return '\n'.join(line[10:] for line in body.split('        run: |\n', 1)[1].splitlines())

        # Older trees read only GITHUB_SHA, so the commands that run them get the built commit.
        self.assertIn('GITHUB_SHA="$STAGING_SOURCE_SHA" ./scripts/release.sh --flavor staging', build)
        self.assertIn('GITHUB_SHA="$STAGING_SOURCE_SHA" .github/scripts/generate-audit-attestation.py', build)
        guard = 'Require the built commit in the staging APK labels'
        self.assertLess(build.index('Build staging APK'), build.index(guard))
        self.assertLess(build.index(guard), build.index('Upload staging APK'))
        self.assertLess(build.index('Generate trusted audit attestation'), build.index('Build staging APK'))

        built, head = '1234567' + 'a' * 33, '89abcde' + 'b' * 33
        attest = step('Generate trusted audit attestation')
        # The generator stands in for an older tree's copy, which reads only GITHUB_SHA.
        for generator, allowed in (('"$GITHUB_SHA"', True), (f'"{head}"', False)):
            with self.subTest(generator=generator), tempfile.TemporaryDirectory() as directory:
                tree = Path(directory)
                script = tree / '.github/scripts/generate-audit-attestation.py'
                script.parent.mkdir(parents=True)
                script.write_text(f'#!/bin/sh\nprintf \'{{"source_revision":"%s"}}\' {generator} > "$1"\n')
                script.chmod(0o755)
                (tree / 'app/src/staging/assets').mkdir(parents=True)
                env = {**os.environ, 'STAGING_SOURCE_SHA': built, 'GITHUB_SHA': head,
                       'GITHUB_ENV': str(tree / 'env')}
                result = subprocess.run(['bash', '-c', attest], cwd=tree, env=env, capture_output=True, text=True)
                self.assertEqual(allowed, result.returncode == 0, result.stderr)
                if not allowed:
                    self.assertIn('Attestation names the wrong commit', result.stderr)

        labels = step(guard)
        good = {'apk': f'whitenoise-staging-v8a-release-2026-12-15-{built[:7]}.apk',
                'version': f'2026.12.15-staging-{built[:7]}', 'revision': built,
                'format': 'properties', 'apk_revision': built}
        cases = (
            ({}, True),
            ({'version': f'2026.12.15-staging-{built[:7]}-startup-diagnostics'}, True),
            # Historical develop ancestor still emitting AppRevision.kt without packaged properties.
            ({'format': 'kotlin', 'apk_revision': None}, True),
            ({'format': 'kotlin', 'apk_revision': None, 'revision': head}, False),
            ({'apk': f'whitenoise-staging-v8a-release-2026-12-15-{head[:7]}.apk'}, False),
            ({'version': f'2026.12.15-staging-{head[:7]}'}, False),
            ({'version': f'2026.12.15-staging-{built[:7]}0'}, False),
            # Wrong full_sha inside the packaged APK fails even if app/build has the right generated file.
            ({'apk_revision': head}, False),
            # Missing packaged META-INF resource fails when properties were generated under app/build.
            ({'apk_revision': None}, False),
            ({'format': 'none', 'apk_revision': None}, False),
        )
        for overrides, allowed in cases:
            case = good | overrides
            with self.subTest(**case), tempfile.TemporaryDirectory() as directory:
                tree = Path(directory)
                outputs = tree / 'app/build/outputs/apk/stagingZapstore/release'
                outputs.mkdir(parents=True)
                with zipfile.ZipFile(outputs / case['apk'], 'w') as archive:
                    archive.writestr('AndroidManifest.xml', b'manifest')
                    if case['apk_revision'] is not None:
                        archive.writestr(
                            'META-INF/whitenoise-app-revision.properties',
                            f'short_sha={case["apk_revision"][:7]}\nfull_sha={case["apk_revision"]}\nsource_pr=\n',
                        )
                stubs = tree / 'bin'
                stubs.mkdir()
                (stubs / 'apkanalyzer').write_text(f'#!/bin/sh\necho {case["version"]}\n')
                (stubs / 'apkanalyzer').chmod(0o755)
                if case['format'] == 'properties':
                    source = tree / 'app/build/generated/res/generateStagingZapstoreReleaseAppRevision'
                    source = source / 'META-INF/whitenoise-app-revision.properties'
                    source.parent.mkdir(parents=True)
                    source.write_text(f'short_sha={case["revision"][:7]}\nfull_sha={case["revision"]}\nsource_pr=\n')
                elif case['format'] == 'kotlin':
                    source = tree / 'app/build/generated/kotlin/generateStagingZapstoreReleaseAppRevision'
                    source = source / 'dev/ipf/whitenoise/android/AppRevision.kt'
                    source.parent.mkdir(parents=True)
                    source.write_text(f'object AppRevision {{\n    const val FULL_SHA: String = "{case["revision"]}"\n}}\n')
                env = {**os.environ, 'PATH': f'{stubs}:{os.environ["PATH"]}', 'STAGING_SOURCE_SHA': built,
                       'GITHUB_SHA': head}
                result = subprocess.run(['bash', '-c', labels], cwd=tree, env=env, capture_output=True, text=True)
                self.assertEqual(allowed, result.returncode == 0, result.stderr)
                if not allowed:
                    self.assertIn('Staging APK names the wrong commit', result.stderr)

    def test_staging_signer_runs_nightly_and_only_for_the_exact_develop_ref(self):
        """The nightly stays scheduled, and a case variant of develop stops before the signer."""
        workflow = (ROOT / '.github/workflows/android-staging-apk.yml').read_text()
        triggers = workflow.split('\non:\n', 1)[1].split('\nconcurrency:', 1)[0]
        self.assertRegex(triggers, r"^  schedule:\n(?:    #.*\n)*    - cron: '[^']+'\n")
        self.assertIn('\n  workflow_dispatch:\n', triggers)
        build = workflow.split('\n  build:\n', 1)[1]
        steps = build.split('\n    steps:\n', 1)[1]
        first = steps.split('\n      - name: ', 2)
        self.assertTrue(first[0].strip().startswith('#') or first[0] == '', first[0])
        guard = first[1]
        self.assertTrue(guard.startswith('Require the exact develop ref\n'), guard[:80])
        self.assertNotIn('secrets.', guard)
        script = '\n'.join(line[10:] for line in guard.split('        run: |\n', 1)[1].splitlines())
        for ref, allowed in (('refs/heads/develop', True), ('refs/heads/Develop', False),
                             ('refs/heads/DEVELOP', False), ('refs/tags/develop', False),
                             ('refs/heads/develop-next', False)):
            result = subprocess.run(['bash', '-c', script], env={'GITHUB_REF': ref, 'PATH': os.environ['PATH']},
                                    capture_output=True, check=False)
            self.assertEqual(allowed, result.returncode == 0, ref)


class ScreenshotTests(unittest.TestCase):
    @staticmethod
    def png(alpha=255, *, color=6, raw=None, compressed=None):
        def chunk(kind, data):
            return struct.pack('>I', len(data)) + kind + data + struct.pack('>I', zlib.crc32(kind + data))
        if raw is None:
            raw = bytes([0, 10, 20, 30] + ([alpha] if color == 6 else []))
        if compressed is None:
            compressed = zlib.compress(raw)
        return (b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', 1, 1, 8, color, 0, 0, 0)) +
                chunk(b'IDAT', compressed) + chunk(b'IEND', b''))

    def test_complete_rgb_and_rgba_assets_are_accepted(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'image.png'
            for color in (2, 6):
                path.write_bytes(self.png(color=color))
                metadata.require_png(path, dimensions=(1, 1), color_type=color)

    def test_damaged_rgb_and_rgba_assets_are_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'image.png'
            for color in (2, 6):
                valid = self.png(color=color)
                bad_crc = bytearray(valid)
                bad_crc[41] ^= 1
                compressed = zlib.compress(bytes([0, 10, 20, 30] + ([255] if color == 6 else [])))
                cases = [valid[:7], valid[:27], valid[:-13], valid[:-1], valid + b'extra',
                         bytes(bad_crc), self.png(color=color, raw=b'\x00'),
                         self.png(color=color, compressed=b'invalid'),
                         self.png(color=color, compressed=compressed[:-1]),
                         self.png(color=color, compressed=compressed + b'extra'),
                         self.png(color=color, raw=bytes([5, 10, 20, 30] + ([255] if color == 6 else [])))]
                for payload in cases:
                    with self.subTest(color=color, payload=payload):
                        path.write_bytes(payload)
                        with self.assertRaises(SystemExit):
                            metadata.require_png(path, dimensions=(1, 1), color_type=color)

    def test_opaque_rgba_is_accepted_and_transparency_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'image.png'
            path.write_bytes(self.png(255))
            metadata.require_png(path, dimensions=(1, 1), color_type=2, allow_opaque_rgba=True)
            path.write_bytes(self.png(254))
            with self.assertRaises(SystemExit):
                metadata.require_png(path, dimensions=(1, 1), color_type=2, allow_opaque_rgba=True)

    def test_zapstore_summary_is_read_from_its_single_line(self):
        self.assertEqual(metadata.zapstore_summary('name: "X"\nsummary: "Private chats."\n'), 'Private chats.')
        self.assertEqual(metadata.zapstore_summary('summary: "Private chats #1"\n'), 'Private chats #1')
        for document in (
            'name: "X"\n',
            'summary: Private chats #1\n',
            'summary: "Private chats" # note\n',
            'summary: "Private \\"chats\\""\n',
            "summary: 'Private chats'\n",
            'summary:"Private chats"\n',
        ):
            with self.subTest(document=document), self.assertRaises(SystemExit):
                metadata.zapstore_summary(document)

    def test_generator_preserves_curated_screenshots(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'scripts').mkdir()
            (root / 'bin').mkdir()
            (root / 'store-assets').mkdir()
            images = root / 'fastlane/metadata/android/en-US/images/phoneScreenshots'
            images.mkdir(parents=True)
            (images / 'custom.png').write_bytes(b'user artwork')
            script = root / 'scripts/generate-store-assets.sh'
            script.write_bytes((ROOT / 'scripts/generate-store-assets.sh').read_bytes())
            magick = root / 'bin/magick'
            magick.write_text('#!/bin/sh\nexit 0\n')
            magick.chmod(0o755)
            subprocess.run(['bash', str(script)], env={**os.environ, 'PATH': f'{root / "bin"}:{os.environ["PATH"]}'},
                           check=True, capture_output=True)
            self.assertEqual(list(images.iterdir()), [images / 'custom.png'])
            self.assertEqual((images / 'custom.png').read_bytes(), b'user artwork')


# Source policy only; merged APKs and MTE runtime support require separate evidence.
ANDROID = "{http://schemas.android.com/apk/res/android}"
TOOLS = "{http://schemas.android.com/tools}"


def check_policy(manifests):
    """Reject opt-outs and process overrides that bypass application inheritance."""
    if not {"main", "debug"}.issubset(manifests):
        raise AssertionError("main and debug application manifests are required")
    for source_set, manifest in manifests.items():
        application = manifest.find("application")
        if source_set in ("main", "debug"):
            expected = "sync" if source_set == "debug" else "async"
            if application is None or application.get(ANDROID + "memtagMode") != expected:
                raise AssertionError(f"{source_set}: expected application memtagMode={expected}")
        if source_set == "debug":
            replacements = application.get(TOOLS + "replace", "").split(",")
            if "android:memtagMode" not in [item.strip() for item in replacements]:
                raise AssertionError("debug: memtagMode must replace the main manifest value")
        if application is not None:
            removed = application.get(TOOLS + "remove", "").split(",")
            if application.get(TOOLS + "node") in ("replace", "remove", "removeAll") or (
                "android:memtagMode" in [item.strip() for item in removed]
            ):
                raise AssertionError(f"{source_set}: application merger marker discards tagging policy")
        for node in manifest.iter():
            if ANDROID + "memtagMode" not in node.attrib:
                continue
            if node is not application or source_set not in ("main", "debug"):
                raise AssertionError(f"{source_set}: unexpected memory-tagging override")


class MemoryTaggingPolicyTest(unittest.TestCase):
    """Guard source-level tagging policy; runtime qualification remains separate."""
    def manifests(self):
        """Load each shipped source-set manifest for policy validation."""
        return {
            path.parent.name: ET.parse(path).getroot()
            for path in (ROOT / "app/src").glob("*/AndroidManifest.xml")
        }

    def test_shipped_source_manifests_preserve_application_inheritance(self):
        """Check release and debug policy across all shipped source sets."""
        check_policy(self.manifests())

    def test_missing_or_weaker_application_policy_is_rejected(self):
        """Reject absent, disabled or incorrectly selected application modes."""
        for source_set in ("main", "debug"):
            for mode in (None, "off", "default", "sync" if source_set == "main" else "async"):
                with self.subTest(source_set=source_set, mode=mode):
                    manifests = self.manifests()
                    application = manifests[source_set].find("application")
                    if mode is None:
                        del application.attrib[ANDROID + "memtagMode"]
                    else:
                        application.set(ANDROID + "memtagMode", mode)
                    with self.assertRaisesRegex(AssertionError, "expected application"):
                        check_policy(manifests)

    def test_debug_requires_explicit_merger_replacement(self):
        """Require debug to replace the inherited release mode explicitly."""
        manifests = self.manifests()
        manifests["debug"].find("application").set(TOOLS + "replace", "android:name")
        with self.assertRaisesRegex(AssertionError, "must replace"):
            check_policy(manifests)

    def test_missing_manifest_is_not_an_inheritance_pass(self):
        """Treat missing required source manifests as incomplete evidence."""
        for source_set in ("main", "debug"):
            with self.subTest(source_set=source_set):
                manifests = self.manifests()
                del manifests[source_set]
                with self.assertRaisesRegex(AssertionError, "manifests are required"):
                    check_policy(manifests)

    def test_flavor_and_process_overrides_are_rejected(self):
        """Reject flavor and process overrides of the inherited application policy."""
        for source_set, tag in (("zapstore", "application"), ("main", "process")):
            with self.subTest(source_set=source_set, tag=tag):
                manifests = self.manifests()
                application = manifests[source_set].find("application")
                if application is None:
                    application = ET.SubElement(manifests[source_set], "application")
                node = application if tag == "application" else ET.SubElement(application, "process")
                node.set(ANDROID + "memtagMode", "off")
                with self.assertRaisesRegex(AssertionError, "override"):
                    check_policy(manifests)

    def test_merger_markers_cannot_discard_inherited_policy(self):
        """Reject merger directives that erase the inherited tagging policy."""
        for marker, value in (("node", "replace"), ("node", "remove"), ("remove", "android:memtagMode")):
            with self.subTest(marker=marker, value=value):
                manifests = self.manifests()
                application = manifests["zapstore"].find("application")
                if application is None:
                    application = ET.SubElement(manifests["zapstore"], "application")
                application.set(TOOLS + marker, value)
                with self.assertRaisesRegex(AssertionError, "discards tagging policy"):
                    check_policy(manifests)


if __name__ == '__main__':
    unittest.main()
