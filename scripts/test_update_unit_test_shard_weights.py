import pathlib
import tempfile
import unittest

from scripts import update_unit_test_shard_weights as weights


class UpdateUnitTestShardWeightsTest(unittest.TestCase):
    def test_nested_suites_count_toward_their_top_level_class(self):
        with tempfile.TemporaryDirectory() as directory:
            for name, seconds in (('a.BTest', '2.0'), ('a.BTest$Nested', '1.5'), ('a.CTest', '0.01')):
                (pathlib.Path(directory) / f'TEST-{name}.xml').write_text(
                    f'<testsuite name="{name}" time="{seconds}"/>')
            output = pathlib.Path(directory) / 'weights.tsv'
            self.assertEqual(weights.main([directory, '--output', str(output)]), 0)
            self.assertEqual(output.read_text().splitlines()[1:], ['a/BTest\t3.5', 'a/CTest\t0.1'])

    def test_committed_weights_parse_as_class_and_seconds(self):
        lines = (weights.ROOT / 'config/unit-test-shard-weights.tsv').read_text().splitlines()
        for line in lines[1:]:
            owner, seconds = line.split('\t')
            self.assertNotIn('$', owner)
            self.assertGreater(float(seconds), 0)


if __name__ == '__main__':
    unittest.main()
