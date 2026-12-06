"""Negative fixtures for task routing, canonical skill metadata and adapter checks."""

import subprocess
import tempfile
import unittest
from pathlib import Path

from scripts.check_agent_guidance import REQUIRED_SKILLS, validate


class AgentGuidanceTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.write("AGENTS.md", "# Android guide\n\n## Host boundary\n")
        self.write("CONTRIBUTING.md", "[Agent guide](AGENTS.md#host-boundary)\n")
        self.write(".github/copilot-instructions.md", "[Canonical guide](../AGENTS.md)\n")
        self.write(".agents/README.md", "[Contributor guide](../CONTRIBUTING.md)\n")
        for name in REQUIRED_SKILLS:
            self.write(
                f".agents/skills/{name}/SKILL.md",
                f"---\nname: {name}\ndescription: A valid task description.\n---\n\n"
                "[Host boundary](../../../AGENTS.md#host-boundary)\n",
            )
        (self.root / "CLAUDE.md").symlink_to("AGENTS.md")
        (self.root / ".claude").mkdir()
        (self.root / ".claude/skills").symlink_to("../.agents/skills")

    def write(self, name, content):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")

    def test_valid_guidance_and_external_references(self):
        self.write("CONTRIBUTING.md", "[Agent guide](AGENTS.md#host-boundary)\n[External](https://example.invalid/a#b)\n"
                   "\n`[Inline example](missing.md)`\n\n~~~md\n[Block example](missing.md)\n~~~\n")
        self.assertEqual([], validate(self.root))

    def test_fenced_example_accepts_a_longer_closer_and_resumes_validation(self):
        self.write("CONTRIBUTING.md", "```md\n[Example](missing.md)\n````\n[Broken link](gone.md)\n")
        self.assertEqual(
            ["CONTRIBUTING.md: missing or out-of-tree local target gone.md"], validate(self.root)
        )

    def test_unclosed_fence_ignores_examples_through_the_end_of_the_file(self):
        self.write("CONTRIBUTING.md", "[Guide](AGENTS.md#host-boundary)\n~~~~md\n~~~\n[Example](missing.md)\n")
        self.assertEqual([], validate(self.root))

    def test_commented_out_headings_and_explicit_anchors_are_not_link_targets(self):
        self.write("AGENTS.md", "<!--\n## Retired\n<a id=\"old\"></a>\n-->\n"
                   "## Host boundary\n<a id=\"live\"></a>\n")
        self.write("CONTRIBUTING.md", "[Retired](AGENTS.md#retired)\n[Old](AGENTS.md#old)\n[Live](AGENTS.md#live)\n")
        self.assertEqual(
            ["CONTRIBUTING.md: missing Markdown anchor AGENTS.md#retired",
             "CONTRIBUTING.md: missing Markdown anchor AGENTS.md#old"],
            validate(self.root),
        )

    def test_comment_marker_inside_inline_code_does_not_hide_later_links(self):
        self.write("CONTRIBUTING.md", "A comment starts with `<!--`.\n[Broken link](gone.md)\n")
        self.assertEqual(
            ["CONTRIBUTING.md: missing or out-of-tree local target gone.md"], validate(self.root)
        )

    def test_missing_skill_and_invalid_metadata_are_reported(self):
        (self.root / ".agents/skills/issue-intake/SKILL.md").unlink()
        self.write(".agents/skills/pr-review/SKILL.md", "---\nname: mismatch\ndescription: ''\n---\n")
        findings = "\n".join(validate(self.root))
        self.assertIn("issue-intake/SKILL.md: required skill is missing", findings)
        self.assertIn("name must match its directory", findings)
        self.assertIn("description must contain", findings)

    def test_references_cannot_point_to_missing_paths_or_anchors(self):
        self.write("CONTRIBUTING.md", "[Missing section](AGENTS.md#renamed)\n[Missing file](gone.md)\n"
                   "[Outside](../other.md)\n")
        findings = "\n".join(validate(self.root))
        self.assertIn("missing Markdown anchor AGENTS.md#renamed", findings)
        self.assertIn("missing or out-of-tree local target gone.md", findings)
        self.assertIn("missing or out-of-tree local target ../other.md", findings)

    def test_duplicate_headings_receive_github_style_suffixes(self):
        self.write("AGENTS.md", "# Android guide\n## Host boundary\n## Host boundary\n")
        self.write("CONTRIBUTING.md", "[Second section](AGENTS.md#host-boundary-1)\n")
        self.assertEqual([], validate(self.root))

    def test_adapter_drift_is_reported(self):
        (self.root / "CLAUDE.md").unlink()
        self.write("CLAUDE.md", "Copied guidance")
        (self.root / ".claude/skills").unlink()
        (self.root / ".claude/skills").symlink_to("../.agents")
        self.write(".github/copilot-instructions.md", "Copied guidance")
        findings = "\n".join(validate(self.root))
        self.assertIn("CLAUDE.md: expected a working symlink to AGENTS.md", findings)
        self.assertIn(".claude/skills: expected a working symlink to ../.agents/skills", findings)
        self.assertIn(".github/copilot-instructions.md: missing canonical AGENTS.md pointer", findings)

    def test_materialized_git_links_preserve_the_fallback_without_accepting_tracked_copies(self):
        """A no-symlink checkout passes while an identical tracked regular file fails."""
        git = ["git", "-C", str(self.root)]
        adapters = ["CLAUDE.md", ".claude/skills"]
        subprocess.run([*git, "init", "-q"], check=True)
        subprocess.run([*git, "add", "--", *adapters], check=True)
        subprocess.run([*git, "config", "core.symlinks", "false"], check=True)
        for adapter in adapters:
            (self.root / adapter).unlink()
        subprocess.run([*git, "checkout-index", "--", *adapters], check=True)

        self.assertTrue(all(not (self.root / adapter).is_symlink() for adapter in adapters))
        self.assertEqual([], validate(self.root))

        subprocess.run([*git, "rm", "--cached", "--", "CLAUDE.md"], check=True, capture_output=True)
        subprocess.run([*git, "add", "--", "CLAUDE.md"], check=True)
        self.assertEqual(["CLAUDE.md: expected a working symlink to AGENTS.md"], validate(self.root))
