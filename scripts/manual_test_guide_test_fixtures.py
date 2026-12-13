"""Shared fixtures and temporary repository helpers for manual test guide tests."""

from contextlib import ExitStack, contextmanager
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

from scripts import check_manual_test_guide as checker
from scripts import manual_test_fragments as fragments

FIRST = "1. [ ] **MSG-001 — Send text** — Send hello → **Expected:** Hello appears once"
SECOND = "1. [ ] **MSG-002 — Send media** — Send a photo → **Expected:** Photo appears once"
SECOND_2 = SECOND.replace("1.", "2.", 1)
SOURCE = "app/src/main/java/Foo.kt"
OTHER = "app/src/main/java/Bar.kt"
KEEP_DEFAULT = object()

_GUIDE_TEMPLATE = """\
# White Noise Android manual release testing
## How to use this guide
## Safety and test-data rules
## Test matrix and prerequisites
## Smoke pass
## Full release checklist
| Prefix | Area |
|---|---|
| `MSG` | Messages |
### Messages
{body}
## Report a failure
## Maintainer coverage map
## Retired IDs
| ID | Retired in | Reason | Superseded by |
|---|---|---|---|
"""


def guide(*items: str) -> str:
    """Return a full manual guide document with the given checklist items as the Messages section body."""
    return _GUIDE_TEMPLATE.format(body="\n".join(items))


def case_fragment(line: str, legacy_sha256: str = "none") -> str:
    """Return a case fragment file body: a legacy-sha256 comment followed by the one checklist line."""
    return f"<!-- legacy-sha256: {legacy_sha256} -->\n\n{line}\n"


def surface_entry(
    source: str = "screen.kt",
    surface: str = "FooScreen",
    anchor: str | None = None,
    test_ids: list[str] | None = None,
    **extra,
) -> dict:
    """Return one surface inventory entry (anchor defaults to the surface, test_ids to MSG-001; extras pass through)."""
    return {
        "surface": surface,
        "source": source,
        "anchor": surface if anchor is None else anchor,
        "test_ids": ["MSG-001"] if test_ids is None else list(test_ids),
        **extra,
    }


class ManualGuideTestCase(unittest.TestCase):
    """Base test case adding an assertion over checker error lists."""
    def assert_error_contains(self, errors: list[str], *needles: str) -> None:
        """Assert that at least one error contains every needle."""
        self.assertTrue(any(all(needle in error for needle in needles) for error in errors), errors)


class ManualGuideRepo:
    """Disposable repository layout with git, fragment, and checker-patching helpers."""

    def __init__(self, *, default_inputs: bool = False):
        """Create the temporary root; with default_inputs also write a one-item guide, inventory and both sources."""
        self._temp = tempfile.TemporaryDirectory()
        self.root = Path(self._temp.name)
        self.inventory: dict | None = None
        if default_inputs:
            self.write_guide(FIRST)
            self.inventory = {
                "categories": {
                    "composable_surfaces": [
                        surface_entry(SOURCE, anchor="fun FooScreen("),
                        surface_entry(OTHER, anchor="fun FooScreen("),
                    ]
                },
                "discovery_exceptions": [{"surface": "global", "reason": "No user-facing surface"}],
            }
            self.write_inventory()
            self.write(SOURCE, "fun FooScreen() {}")
            self.write(OTHER, "fun FooScreen() {}")

    def cleanup(self) -> None:
        """Delete the temporary repository directory."""
        self._temp.cleanup()

    def __enter__(self) -> "ManualGuideRepo":
        """Return the repository so it can be used as a context manager."""
        return self

    def __exit__(self, *_exc) -> None:
        """Delete the temporary repository directory on exit, without suppressing exceptions."""
        self.cleanup()

    def write(self, path: str | Path, content: str | dict | list) -> Path:
        """Write text or JSON-encoded content under the root, creating parent directories, and return the path."""
        destination = self.root / path
        destination.parent.mkdir(parents=True, exist_ok=True)
        text = content if isinstance(content, str) else json.dumps(content)
        destination.write_text(text, encoding="utf-8")
        return destination

    def write_guide(self, *items: str, suffix: str = "") -> Path:
        """Write the manual guide built from the given items plus an optional suffix and return its path."""
        return self.write(fragments.GUIDE_PATH, guide(*items) + suffix)

    def write_inventory(self, data: object | None = None) -> Path:
        """Write the given inventory, or the repository's own inventory when None, and return its path."""
        return self.write(fragments.INVENTORY_PATH, self.inventory if data is None else data)

    def case_path(self, test_id: str = "MSG-001") -> Path:
        """Return the path of a test case's fragment file; nothing is created."""
        return self.root / fragments.CASE_DIR / f"{test_id}.md"

    def surface_path(self, source: str = SOURCE) -> Path:
        """Return the path of a source's surface fragment file; nothing is created."""
        return self.root / fragments.SURFACE_DIR / f"{source}.json"

    def write_case(self, test_id: str, line: str, *, legacy_sha256: str = "none") -> Path:
        """Write one case fragment file with the given line and legacy hash and return its path."""
        return self.write(f"{fragments.CASE_DIR}/{test_id}.md", case_fragment(line, legacy_sha256))

    def replace_in_case(self, old: str, new: str, *, test_id: str = "MSG-001") -> Path:
        """Rewrite a case fragment in place, replacing every occurrence of old with new, and return its path."""
        path = self.case_path(test_id)
        path.write_text(path.read_text(encoding="utf-8").replace(old, new), encoding="utf-8")
        return path

    def edit_surface(self, mutator, *, source: str = SOURCE) -> dict:
        """Load a surface fragment, apply the mutator to the parsed data, write it back and return the mutated data."""
        path = self.surface_path(source)
        data = json.loads(path.read_text(encoding="utf-8"))
        mutator(data)
        path.write_text(json.dumps(data), encoding="utf-8")
        return data

    def add_surface_test_id(self, test_id: str, *, source: str = SOURCE) -> dict:
        """Append a test id to the first composable surface of a surface fragment and return the updated data."""
        return self.edit_surface(
            lambda data: data["categories"]["composable_surfaces"][0]["test_ids"].append(test_id),
            source=source,
        )

    def seed(self, source: str = SOURCE) -> None:
        """Extract the MSG-001 case fragment and the source's surface fragment from the current guide and inventory."""
        fragments.extract_case(self.root, "MSG-001")
        fragments.extract_source(self.root, source)

    def git(self, *args: str) -> str:
        """Run git in the repository root and return its stripped stdout; raises on a non-zero exit."""
        return subprocess.run(["git", *args], cwd=self.root, text=True, capture_output=True, check=True).stdout.strip()

    def commit(self, message: str) -> str:
        """Stage everything, commit with the message and return the new HEAD sha."""
        self.git("add", ".")
        self.git("commit", "-qm", message)
        return self.git("rev-parse", "HEAD")

    def init_git(self) -> str:
        """Create disposable history without background writers racing temporary-directory cleanup."""
        self.git("init", "-q", "-b", "main")
        for key, value in (
            ("maintenance.auto", "false"),
            ("user.name", "Fixture"),
            ("user.email", "fixture@example.invalid"),
            ("commit.gpgsign", "false"),
        ):
            self.git("config", key, value)
        return self.commit("legacy inputs")

    @contextmanager
    def patch_checker(self, *, inventory_path: Path | None = None, **extra):
        """Patch the checker's paths to this repo plus each extra attribute, skipping KEEP_DEFAULT values; restored on exit."""
        with ExitStack() as stack:
            stack.enter_context(mock.patch.object(checker, "ROOT", self.root))
            stack.enter_context(mock.patch.object(checker, "GUIDE", self.root / fragments.GUIDE_PATH))
            stack.enter_context(
                mock.patch.object(checker, "INVENTORY", inventory_path or self.root / fragments.INVENTORY_PATH)
            )
            for name, value in extra.items():
                if value is not KEEP_DEFAULT:
                    stack.enter_context(mock.patch.object(checker, name, value))
            yield

    def collect_errors(self, fn, *args, **patch_kwargs) -> list[str]:
        """Call a checker validator with the given args and a fresh error list under patch_checker and return that list."""
        errors: list[str] = []
        with self.patch_checker(**patch_kwargs):
            fn(*args, errors)
        return errors

    def fragment_maintenance_errors(
        self, base: str, source: str = SOURCE, case_id: str = "MSG-001", *, surface_source: str | None = None
    ) -> list[str]:
        """Return the fragment-maintenance errors for a change touching the source, case and surface fragments against base."""
        changed = {source, f"{fragments.CASE_DIR}/{case_id}.md", f"{fragments.SURFACE_DIR}/{surface_source or source}.json"}
        return self.collect_errors(checker.validate_fragment_maintenance, base, changed)

    def changed_surface_errors(self, base: str) -> list[str]:
        """Return the changed-surface-contract errors against base."""
        return self.collect_errors(checker.validate_changed_surface_contract, base)

    def history_errors(self, base: str, active: set[str], retired: set[str] | None = None, **extra) -> list[str]:
        """Return the history errors against base for the given active and retired id sets."""
        return self.collect_errors(checker.validate_history, base, active, set() if retired is None else retired, **extra)


def validate_temp_inventory(
    categories: dict[str, list[dict]] | None = None,
    *,
    raw: dict | None = None,
    files: dict[str, str] | None = None,
    active_ids: set[str] | None = None,
    required_categories=frozenset(),
    semantic_owner_ids=KEEP_DEFAULT,
) -> list[str]:
    """Return errors from validating an inventory in a throwaway repo; KEEP_DEFAULT keeps the checker's own semantic owners."""
    with ManualGuideRepo() as repo:
        if files is None and categories is not None:
            anchors: dict[str, list[str]] = {}
            for entries in categories.values():
                for entry in entries:
                    anchors.setdefault(entry["source"], []).append(entry["anchor"])
            files = {source: "\n".join(values) for source, values in anchors.items()}
        for path, content in (files or {}).items():
            repo.write(path, content)
        inventory = repo.write("inventory.json", {"categories": categories} if raw is None else raw)
        return repo.collect_errors(
            checker.validate_inventory,
            {"MSG-001"} if active_ids is None else active_ids,
            inventory_path=inventory,
            REQUIRED_INVENTORY_CATEGORIES=required_categories,
            SEMANTIC_OWNER_IDS=semantic_owner_ids,
        )
