"""Real-file and Git-history regressions for independent manual-test inputs."""
import json
import shutil
import subprocess
import unittest
from pathlib import Path
from unittest import mock

from scripts import check_manual_test_guide as checker
from scripts import manual_test_fragments as fragments
from scripts.manual_test_guide_test_fixtures import (
    FIRST,
    OTHER,
    SECOND,
    SECOND_2,
    SOURCE,
    ManualGuideRepo,
    ManualGuideTestCase,
    case_fragment,
    guide,
    surface_entry,
)


class FragmentTest(ManualGuideTestCase):
    def setUp(self):
        self.repo = ManualGuideRepo(default_inputs=True)
        self.addCleanup(self.repo.cleanup)
        self.root = self.repo.root
        self.inventory = self.repo.inventory

    def entry(self, source, ids=None):
        return surface_entry(source, anchor="fun FooScreen(", test_ids=ids)

    def test_legacy_inputs_and_extraction_preserve_effective_coverage(self):
        before = fragments.load_guide(self.root)
        self.assertEqual(before, guide(FIRST))
        self.repo.seed()
        self.assertEqual(fragments.load_guide(self.root), before)
        self.assertEqual(fragments.load_inventory(self.root), self.inventory)
        with self.assertRaises(FileExistsError):
            fragments.extract_case(self.root, "MSG-001")

    def test_interleaved_sources_keep_positions_when_replaced_removed_or_extended(self):
        first, other, last = self.entry(SOURCE), self.entry(OTHER), {**self.entry(SOURCE), "surface": "Last"}
        entries = [first, other, last]
        self.assertEqual(fragments.replace_source_entries(entries, [first, last], SOURCE), entries)
        self.assertEqual(fragments.replace_source_entries(entries, [first], SOURCE), [first, other])
        self.assertEqual(fragments.replace_source_entries(entries, [], SOURCE), [other])
        extra = {**first, "surface": "Extra"}
        self.assertEqual(fragments.replace_source_entries(entries, [first, last, extra], SOURCE), [first, other, last, extra])
        self.assertEqual(fragments.replace_source_entries([other], [first], SOURCE), [other, first])

    def test_all_real_inputs_preserve_effective_content_when_extracted(self):
        repository = Path(__file__).resolve().parents[1]
        # Include existing source/case overrides before checking extraction of the complete real inputs.
        text = fragments.load_guide(repository)
        data = fragments.load_inventory(repository)
        cases = {
            f"{fragments.CASE_DIR}/{test_id}.md": case_fragment(line, fragments.digest(line))
            for test_id, line in fragments.definitions(text).items()
        }
        self.assertEqual(fragments.assemble_guide(text, cases), text)
        sources = {entry["source"] for entries in data["categories"].values() for entry in entries if entry.get("source")}
        sources.update(entry["source"] for entry in data.get("discovery_exceptions", []) if entry.get("source"))
        surfaces = {
            f"{fragments.SURFACE_DIR}/{source}.json": json.dumps({
                "source": source,
                "legacy_sha256": fragments.source_digest(data, source),
                **fragments.source_inventory(data, source),
            })
            for source in sorted(sources)
        }
        assembled = fragments.assemble_inventory(data, surfaces)
        self.assertEqual(assembled, data)
        active, _, errors = checker.parse_guide(text)
        with mock.patch.object(checker, "load_inventory", return_value=assembled):
            checker.validate_inventory(active, errors)
        self.assertEqual(errors, [])

    def test_reordering_mapping_entries_cannot_satisfy_coverage_maintenance(self):
        self.inventory["categories"]["composable_surfaces"].append({**self.entry(SOURCE), "surface": "Second"})
        self.repo.write_inventory()
        base = self.repo.init_git()
        self.repo.seed()
        self.repo.replace_in_case("Send hello", "Send hello twice")
        self.repo.edit_surface(lambda data: data["categories"]["composable_surfaces"].reverse())
        self.assert_error_contains(self.repo.fragment_maintenance_errors(base), "change effective coverage")

    def test_case_changes_render_and_new_id_appends_without_renumbering(self):
        self.repo.seed()
        self.repo.replace_in_case("Send hello", "Send hello twice")
        self.repo.write_case("MSG-002", SECOND)
        rendered = fragments.load_guide(self.root)
        self.assertIn("Send hello twice", rendered)
        self.assertIn(SECOND_2, rendered)
        self.assertEqual(checker.parse_guide(rendered), ({"MSG-001", "MSG-002"}, set(), []))

    def test_wrapped_case_preserves_rendered_guide_and_historical_definition(self):
        self.repo.init_git()
        self.repo.seed()
        before = fragments.load_guide(self.root)
        self.repo.replace_in_case(" → ", "\n    → ")
        self.assertEqual(fragments.load_guide(self.root), before)
        revision = self.repo.commit("wrap a case without changing its wording")
        self.assertEqual(fragments.historical_definitions(self.root, revision)["MSG-001"], FIRST)

    def test_historical_definitions_read_all_batches_from_the_requested_revision(self):
        """Keep exact historical contents across a batch boundary and a newer commit."""
        self.repo.init_git()
        self.repo.git("config", "core.autocrlf", "input")
        self.repo.seed()
        expected = {"MSG-001": FIRST}
        crlf_bytes = b""
        for number in range(2, 131):
            test_id = f"MSG-{number:03d}"
            line = FIRST.replace("MSG-001", test_id).replace("Send hello", f"Send message {number}")
            path = self.repo.write_case(test_id, line)
            if number == 129:
                crlf_bytes = path.read_text(encoding="utf-8").replace("\n", "\r\n").encode("utf-8")
                path.write_bytes(crlf_bytes)
            expected[test_id] = line
        crlf_path = f"{fragments.CASE_DIR}/MSG-129.md"
        self.repo.write(".gitattributes", f"{crlf_path} -text\n")
        revision = self.repo.commit("add more than a batch of cases")
        committed = subprocess.check_output(["git", "show", f"{revision}:{crlf_path}"], cwd=self.root)
        self.assertEqual(committed, crlf_bytes)
        self.assertIn(b"\r\n", committed)
        self.assertNotIn(b"\r\r\n", committed)
        self.repo.case_path("MSG-130").unlink()
        self.repo.commit("remove one case from the current revision")

        with mock.patch.object(fragments.subprocess, "run", wraps=fragments.subprocess.run) as git:
            self.assertEqual(fragments.historical_definitions(self.root, revision), expected)
        batch_calls = [call for call in git.call_args_list if call.args[0][:3] == ["git", "cat-file", "--batch"]]
        self.assertEqual(len(batch_calls), 2)

    def test_historical_blob_timeout_retries_each_blob_by_its_id(self):
        """Keep the per-blob budget when fetching historical objects runs slowly."""
        self.repo.init_git()
        self.repo.seed()
        self.repo.write_case("MSG-002", SECOND)
        revision = self.repo.commit("add two historical fragments")
        run = subprocess.run
        reads = []

        def simulate_lazy_fetch(args, **kwargs):
            if args[:3] == ["git", "cat-file", "--batch"]:
                ids = kwargs["input"].splitlines()
                reads.append(ids)
                if len(ids) > 1:
                    raise subprocess.TimeoutExpired(args, kwargs["timeout"])
            return run(args, **kwargs)

        with mock.patch.object(fragments.subprocess, "run", side_effect=simulate_lazy_fetch):
            self.assertEqual(fragments.historical_definitions(self.root, revision), {
                "MSG-001": FIRST, "MSG-002": SECOND,
            })
        self.assertEqual(len(reads[0]), 2)
        self.assertEqual(reads[1:], [[object_id] for object_id in reads[0]])

    def test_case_continuations_cannot_add_a_second_checklist_item(self):
        self.repo.seed()
        path = self.repo.case_path()
        original = path.read_text(encoding="utf-8")
        for continuation in ("extra unindented text", "\n    another paragraph", f"    {SECOND}", "    - [ ] another task"):
            with self.subTest(continuation=continuation):
                path.write_text(original + continuation + "\n", encoding="utf-8")
                with self.assertRaisesRegex(fragments.FragmentError, "indented by four spaces"):
                    fragments.load_guide(self.root)

    def test_legacy_case_edits_cannot_be_silently_masked(self):
        self.repo.seed()
        self.repo.write_guide(FIRST.replace("Send hello", "Send goodbye"))
        with self.assertRaisesRegex(fragments.FragmentError, "legacy definition changed"):
            fragments.load_guide(self.root)

    def test_legacy_mapping_edits_cannot_be_silently_masked(self):
        self.repo.seed()
        self.inventory["categories"]["composable_surfaces"][0]["test_ids"] = ["MSG-002"]
        self.repo.write_inventory()
        with self.assertRaisesRegex(fragments.FragmentError, "legacy source mapping changed"):
            fragments.load_inventory(self.root)

    def test_one_source_override_preserves_other_source_and_global_exceptions(self):
        self.repo.seed()
        self.repo.add_surface_test_id("MSG-002")
        actual = fragments.load_inventory(self.root)
        self.assertEqual(actual["discovery_exceptions"], self.inventory["discovery_exceptions"])
        rows = actual["categories"]["composable_surfaces"]
        self.assertEqual(next(e for e in rows if e["source"] == OTHER), self.entry(OTHER))
        self.assertEqual(next(e for e in rows if e["source"] == SOURCE)["test_ids"], ["MSG-001", "MSG-002"])

    def test_raw_duplicates_fail_before_overrides_can_remove_them(self):
        self.repo.seed()
        self.inventory["categories"]["composable_surfaces"].append(self.entry(SOURCE))
        self.repo.write_inventory()
        with self.assertRaisesRegex(fragments.FragmentError, "duplicate surface"):
            fragments.load_inventory(self.root)
        with self.assertRaisesRegex(fragments.FragmentError, "duplicate JSON key"):
            fragments.decode_inventory('{"categories": {}, "categories": {}}')
        self.repo.write_guide(FIRST, FIRST)
        with self.assertRaisesRegex(fragments.FragmentError, "duplicate active ID"):
            fragments.load_guide(self.root)

    def test_malformed_checked_wrong_id_or_unknown_prefix_case_fails(self):
        self.repo.seed()
        path = self.repo.case_path()
        original = path.read_text(encoding="utf-8")
        for content in (original.replace("[ ]", "[x]"), original.replace("MSG-001", "MSG-002"), original + FIRST):
            with self.subTest(content=content):
                path.write_text(content, encoding="utf-8")
                with self.assertRaises(fragments.FragmentError):
                    fragments.load_guide(self.root)
        path.write_text(original, encoding="utf-8")
        self.repo.write_case("NEW-001", FIRST.replace("MSG-001", "NEW-001"))
        with self.assertRaisesRegex(fragments.FragmentError, "no existing checklist section"):
            fragments.load_guide(self.root)

    def test_retired_case_cannot_be_reactivated(self):
        self.repo.write_guide(FIRST, suffix="| MSG-002 | #1 | Obsolete | — |\n")
        self.repo.write_case("MSG-002", SECOND)
        with self.assertRaisesRegex(fragments.FragmentError, "retired ID"):
            fragments.load_guide(self.root)

    def test_source_path_schema_and_entry_ownership_fail_closed(self):
        self.repo.seed()
        path = self.repo.surface_path()
        original = json.loads(path.read_text(encoding="utf-8"))
        for change in ({"source": "../escape"}, {"source": OTHER}, {"future_schema": 2}, {"categories": []}):
            path.write_text(json.dumps({**original, **change}), encoding="utf-8")
            with self.assertRaises((fragments.FragmentError, ValueError)):
                fragments.load_inventory(self.root)
        original["categories"]["composable_surfaces"][0]["source"] = OTHER
        path.write_text(json.dumps(original), encoding="utf-8")
        with self.assertRaisesRegex(fragments.FragmentError, "every entry must belong"):
            fragments.load_inventory(self.root)

    def test_symlink_inputs_and_extraction_are_rejected(self):
        case = self.repo.case_path()
        case.parent.mkdir(parents=True)
        case.symlink_to(self.root / fragments.GUIDE_PATH)
        with self.assertRaises(fragments.FragmentError):
            fragments.load_guide(self.root)
        with self.assertRaises(fragments.FragmentError):
            fragments.extract_case(self.root, "MSG-001")

    def test_historical_legacy_and_fragment_ids_survive_exact_tree_reads(self):
        base = self.repo.init_git()
        self.repo.seed()
        self.repo.write_case("MSG-002", SECOND)
        newer = self.repo.commit("add source-owned case")
        self.assertEqual(fragments.load_guide(self.root, revision=base), guide(FIRST))
        self.repo.case_path("MSG-002").unlink()
        self.assert_error_contains(self.repo.history_errors(newer, {"MSG-001"}), "removed without retirement")
        self.assert_error_contains(self.repo.history_errors("not-a-revision", {"MSG-001"}), "history", "cannot read")

    def test_extraction_only_and_unrelated_fragments_do_not_satisfy_maintenance(self):
        base = self.repo.init_git()
        self.repo.seed(OTHER)
        self.assertEqual(len(self.repo.fragment_maintenance_errors(base, surface_source=OTHER)), 2)
        self.repo.replace_in_case("Send hello", "Send hello twice")
        errors = self.repo.fragment_maintenance_errors(base, surface_source=OTHER)
        self.assertEqual(len(errors), 1)
        self.assertIn("changed production source", errors[0])

    def test_relevant_effective_fragment_changes_satisfy_source_contract(self):
        base = self.repo.init_git()
        self.repo.seed()
        self.repo.write_case("MSG-002", SECOND)
        self.repo.add_surface_test_id("MSG-002")
        self.assertEqual(self.repo.fragment_maintenance_errors(base, case_id="MSG-002"), [])

    def test_deleting_an_override_cannot_count_as_an_unchanged_update(self):
        self.repo.seed()
        base = self.repo.init_git()
        self.repo.case_path().unlink()
        self.repo.surface_path().unlink()
        self.assertEqual(len(self.repo.fragment_maintenance_errors(base)), 2)

    def test_historical_malformed_and_executable_inputs_fail_closed(self):
        self.repo.seed()
        self.repo.case_path().write_text("bad scenario\n", encoding="utf-8")
        base = self.repo.init_git()
        self.assert_error_contains(self.repo.history_errors(base, {"MSG-001"}), "history")
        self.repo.case_path().chmod(0o755)
        with self.assertRaisesRegex(fragments.FragmentError, "non-executable"):
            fragments.load_guide(self.root)
        executable = self.repo.commit("executable case")
        with self.assertRaisesRegex(fragments.FragmentError, "non-executable"):
            fragments.load_guide(self.root, revision=executable)

    def test_effective_inventory_still_rejects_missing_anchors_and_dangling_ids(self):
        self.repo.seed()
        self.repo.edit_surface(
            lambda data: data["categories"]["composable_surfaces"][0].update(
                {"anchor": "fun Missing(", "test_ids": ["MSG-999"]}
            )
        )
        errors = self.repo.collect_errors(
            checker.validate_inventory,
            {"MSG-001"},
            REQUIRED_INVENTORY_CATEGORIES=set(),
            SEMANTIC_OWNER_IDS={},
        )
        self.assert_error_contains(errors, "anchor no longer exists")
        self.assert_error_contains(errors, "reference does not resolve")

    def test_generation_is_deterministic(self):
        other = self.root / "other-checkout"
        shutil.copytree(self.root, other)
        for root, sources in [(self.root, [SOURCE, OTHER]), (other, [OTHER, SOURCE])]:
            for source in sources:
                fragments.extract_source(root, source)
            fragments.extract_case(root, "MSG-001")
            (root / fragments.CASE_DIR / "MSG-002.md").write_text(case_fragment(SECOND), encoding="utf-8")
        self.assertEqual(fragments.load_guide(self.root), fragments.load_guide(other))
        self.assertEqual(
            json.dumps(fragments.load_inventory(self.root), indent=2),
            json.dumps(fragments.load_inventory(other), indent=2),
        )

    def test_ambiguous_new_case_section_fails_but_existing_overrides_work(self):
        self.repo.write_guide(FIRST, "### Other messages", SECOND)
        fragments.extract_case(self.root, "MSG-002")
        self.assertEqual(checker.parse_guide(fragments.load_guide(self.root))[2], [])
        self.repo.write_case("MSG-003", SECOND.replace("MSG-002", "MSG-003"))
        with self.assertRaisesRegex(fragments.FragmentError, "prefix spans multiple sections"):
            fragments.load_guide(self.root)

    def test_stray_files_are_ignored_consistently_in_working_and_git_trees(self):
        self.repo.seed()
        self.repo.write(f"{fragments.CASE_DIR}/.DS_Store", "untracked metadata")
        self.repo.write(f"{fragments.CASE_DIR}/MSG-001.md~", "editor backup")
        self.repo.write(f"{fragments.SURFACE_DIR}/backup.json~", "editor backup")
        before = fragments.load_guide(self.root)
        before_inventory = fragments.load_inventory(self.root)
        base = self.repo.init_git()
        self.assertEqual(fragments.load_guide(self.root, revision=base), before)
        self.assertEqual(fragments.load_inventory(self.root, revision=base), before_inventory)

    def test_new_source_can_extract_empty_mapping_then_own_a_new_case(self):
        base = self.repo.init_git()
        source = "app/src/main/java/New.kt"
        self.repo.write(source, "fun FooScreen() {}")
        fragments.extract_source(self.root, source)
        self.assertEqual(json.loads(self.repo.surface_path(source).read_text(encoding="utf-8"))["categories"], {})
        self.repo.edit_surface(
            lambda data: data["categories"].__setitem__("composable_surfaces", [self.entry(source, ["MSG-002"])]),
            source=source,
        )
        self.repo.write_case("MSG-002", SECOND)
        self.assertEqual(self.repo.fragment_maintenance_errors(base, source, "MSG-002"), [])

    def test_stale_historical_hash_does_not_block_the_repair_pr(self):
        self.repo.seed()
        self.repo.init_git()
        changed = FIRST.replace("Send hello", "Send goodbye")
        self.repo.write_guide(changed)
        base = self.repo.commit("legacy change with a stale override")
        with self.assertRaisesRegex(fragments.FragmentError, "legacy definition changed"):
            fragments.load_guide(self.root)
        self.repo.write_case("MSG-001", changed, legacy_sha256=fragments.digest(changed))
        with self.repo.patch_checker():
            self.assertEqual(checker.parse_revision_guide(base), ({"MSG-001"}, set()))
        self.assertIn("Send goodbye", fragments.load_guide(self.root))

    def test_invalid_base_content_does_not_block_repair_or_lose_permanent_ids(self):
        malformed = SECOND.replace("[ ]", "[x]").replace("**Expected:**", "Outcome:")
        self.repo.write_guide(FIRST.replace("1.", "9.", 1), malformed, suffix="Unknown reference `MSG-999`\n")
        base = self.repo.init_git()
        self.repo.write_guide(FIRST, SECOND_2)
        headings = [*checker.REQUIRED_HEADINGS, "## A new current rule"]
        with self.repo.patch_checker(REQUIRED_HEADINGS=headings):
            self.assertEqual(checker.parse_revision_guide(base), ({"MSG-001", "MSG-002"}, set()))
        self.assertEqual(self.repo.history_errors(base, {"MSG-001", "MSG-002"}, REQUIRED_HEADINGS=headings), [])
        self.assert_error_contains(
            self.repo.history_errors(base, set(), REQUIRED_HEADINGS=headings),
            "removed without retirement",
        )

    def test_history_preserves_fragment_ids_when_legacy_section_edits_break_assembly(self):
        self.repo.write_guide(FIRST, "### Other messages", SECOND)
        self.repo.write_case("MSG-003", SECOND.replace("MSG-002", "MSG-003"))
        base = self.repo.init_git()
        with self.assertRaisesRegex(fragments.FragmentError, "prefix spans multiple sections"):
            fragments.load_guide(self.root)
        self.repo.write_guide(FIRST, SECOND_2)
        self.assertIn("MSG-003", fragments.load_guide(self.root))
        self.assertEqual(self.repo.history_errors(base, {"MSG-001", "MSG-002", "MSG-003"}), [])
        self.assert_error_contains(
            self.repo.history_errors(base, {"MSG-001", "MSG-002"}),
            "MSG-003",
            "removed without retirement",
        )

    def test_malformed_historical_fragment_still_fails_closed(self):
        self.repo.write(f"{fragments.CASE_DIR}/MSG-001.md", "invalid identity")
        base = self.repo.init_git()
        with self.repo.patch_checker(), self.assertRaises(fragments.FragmentError):
            checker.parse_revision_guide(base)

    def test_historical_mapping_freshness_does_not_block_current_reconciliation(self):
        self.repo.seed()
        self.repo.init_git()
        self.inventory["categories"]["composable_surfaces"][0]["test_ids"].append("MSG-002")
        self.repo.write_inventory()
        base = self.repo.commit("legacy mapping with a stale source override")
        with self.assertRaisesRegex(fragments.FragmentError, "legacy source mapping changed"):
            fragments.load_inventory(self.root)
        old = fragments.load_inventory(self.root, revision=base, check_legacy_hash=False)
        self.assertEqual(fragments.source_inventory(old, SOURCE)["categories"]["composable_surfaces"][0]["test_ids"], ["MSG-001"])

        def reconcile(data):
            data["legacy_sha256"] = fragments.source_digest(self.inventory, SOURCE)
            data["categories"]["composable_surfaces"][0]["test_ids"].append("MSG-002")

        self.repo.edit_surface(reconcile)
        self.assertEqual(fragments.load_inventory(self.root), self.inventory)

    def test_full_changed_surface_contract_requires_both_inputs(self):
        base = self.repo.init_git()
        self.repo.seed()
        self.repo.surface_path().unlink()
        self.repo.write(SOURCE, "fun FooScreen() { /* changed production behavior */ }")
        self.repo.replace_in_case("Send hello", "Send hello twice")
        # Include newly added fragments in the real git diff, as CI does.
        self.repo.git("add", ".")
        errors = self.repo.changed_surface_errors(base)
        self.assertEqual(len(errors), 1)
        self.assertIn(fragments.INVENTORY_PATH, errors[0])

    def test_full_changed_surface_contract_accepts_mixed_legacy_and_fragment_inputs(self):
        base = self.repo.init_git()
        fragments.extract_source(self.root, SOURCE)
        self.repo.write(SOURCE, "fun FooScreen() { /* changed production behavior */ }")
        self.repo.write_guide(FIRST, SECOND_2)
        self.repo.add_surface_test_id("MSG-002")
        self.repo.git("add", ".")
        self.assertEqual(self.repo.changed_surface_errors(base), [])

    def test_marmotkit_bump_requires_upgrade_instructions_for_the_new_pin(self):
        """Changing a mapped scenario cannot stand in for qualifying a new MarmotKit pin."""
        pin_path = "app/src/main/marmotkit/MARMOT_VERSION"
        upgrade = (
            "2. [ ] **INT-010 — Upgrade with retained data** — For MarmotKit 0.20.0-rc.5, "
            "upgrade a populated fixture. → **Expected:** History survives a cold restart."
        )
        self.inventory["categories"]["source_coverage"] = [
            surface_entry(pin_path, "MarmotKit upgrade", "artifact-id=", ["INT-010", "MSG-001"])
        ]
        self.repo.write_inventory()
        self.repo.write_guide(FIRST, upgrade)
        self.repo.write(pin_path, "artifact-id=0.20.0-rc.5\n")
        base = self.repo.init_git()
        self.repo.write(pin_path, "artifact-id=0.20.0-rc.6\n")
        self.inventory["categories"]["source_coverage"][0]["surface"] = "MarmotKit candidate upgrade"
        self.repo.write_inventory()
        self.repo.write_guide(FIRST.replace("Send hello", "Send twice"), upgrade)
        self.assert_error_contains(self.repo.changed_surface_errors(base), "INT-010", "0.20.0-rc.6")

        self.repo.write(fragments.INVENTORY_PATH, self.repo.git("show", f"{base}:{fragments.INVENTORY_PATH}"))
        self.repo.write_guide(FIRST, upgrade.replace("rc.5", "rc.6"))
        record = "docs/updating-marmotkit.md"
        self.assert_error_contains(self.repo.changed_surface_errors(base), record, "0.20.0-rc.6")
        self.repo.write(record, "### Staging candidate 0.20.0-rc.60\n")
        self.assert_error_contains(self.repo.changed_surface_errors(base), record, "0.20.0-rc.6")
        self.repo.write(record, "### Staging candidate 0.20.0-rc.6\n")
        self.assertEqual(self.repo.changed_surface_errors(base), [])

    def test_two_independent_changes_merge_without_a_shared_aggregate_edit(self):
        self.repo.write_guide(FIRST, SECOND_2)
        self.inventory["categories"]["composable_surfaces"][1]["test_ids"] = ["MSG-002"]
        self.repo.write_inventory()
        base = self.repo.init_git()
        self.repo.git("switch", "-qc", "first")
        self.repo.seed()
        self.repo.replace_in_case("Send hello", "Send hello twice")
        self.repo.commit("first scenario")
        self.repo.git("switch", "-qc", "second", base)
        fragments.extract_case(self.root, "MSG-002")
        fragments.extract_source(self.root, OTHER)
        self.repo.replace_in_case("Send a photo", "Send two photos", test_id="MSG-002")
        self.repo.commit("second scenario")
        self.repo.git("merge", "--no-edit", "first")
        rendered = fragments.load_guide(self.root)
        self.assertIn("Send hello twice", rendered)
        self.assertIn("Send two photos", rendered)
        self.assertEqual(checker.parse_guide(rendered)[2], [])
        self.assertEqual(self.repo.git("diff", base, "--", fragments.GUIDE_PATH, fragments.INVENTORY_PATH), "")


if __name__ == "__main__":
    unittest.main()
