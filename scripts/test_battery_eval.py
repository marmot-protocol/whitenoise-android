"""Regression coverage for the report-only paired battery comparison."""

import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from scripts.battery_eval import METRICS, report


BASELINE = {"source_sha": "a" * 40, "target_apk_sha256": "b" * 64, "mdk_sha": "c" * 40}


def combined(comparison, order, **scenarios):
    """Build one campaign whose scenarios appear in the given key order."""
    value = campaign(comparison)
    value["scenarios"] = {name: scenarios[name] for name in order}
    return value


def campaign(comparison=False, scenario="push_idle", changes=(0, 2, -1, 1, -2)):
    """Build five synthetic pairs in alternating acquisition order."""
    idle = scenario.endswith("_idle")
    duration = 60000 if idle else 30000
    expected = 0 if idle else 5
    pairs = []
    for index, change in enumerate(changes):
        pair = []
        for arm, energy in (("a", 6_000_000), ("b", 6_000_000 * (1 + change / 100))):
            digest = hashlib.sha256(f"{comparison}:{scenario}:{index}:{arm}".encode()).hexdigest()
            pair.append({
                "arm": arm, "screen_off": True, "process_alive": True, "charging": False,
                "restored": True, "mode": "push", "permission": True, "temperature_decicelsius": 330,
                "duration_ms": duration, "received": expected, "duplicates": 0,
                "receipt_before_window_end": not idle, "recovery_attempts": 0, "capture_sha256": digest,
                "energy_uws": {"total": energy, "cpu": 1_000_000, "network": 2_000_000, "memory": 500_000},
            })
        pairs.append(pair if index % 2 == 0 else pair[::-1])
    return {
        "schema": 1,
        "method": "perfetto",
        "network": "wifi",
        "device": {"model": "Pixel 9a", "api": 37, "build": "google/test-fingerprint"},
        "fixture_sha256": "d" * 64,
        "a": BASELINE.copy(),
        "b": {**BASELINE, "target_apk_sha256": "e" * 64} if comparison else BASELINE.copy(),
        "scenarios": {scenario: {
            "window_ms": duration, "expected_messages": expected, "max_recovery_attempts": 0, "pairs": pairs,
        }},
    }


class BatteryEvalTest(unittest.TestCase):
    """Report contract for paired battery campaigns."""

    def setUp(self):
        """Give each test a private directory for campaign and evidence files."""
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.directory = Path(temp.name)

    def write(self, value, name="campaign.json"):
        """Write a campaign or evidence file as JSON and return its path."""
        path = self.directory / name
        path.write_text(json.dumps(value), encoding="utf-8")
        return path

    def test_same_apk_calibrates_and_comparison_uses_paired_noise(self):
        """A/A sets the noise floor and A/B changes are classified against it."""
        aa = self.write(campaign(), "calibration.json")
        calibration = report(aa)["scenarios"]["push_idle"]
        self.assertEqual("calibrated", calibration["status"])
        self.assertAlmostEqual(2, calibration["noise_floor_percent"])
        self.assertEqual(100, calibration["median_a"]["total"])
        self.assertEqual([0, 2, -1, 1, -2], [round(change, 9) for change in calibration["paired_change_percent"]])
        for change, expected in ((-10, "lower_energy"), (1, "within_noise"), (10, "higher_energy")):
            with self.subTest(change=change):
                ab = self.write(campaign(True, changes=(change,) * 5))
                result = report(ab, aa)["scenarios"]["push_idle"]
                self.assertEqual(expected, result["status"])
                self.assertAlmostEqual(change, result["median_change_percent"])

    def test_rejects_balanced_but_non_alternating_acquisition_order(self):
        """Balanced counts do not protect captures grouped in the same acquisition order."""
        value = campaign()
        pairs = value["scenarios"]["push_idle"]["pairs"]
        pairs[:] = [pairs[index] for index in (0, 2, 4, 1, 3)]

        result = report(self.write(value))["scenarios"]["push_idle"]

        self.assertEqual({"status": "inconclusive", "reason": "unbalanced_order"}, result)

    def test_event_energy_accepts_traces_that_cover_the_fixed_slice(self):
        """Event energy over one fixed slice tolerates ordinary trace-length variation between arms."""
        aa = campaign(scenario="push_burst")
        baseline, candidate = aa["scenarios"]["push_burst"]["pairs"][0]
        baseline.update(duration_ms=30008)
        candidate.update(duration_ms=30029)
        calibration = self.write(aa, "calibration.json")
        self.assertEqual("calibrated", report(calibration)["scenarios"]["push_burst"]["status"])

        ab = campaign(True, "push_burst", (10,) * 5)
        for pair in ab["scenarios"]["push_burst"]["pairs"]:
            pair[0].update(duration_ms=30017)
            pair[1].update(duration_ms=30003)
        result = report(self.write(ab), calibration)["scenarios"]["push_burst"]
        self.assertEqual("higher_energy", result["status"])

    def test_event_energy_rejects_traces_shorter_than_the_slice(self):
        """A trace that ends before the fixed slice cannot supply its energy or delivery evidence."""
        for scenario in ("push_burst", "reconnect"):
            with self.subTest(scenario=scenario):
                value = campaign(scenario=scenario)
                config = value["scenarios"][scenario]
                if scenario == "reconnect":
                    config["max_recovery_attempts"] = 2
                config["pairs"][0][1].update(duration_ms=29990)

                result = report(self.write(value))["scenarios"][scenario]
                self.assertEqual({"status": "inconclusive", "reason": "slice_not_covered"}, result)

    def test_event_traces_may_run_past_the_slice_by_more_than_five_percent(self):
        """Only idle traces get the 5% duration limit, event traces just have to cover the slice."""
        value = campaign(scenario="push_burst")
        value["scenarios"]["push_burst"]["pairs"][0][0].update(duration_ms=31501)
        self.assertEqual("calibrated", report(self.write(value))["scenarios"]["push_burst"]["status"])

        value = campaign()
        value["scenarios"]["push_idle"]["pairs"][0][0].update(duration_ms=63001)
        result = report(self.write(value))["scenarios"]["push_idle"]
        self.assertEqual({"status": "inconclusive", "reason": "invalid_measurement_window"}, result)

    def test_macrobenchmark_event_energy_must_span_exactly_the_slice(self):
        """Whole-trace benchmark energy is a fixed slice only when the trace equals the window."""
        value = campaign(scenario="push_burst")
        value["method"] = "macrobenchmark"
        sample = value["scenarios"]["push_burst"]["pairs"][0][0]
        del sample["energy_uws"]
        sample.update(benchmark_json="unused-benchmarkData.json", duration_ms=30008)

        result = report(self.write(value))["scenarios"]["push_burst"]
        self.assertEqual({"status": "inconclusive", "reason": "unsliced_event_energy"}, result)

    def test_invalid_scenario_does_not_reserve_captures_of_a_valid_one(self):
        """Capture digests from a rejected scenario never invalidate another scenario, in either key order."""
        idle = campaign()["scenarios"]["push_idle"]
        burst = campaign(scenario="push_burst")["scenarios"]["push_burst"]
        burst["pairs"][0][0]["capture_sha256"] = idle["pairs"][0][0]["capture_sha256"]
        burst["pairs"][-1][1].update(charging=True)
        for order in (("push_burst", "push_idle"), ("push_idle", "push_burst")):
            with self.subTest(order=order):
                value = campaign()
                value["scenarios"] = {"push_burst": burst, "push_idle": idle}
                value["scenarios"] = {key: value["scenarios"][key] for key in order}

                result = report(self.write(value))["scenarios"]
                self.assertEqual("calibrated", result["push_idle"]["status"])
                self.assertEqual("inconclusive", result["push_burst"]["status"])

    def test_unstable_calibration_does_not_reserve_captures_of_a_valid_one(self):
        """An A/A scenario that fails calibration stability never invalidates another, in either order."""
        idle = campaign()["scenarios"]["push_idle"]
        burst = campaign(scenario="push_burst", changes=(0, 1, 2, 0, 90))["scenarios"]["push_burst"]
        burst["pairs"][0][0]["capture_sha256"] = idle["pairs"][0][0]["capture_sha256"]
        for order in (("push_burst", "push_idle"), ("push_idle", "push_burst")):
            with self.subTest(order=order):
                value = combined(False, order, push_burst=burst, push_idle=idle)

                result = report(self.write(value))["scenarios"]
                self.assertEqual("calibrated", result["push_idle"]["status"])
                self.assertEqual("unstable_calibration", result["push_burst"]["reason"])

    def test_uncalibrated_comparison_does_not_reserve_captures_of_a_valid_one(self):
        """An A/B scenario without a matching calibration never invalidates another, in either order."""
        calibration = self.write(campaign(), "calibration.json")
        idle = campaign(True, changes=(10,) * 5)["scenarios"]["push_idle"]
        burst = campaign(True, "push_burst")["scenarios"]["push_burst"]
        burst["pairs"][0][0]["capture_sha256"] = idle["pairs"][0][0]["capture_sha256"]
        for order in (("push_burst", "push_idle"), ("push_idle", "push_burst")):
            with self.subTest(order=order):
                value = combined(True, order, push_burst=burst, push_idle=idle)

                result = report(self.write(value), calibration)["scenarios"]
                self.assertEqual("higher_energy", result["push_idle"]["status"])
                self.assertEqual("missing_or_mismatched_calibration", result["push_burst"]["reason"])

    def test_capture_shared_by_two_results_rejects_both_in_either_order(self):
        """When two scenarios with results share a capture, neither keeps its result."""
        idle = campaign()["scenarios"]["push_idle"]
        burst = campaign(scenario="push_burst")["scenarios"]["push_burst"]
        burst["pairs"][0][0]["capture_sha256"] = idle["pairs"][0][0]["capture_sha256"]
        reused = {"status": "inconclusive", "reason": "reused_capture"}
        for order in (("push_burst", "push_idle"), ("push_idle", "push_burst")):
            with self.subTest(order=order):
                value = combined(False, order, push_burst=burst, push_idle=idle)

                result = report(self.write(value))["scenarios"]
                self.assertEqual({"push_burst": reused, "push_idle": reused}, result)

    def test_comparison_rejects_a_calibration_its_own_report_rejects_for_reuse(self):
        """An A/A scenario that shares a capture with another A/A scenario cannot calibrate A/B."""
        idle = campaign()["scenarios"]["push_idle"]
        burst = campaign(scenario="push_burst")["scenarios"]["push_burst"]
        burst["pairs"][0][0]["capture_sha256"] = idle["pairs"][0][0]["capture_sha256"]
        calibration = self.write(combined(False, ("push_idle", "push_burst"), push_idle=idle, push_burst=burst),
                                 "calibration.json")
        self.assertEqual("reused_capture", report(calibration)["scenarios"]["push_idle"]["reason"])

        result = report(self.write(campaign(True, changes=(10,) * 5)), calibration)["scenarios"]["push_idle"]
        self.assertEqual("unusable_calibration", result["reason"])

    def test_comparison_rejects_a_capture_shared_with_its_calibration(self):
        """An A/B verdict cannot reuse a capture from the A/A run it is measured against."""
        aa = campaign()
        calibration = self.write(aa, "calibration.json")
        ab = campaign(True, changes=(10,) * 5)
        shared = aa["scenarios"]["push_idle"]["pairs"][0][0]["capture_sha256"]
        ab["scenarios"]["push_idle"]["pairs"][0][0]["capture_sha256"] = shared

        result = report(self.write(ab), calibration)["scenarios"]["push_idle"]
        self.assertEqual({"status": "inconclusive", "reason": "reused_capture"}, result)

    def test_delivery_failure_surfaces_without_a_rail_sample(self):
        """A failed delivery is reported with per-arm counts and no energy verdict."""
        aa = self.write(campaign(scenario="push_burst"), "calibration.json")
        ab = campaign(True, "push_burst", (-10,) * 5)
        sample = ab["scenarios"]["push_burst"]["pairs"][0][1]
        sample.update(received=0, receipt_before_window_end=False, energy_uws=None)
        result = report(self.write(ab), aa)["scenarios"]["push_burst"]
        self.assertEqual("delivery_failed", result["status"])
        self.assertEqual({"a": 0, "b": 1}, result["delivery_failures"])
        self.assertNotIn("median_change_percent", result)

    def test_calibration_must_share_apk_and_be_repeatable(self):
        """A/A needs one APK in both arms and a repeatable energy range."""
        self.assertEqual("artifact_mismatch", report(self.write(campaign(True)))["reason"])
        unstable = self.write(campaign(changes=(0, 1, 2, 0, 90)), "calibration.json")
        ab = self.write(campaign(True))
        self.assertEqual("unusable_calibration", report(ab, unstable)["scenarios"]["push_idle"]["reason"])

    def test_rejects_confounders_and_capture_reuse(self):
        """Posture, reuse, window, rail and temperature problems make a scenario inconclusive."""
        for code, mutate in (
            ("invalid_device_posture", lambda a, b: b.update(charging=True)),
            ("reused_capture", lambda a, b: b.update(capture_sha256=a["capture_sha256"])),
            ("invalid_measurement_window", lambda a, b: b.update(duration_ms=45000)),
            ("invalid_rail_energy", lambda a, b: b["energy_uws"].update(total=None)),
            ("temperature_spread", lambda a, b: b.update(temperature_decicelsius=351)),
        ):
            with self.subTest(code=code):
                value = campaign()
                mutate(*value["scenarios"]["push_idle"]["pairs"][0])
                result = report(self.write(value))["scenarios"]["push_idle"]
                self.assertEqual({"status": "inconclusive", "reason": code}, result)

    def test_calibration_rejects_a_different_fixture_or_workload(self):
        """A/B is compared only against an A/A run with the same fixture and workload."""
        aa = self.write(campaign(), "calibration.json")
        ab = campaign(True)
        ab["fixture_sha256"] = "e" * 64
        self.assertEqual("calibration_mismatch", report(self.write(ab), aa)["reason"])
        ab = campaign(True)
        ab["scenarios"]["push_idle"]["window_ms"] = 61000
        result = report(self.write(ab), aa)["scenarios"]["push_idle"]
        self.assertEqual("missing_or_mismatched_calibration", result["reason"])

    def test_reads_and_verifies_macrobenchmark_iteration_values(self):
        """Macrobenchmark energy is read from digest-verified one-iteration benchmark files."""
        value = campaign()
        value["method"] = "macrobenchmark"
        device = value["device"]
        for index, pair in enumerate(value["scenarios"]["push_idle"]["pairs"]):
            for sample in pair:
                energy = sample.pop("energy_uws")
                data = {
                    "context": {"build": {
                        "model": device["model"], "fingerprint": device["build"], "version": {"sdk": device["api"]},
                    }},
                    "benchmarks": [{
                        "name": "idleWithNativePushPower",
                        "className": "dev.ipf.whitenoise.android.benchmark.BackgroundIdleBenchmark",
                        "repeatIterations": 1,
                        "thermalThrottleSleepSeconds": 0,
                        "totalRunTimeNs": index * 2 + (sample["arm"] == "b"),
                        "metrics": {v: {"runs": [energy[k]], "median": -1} for k, v in METRICS.items()},
                    }],
                }
                evidence = self.write(data, f"{index}-{sample['arm']}-benchmarkData.json")
                sample["benchmark_json"] = evidence.name
                sample["capture_sha256"] = hashlib.sha256(evidence.read_bytes()).hexdigest()
        manifest = self.write(value)
        self.assertEqual("calibrated", report(manifest)["scenarios"]["push_idle"]["status"])
        evidence.write_text("{}", encoding="utf-8")
        self.assertEqual("capture_digest_mismatch", report(manifest)["scenarios"]["push_idle"]["reason"])

    def test_cli_is_report_only_even_for_unusable_evidence(self):
        """The command reports unusable evidence without failing or echoing private input."""
        sample = self.write({"private": "fixture text"})
        run = subprocess.run(
            [sys.executable, str(Path(__file__).with_name("battery_eval.py")), str(sample)],
            capture_output=True, text=True, check=True,
        )
        self.assertTrue(json.loads(run.stdout)["report_only"])
        self.assertNotIn("fixture text", run.stdout)


if __name__ == "__main__":
    unittest.main()
