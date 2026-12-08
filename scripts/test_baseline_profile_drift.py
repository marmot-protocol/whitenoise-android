"""Count committed Baseline Profile rules that no longer name a method in the APK."""
import contextlib
import io
from pathlib import Path
import tempfile
import unittest
import zipfile

from scripts.baseline_profile_drift import EXIT_DRIFT, EXIT_INPUT, main
from scripts.test_dex_method_budget import D8_MARKER, build_dex

APP = 'Ldev/ipf/whitenoise/android/'


def apk_classes():
    """A composable renamed by Compose's parameter hash, an overload, an abstract method and a lambda class."""
    return [
        (f'{APP}ui/ComposerBarKt;', [('ComposerBar-uw92nbY', ['I'], 'V', 40, 4, False),
                                     ('helper', ['I'], 'V', 10, 2, False)]),
        (f'{APP}state/Controller;', [('bind', ['J'], 'V', 12, 3, True),
                                     ('hook', [], 'V', None, 0, True)]),
        (f'{APP}ui/Row$$ExternalSyntheticLambda0;', [('invoke', [], 'V', 4, 1, True)]),
        ('Landroidx/compose/runtime/Composer;', [('start', ['I'], 'V', 8, 2, True)]),
    ]


class DriftFixture:
    """Write an APK and a profile into a temporary directory."""

    def __init__(self, root, profile, classes=None):
        self.root = Path(root)
        self.apk = self.root / 'app.apk'
        self.profile = self.root / 'baseline-prof.txt'
        self.summary = self.root / 'summary.md'
        with zipfile.ZipFile(self.apk, 'w') as archive:
            archive.writestr('classes.dex', build_dex(classes or apk_classes(), [D8_MARKER]))
        self.profile.write_text('\n'.join(profile) + '\n', encoding='utf-8')

    def run(self, *extra):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = main(['--apk', str(self.apk), '--profile', str(self.profile), '--summary', str(self.summary),
                         *extra])
        return code, out.getvalue(), err.getvalue()


CURRENT = [
    f'HSP{APP}ui/ComposerBarKt;->ComposerBar-uw92nbY(I)V',
    f'SP{APP}ui/ComposerBarKt;->helper(I)V',
    f'HSP{APP}state/Controller;->bind(J)V',
    f'P{APP}state/Controller;->hook()V',
    f'{APP}state/Controller;',
]


class DriftTest(unittest.TestCase):
    def fixture(self, profile, classes=None):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        return DriftFixture(directory.name, profile, classes)

    def test_rules_that_all_match_pass_and_abstract_methods_count_as_defined(self):
        code, out, _err = self.fixture(CURRENT).run()
        self.assertEqual(code, 0)
        self.assertIn('0 of 4 app method rules (0.0%)', out)
        self.assertIn('Checked the method rules for classes under `Ldev/ipf/whitenoise/` in `', out)
        self.assertIn('baseline-prof.txt`.', out)

    def test_a_composable_renamed_by_its_parameter_hash_counts_as_gone(self):
        fixture = self.fixture(CURRENT + [f'HSP{APP}ui/ComposerBarKt;->ComposerBar-vpYp9cc(I)V'])
        code, out, _err = fixture.run('--max-stale-percent', '10')
        self.assertEqual(code, EXIT_DRIFT)
        self.assertIn('1 of 5 app method rules (20.0%)', out)
        self.assertIn('1 gone, 0 with a changed signature', out)
        self.assertIn(f'`{APP}ui/ComposerBarKt;->ComposerBar-vpYp9cc`', out)
        self.assertIn('Regenerate the profiles', out)
        self.assertEqual(fixture.summary.read_text(encoding='utf-8'), out)

    def test_a_changed_signature_is_reported_separately_and_the_limit_is_inclusive(self):
        code, out, _err = self.fixture(CURRENT + [f'HSP{APP}state/Controller;->bind(I)V']).run(
            '--max-stale-percent', '20')
        self.assertEqual(code, 0)
        self.assertIn('0 gone, 1 with a changed signature', out)

    def test_synthetic_wildcard_class_and_library_rules_are_not_checked(self):
        profile = CURRENT + [
            f'HSP{APP}ui/Row$$ExternalSyntheticLambda7;->invoke()V',
            f'HSP{APP}ui/**;->**(**)**',
            f'{APP}ui/Deleted;',
            'HSPLandroidx/compose/runtime/Composer;->removed(I)V',
        ]
        code, out, _err = self.fixture(profile).run()
        self.assertEqual(code, 0)
        self.assertIn('0 of 4 app method rules', out)
        self.assertIn('Skipped: 1 `$$ExternalSynthetic` rules, 1 wildcard rules.', out)

    def test_an_apk_where_no_rule_matches_is_an_input_error_without_a_report(self):
        classes = [('La;', [('a', [], 'V', 4, 1, False)])]
        fixture = self.fixture(CURRENT, classes)
        code, out, err = fixture.run()
        self.assertEqual(code, EXIT_INPUT)
        self.assertIn('is it minified or the wrong APK?', err)
        self.assertEqual(out, '')
        self.assertFalse(fixture.summary.exists())

    def test_missing_inputs_are_input_errors_without_a_report(self):
        fixture = self.fixture(CURRENT)
        fixture.profile.unlink()
        self.assertEqual(fixture.run()[0], EXIT_INPUT)
        self.assertFalse(fixture.summary.exists())
        fixture = self.fixture(CURRENT)
        fixture.apk.write_bytes(b'not a zip')
        self.assertEqual(fixture.run()[0], EXIT_INPUT)
        self.assertFalse(fixture.summary.exists())

    def test_an_unreadable_profile_is_an_input_error_without_a_report(self):
        fixture = self.fixture(CURRENT)
        fixture.profile.write_bytes(b'\xff\xfeHLa;->a()V\n')
        code, out, err = fixture.run()
        self.assertEqual(code, EXIT_INPUT)
        self.assertIn('Baseline Profile drift:', err)
        self.assertEqual(out, '')
        self.assertFalse(fixture.summary.exists())


if __name__ == '__main__':
    unittest.main()
