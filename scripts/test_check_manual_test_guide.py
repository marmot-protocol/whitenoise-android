#!/usr/bin/env python3
import json
import sys
import unittest
from pathlib import Path

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from scripts import check_manual_test_guide as MODULE
from scripts.manual_test_guide_test_fixtures import (
    FIRST,
    KEEP_DEFAULT,
    ManualGuideRepo,
    ManualGuideTestCase,
    guide,
    surface_entry,
    validate_temp_inventory,
)


class ManualGuideParserTest(ManualGuideTestCase):
    def parse_errors(self, text: str) -> list[str]:
        return MODULE.parse_guide(text)[2]

    def test_accepts_one_exact_definition(self):
        active, retired, errors = MODULE.parse_guide(guide(FIRST))
        self.assertEqual((active, retired, errors), ({"MSG-001"}, set(), []))

    def test_rejects_checked_box(self):
        self.assert_error_contains(self.parse_errors(guide(FIRST.replace("[ ]", "[x]", 1))), "checked-box")

    def test_rejects_missing_expected_result(self):
        self.assert_error_contains(
            self.parse_errors(guide("1. [ ] **MSG-001 — Send text** — Send hello")),
            "malformed-definition",
        )

    def test_rejects_duplicate_id(self):
        second = "2. [ ] **MSG-001 — Send again** — Send again → **Expected:** A second row appears"
        self.assert_error_contains(self.parse_errors(guide(FIRST, second)), "duplicate active ID")

    def test_rejects_bad_ordinal(self):
        self.assert_error_contains(self.parse_errors(guide(FIRST.replace("1.", "2.", 1))), "ordinal 2 should be 1")

    def test_rejects_unresolved_reference(self):
        text = guide(FIRST).replace("## Smoke pass", "## Smoke pass\n- `MSG-999`")
        self.assert_error_contains(self.parse_errors(text), "reference does not resolve")

    def test_rejects_invalid_retired_row(self):
        text = guide(FIRST) + "| MSG-002 | yesterday | | MSG-999 |\n"
        self.assert_error_contains(self.parse_errors(text), "Retired in")

    def test_inventory_allows_same_control_on_distinct_screens(self):
        errors = validate_temp_inventory({
            "settings_controls": [
                surface_entry("first.kt", "setting:action_color", "R.string.action_color"),
                surface_entry("second.kt", "setting:action_color", "R.string.action_color"),
            ]
        })
        self.assertEqual(errors, [])

    def test_inventory_rejects_duplicate_surface_in_same_source(self):
        entry = surface_entry("screen.kt", "setting:action_color", "R.string.action_color")
        errors = validate_temp_inventory({"settings_controls": [entry, entry]})
        self.assert_error_contains(errors, "duplicate surface entry for the same source")

    def test_inventory_rejects_missing_categories_object(self):
        errors = validate_temp_inventory(raw={}, required_categories=KEEP_DEFAULT)
        self.assert_error_contains(errors, "categories object")

    def test_user_facing_source_change_requires_both_maintenance_files(self):
        changed = {
            "app/src/main/java/dev/ipf/whitenoise/android/ui/FutureScreen.kt",
            "docs/manual-release-testing.md",
        }
        self.assertEqual(MODULE.maintenance_files_missing(changed), {"docs/manual-release-testing-surfaces.json"})

    def test_user_facing_source_change_passes_with_both_maintenance_files(self):
        changed = {
            "app/src/main/AndroidManifest.xml",
            "docs/manual-release-testing.md",
            "docs/manual-release-testing-surfaces.json",
        }
        self.assertEqual(MODULE.maintenance_files_missing(changed), set())

    def test_production_flavor_sources_still_require_maintenance_files(self):
        for path in (
            "app/src/dev/java/dev/ipf/whitenoise/android/ui/FooScreen.kt",
            "app/src/zapstore/res/values/strings.xml",
            "app/src/play/AndroidManifest.xml",
            "app/src/testing/res/values/strings.xml",
        ):
            with self.subTest(path=path):
                self.assertEqual(
                    MODULE.maintenance_files_missing({path}),
                    {MODULE.GUIDE_PATH, MODULE.INVENTORY_PATH},
                )

    def test_internal_only_change_does_not_require_guide_update(self):
        self.assertEqual(MODULE.maintenance_files_missing({"gradle/libs.versions.toml"}), set())

    def test_test_only_source_changes_do_not_require_guide_update(self):
        for path in (
            "app/src/test/java/FooTest.kt",
            "app/src/androidTest/java/FooTest.kt",
            "app/src/testZapstore/java/FooTest.kt",
            "app/src/test/snapshots/foo.png",
        ):
            with self.subTest(path=path):
                self.assertEqual(MODULE.maintenance_files_missing({path}), set())

    def test_added_surface_tokens_ignore_test_only_source_sets(self):
        for path in (
            "app/src/test/java/FooTest.kt",
            "app/src/androidTest/java/FooTest.kt",
            "app/src/testZapstore/java/FooTest.kt",
            "app/src/test/snapshots/Foo.kt",
        ):
            with self.subTest(path=path):
                diff = f"+++ b/{path}\n+fun FakeScreen(\n+    title = stringResource(R.string.fake_title)"
                self.assertEqual(MODULE.added_surface_tokens(diff), [])

    def test_added_surface_tokens_discovers_ui_labels_and_manifest_contracts(self):
        diff = "\n".join([
            "+++ b/app/src/main/java/dev/ipf/whitenoise/android/ui/FutureScreen.kt",
            "+fun FutureScreen(",
            "+    title = stringResource(R.string.future_title)",
            "+++ b/app/src/staging/AndroidManifest.xml",
            '+<uses-permission android:name="android.permission.CAMERA" />',
            '+<data android:scheme="future" />',
        ])
        self.assertEqual(
            MODULE.added_surface_tokens(diff),
            [
                ("app/src/main/java/dev/ipf/whitenoise/android/ui/FutureScreen.kt", "R.string.future_title"),
                ("app/src/main/java/dev/ipf/whitenoise/android/ui/FutureScreen.kt", "fun FutureScreen("),
                ("app/src/staging/AndroidManifest.xml", "android.permission.CAMERA"),
                ("app/src/staging/AndroidManifest.xml", "future"),
            ],
        )

    def test_added_surface_tokens_ignores_removed_and_non_app_lines(self):
        diff = "\n".join([
            "+++ b/scripts/helper.py",
            "+fun FakeScreen(",
            "+++ b/app/src/main/java/dev/ipf/whitenoise/android/ui/Old.kt",
            "-fun RemovedScreen(",
        ])
        self.assertEqual(MODULE.added_surface_tokens(diff), [])

    def test_current_composable_surface_discovery_is_exhaustive(self):
        source = "app/src/main/java/dev/ipf/whitenoise/android/ui/Future.kt"
        with ManualGuideRepo() as repo:
            repo.write(source, "@Composable\nprivate fun FutureDialog() = Unit\n\n@Composable\nfun FutureScreen() = Unit\n")
            with repo.patch_checker():
                self.assertEqual(
                    MODULE.current_composable_surfaces(),
                    {(source, "FutureDialog"), (source, "FutureScreen")},
                )

    def test_composable_discovery_accepts_multiline_suppress_with_quoted_arguments(self):
        text = '''
@Composable
@Suppress(
    "FunctionNaming",
    "LongMethod", // The comment must not terminate annotation parsing.
)
internal fun ConversationBottomBar() = Unit
'''
        self.assertEqual(MODULE.composable_names(text), {"ConversationBottomBar"})

    def test_composable_discovery_accepts_preceding_annotation_on_same_line(self):
        text = '@Suppress("unused") @Composable\nfun FutureWidget() = Unit\n'
        self.assertEqual(MODULE.composable_names(text), {"FutureWidget"})

    def test_composable_discovery_preserves_declaration_after_nested_template_string(self):
        text = 'val value: String? = null\nval label = "${value ?: "don\'t"}"\n@Composable\nfun FutureWidget() = Unit\n'
        self.assertEqual(MODULE.composable_names(text), {"FutureWidget"})

    def test_composable_discovery_ignores_comments_strings_and_non_declarations(self):
        text = '''
// @Composable fun CommentedScreen() = Unit
/* @Composable fun BlockCommentedScreen() = Unit */
val marker = "@Composable fun StringScreen() = Unit"
val callback = @Composable { Unit }

@Composable
fun RealScreen() = Unit
'''
        self.assertEqual(MODULE.composable_names(text), {"RealScreen"})

    def test_composable_discovery_accepts_opt_in_class_arguments(self):
        text = '''
@Composable
@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalFoundationApi::class,
)
private fun TimelineRow() = Unit
'''
        self.assertEqual(MODULE.composable_names(text), {"TimelineRow"})

    def test_composable_discovery_accepts_receivers_modifiers_and_type_parameters(self):
        text = '''
@Composable
private inline fun <T> BoxScope.FuturePanel(value: T) = Unit

@Composable
internal fun WhiteNoiseAppState.observeDestination() = Unit

@Composable
fun <T> GenericScreen(value: T) = Unit
'''
        self.assertEqual(
            MODULE.composable_names(text),
            {"BoxScope.FuturePanel", "WhiteNoiseAppState.observeDestination", "GenericScreen"},
        )

    def test_composable_discovery_fails_closed_for_unparsed_function_declaration(self):
        text = "@Composable\nprivate fun <T BrokenScreen(value: T) = Unit\n"
        with self.assertRaisesRegex(MODULE.ComposableDiscoveryError, "cannot parse"):
            MODULE.composable_names(text)

    def test_inventory_rejects_empty_test_ownership(self):
        errors = validate_temp_inventory({"settings_controls": [surface_entry(surface="FutureScreen", test_ids=[])]})
        self.assert_error_contains(errors, "at least one active test ID")

    def test_inventory_allows_reasoned_coverage_exception(self):
        entry = surface_entry(
            surface="FutureScreen",
            test_ids=[],
            coverage_exception="Covered by a platform-owned state with no executable app action.",
        )
        self.assertEqual(validate_temp_inventory({"settings_controls": [entry]}), [])

    def test_manifest_permission_and_entry_point_require_coverage(self):
        for category, surface, anchor in (
            ("manifest_permissions", "permission:android.permission.FUTURE", "android.permission.FUTURE"),
            ("android_entry_points", "intent:future", "future"),
        ):
            with self.subTest(category=category):
                errors = validate_temp_inventory(
                    {category: [surface_entry("AndroidManifest.xml", surface, anchor, test_ids=[])]},
                    semantic_owner_ids={category: {surface: {"MSG-001"}}},
                )
                self.assert_error_contains(errors, "at least one active test ID")

    def test_inventory_rejects_semantically_stale_owner_id(self):
        surface = "permission:android.permission.CAMERA"
        entry = surface_entry("AndroidManifest.xml", surface, "android.permission.CAMERA", ["SEC-005"])
        errors = validate_temp_inventory(
            {"manifest_permissions": [entry]},
            active_ids={"MED-004", "SEC-005"},
            semantic_owner_ids={"manifest_permissions": {surface: {"MED-004"}}},
        )
        self.assert_error_contains(errors, "expected exactly: MED-004")

    def test_vibration_permission_uses_vibration_checklist_owner(self):
        surface = "permission:android.permission.VIBRATE"
        inventory = json.loads(MODULE.INVENTORY.read_text(encoding="utf-8"))
        entry = next(item for item in inventory["categories"]["manifest_permissions"] if item["surface"] == surface)
        self.assertEqual(MODULE.SEMANTIC_OWNER_IDS["manifest_permissions"][surface], {"GRP-016"})
        self.assertEqual(entry["test_ids"], ["GRP-016"])

    def test_inventory_rejects_missing_mapped_semantic_surface(self):
        surface = "permission:android.permission.CAMERA"
        errors = validate_temp_inventory(
            {"manifest_permissions": []},
            active_ids={"MED-004"},
            semantic_owner_ids={"manifest_permissions": {surface: {"MED-004"}}},
        )
        self.assert_error_contains(errors, "mapped semantic surface is missing from manifest_permissions inventory")

    def test_semantic_owner_mapping_is_scoped_to_inventory_category(self):
        surface = "permission:android.permission.CAMERA"
        errors = validate_temp_inventory(
            {
                "manifest_permissions": [surface_entry(surface=surface, anchor="android.permission.CAMERA", test_ids=["MED-004"])],
                "settings_controls": [surface_entry(surface=surface, anchor="android.permission.CAMERA", test_ids=["SET-001"])],
            },
            active_ids={"MED-004", "SET-001"},
            semantic_owner_ids={"manifest_permissions": {surface: {"MED-004"}}},
        )
        self.assertEqual(errors, [])


if __name__ == "__main__":
    unittest.main()
