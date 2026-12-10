"""Offline tests: python -I tools/test_radio_learn.py (no Gradle or network)."""
import contextlib
import copy
from datetime import date
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

# Isolated Python does not put the script directory on sys.path.
sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import radio_learn as learn


FIELDS = ["session", "m", "owner", "seg", "floor", "x", "y", "nScans", "t_ms", "part", "outdoor", "ap_idx", "rssi"]
BSSIDS = [f"00:00:00:00:00:{i:02x}" for i in range(10)]


def row(rssi=-60, n=2, x=10, y=30, floor=1, count=8):
    return dict(floor=floor, x=x, y=y, n=n, aps={b: rssi for b in BSSIDS[:count]})


def phone(rssi=-60, **kwargs):
    r = row(rssi, **kwargs)
    return dict(f=r["floor"], x=r["x"], y=r["y"], n=r["n"], ap=r["aps"])


def radio_map(fields=None, crowd=True):
    fields = FIELDS if fields is None else fields
    calibration = dict(session=0, m=4, owner=4, seg=8, floor=1, x=10, y=30, nScans=2,
                       t_ms=25000, part=7, outdoor=0, ap_idx=list(range(8)), rssi=[-60.0] * 8)
    old_crowd = dict(calibration, session=1, m=90, owner=90)
    return dict(sessions=["calibration", "crowd"] if crowd else ["calibration"], bssids=BSSIDS[:8],
                fields=fields, points=[[r[f] for f in fields] for r in ([calibration, old_crowd] if crowd else [calibration])])


def report(median="3.0", p90="8.0", floor="99.0", second=None):
    metrics = [(median, p90, floor), second or (median, p90, floor)]
    return "\n".join(f"| {config} | 100 | {m} | {p} | {f} % | 0 |"
                     for config, (m, p, f) in zip(learn.GATE_CONFIGS, metrics))


class AggregationTests(unittest.TestCase):
    def test_minimum_rows(self):
        self.assertEqual(learn.aggregate([row(), row()]), ([], 1))
        fps, cells = learn.aggregate([row(), row(), row()])
        self.assertEqual((len(fps), cells, fps[0]["nScans"]), (1, 1, 6))

    def test_minimum_bssids(self):
        self.assertEqual(learn.aggregate([row(count=7)] * 3)[0], [])

    def test_bssid_requires_two_rows(self):
        rows = [row(), row(), row()]
        rows[0]["aps"][BSSIDS[8]] = -55
        rows[0]["aps"][BSSIDS[9]] = -63
        rows[1]["aps"][BSSIDS[9]] = -65
        fps, _ = learn.aggregate(rows)
        self.assertNotIn(BSSIDS[8], fps[0]["aps"])
        self.assertEqual(fps[0]["aps"][BSSIDS[9]], -64)

    def test_median_of_row_means_not_scan_weighted(self):
        rows = [row(-60, n=100), row(-62), row(-67)]
        before = copy.deepcopy(rows)
        fp = learn.aggregate(rows)[0][0]
        self.assertEqual(set(fp["aps"].values()), {-62})
        self.assertEqual(fp["nScans"], 104)
        self.assertEqual(rows, before)

    def test_even_row_median(self):
        fp = learn.aggregate([row(v) for v in (-60, -62, -64, -66)])[0][0]
        self.assertEqual(set(fp["aps"].values()), {-63})

    def test_poisoned_row_ignored_and_medians_recomputed(self):
        rows = [row(-60, x=10), row(-61, x=10.2), row(-62, x=9.8), row(-25, n=1000, x=10.8)]
        fp = learn.aggregate(rows)[0][0]
        self.assertEqual(set(fp["aps"].values()), {-61})
        self.assertEqual(fp["nScans"], 6)
        self.assertAlmostEqual(fp["x"], 10)

    def test_threshold_rechecked_after_outlier(self):
        self.assertEqual(learn.aggregate([row(-60), row(-61), row(-25)])[0], [])

    def test_rounding_floor_and_position(self):
        rows = [row(x=9.2, y=29.2), row(x=10, y=30), row(x=10.8, y=30.8), row(floor=2)]
        fps, cells = learn.aggregate(rows)
        self.assertEqual((len(fps), cells), (1, 2))
        self.assertEqual((fps[0]["x"], fps[0]["y"]), (10, 30))

    def test_batch_selection_and_source_count(self):
        batches = {"1": [phone()] * 3, "2": [phone()], "3": [phone()], "named": [phone()]}
        odd = learn.batch_rows(batches, "odd")
        self.assertEqual(len(odd), 4)
        self.assertEqual(learn.aggregate(odd)[0], [])
        self.assertEqual(len(learn.batch_rows(batches, "even")), 1)
        self.assertEqual(len(learn.aggregate(learn.batch_rows(batches))[0]), 1)

    def test_single_batch_cannot_inflate_ap_support(self):
        batches = {str(i): [phone()] for i in range(3)}
        extra = phone()
        extra["ap"][BSSIDS[8]] = -55
        batches["0"] = [extra, extra]
        fp = learn.aggregate(learn.batch_rows(batches))[0][0]
        self.assertNotIn(BSSIDS[8], fp["aps"])
        self.assertEqual(fp["nScans"], 8)

    def test_invalid_input_is_rejected(self):
        for bad in (phone(x=float("nan")), phone(n=0), dict(phone(), ap={"ap": "secret"})):
            with self.assertRaises(ValueError):
                learn.batch_rows({"1": [bad]})


class MergeTests(unittest.TestCase):
    def test_replaces_crowd_preserves_calibration_and_input(self):
        radio = radio_map()
        before = copy.deepcopy(radio)
        fps, _ = learn.aggregate([row()] * 3 + [row(floor=2)] * 3)
        merged, added, dropped = learn.merge_map(radio, fps)
        self.assertEqual(merged["sessions"], ["calibration", "crowd"])
        self.assertEqual(merged["points"][0], radio["points"][0])
        self.assertEqual(len(merged["points"]), 3)
        for m, p in enumerate(merged["points"][1:], 91):
            values = dict(zip(FIELDS, p))
            self.assertEqual((values["session"], values["m"], values["owner"]), (1, m, m))
            self.assertTrue(all(values[f] == 0 for f in ("seg", "t_ms", "part", "outdoor")))
        self.assertEqual((added, dropped), ({1: 1, 2: 1}, 0))
        self.assertEqual(radio, before)

    def test_unknown_bssids_dropped(self):
        fp = learn.aggregate([row(count=10)] * 3)[0]
        merged, added, dropped = learn.merge_map(radio_map(), fp)
        values = dict(zip(FIELDS, merged["points"][-1]))
        self.assertEqual((added, dropped), ({1: 1}, 2))
        self.assertEqual(values["ap_idx"], list(range(8)))
        self.assertEqual(values["rssi"], [-60.0] * 8)
        self.assertEqual(merged["bssids"], BSSIDS[:8])

    def test_too_few_known_bssids(self):
        radio = radio_map()
        radio["bssids"] = BSSIDS[:7]
        merged, added, dropped = learn.merge_map(radio, learn.aggregate([row()] * 3)[0])
        self.assertEqual((len(merged["points"]), added, dropped), (1, {}, 1))

    def test_fields_order_honoured(self):
        fields = list(reversed(FIELDS))
        radio = radio_map(fields)
        merged, _, _ = learn.merge_map(radio, learn.aggregate([row()] * 3)[0])
        self.assertEqual(merged["fields"], fields)
        self.assertEqual(merged["points"][0], radio["points"][0])
        p = dict(zip(fields, merged["points"][-1]))
        self.assertEqual((p["session"], p["m"], p["nScans"], p["floor"]), (1, 91, 6, 1))

    def test_append_session_and_empty_replacement(self):
        radio = radio_map(crowd=False)
        merged, _, _ = learn.merge_map(radio, [])
        self.assertEqual(merged["sessions"], ["calibration", "crowd"])
        self.assertEqual(merged["points"], radio["points"])
        baseline, _, _ = learn.merge_map(radio_map(), [])
        self.assertEqual(len(baseline["points"]), 1)


class GateTests(unittest.TestCase):
    def test_parse_ignores_even_part_summary(self):
        text = report() + "\n| Fused, one scan per 30 s, even parts | 1 | 100 | 200 | 1 % |"
        self.assertEqual(set(learn.parse_benchmark(text)), set(learn.GATE_CONFIGS))

    def test_parse_ignores_later_sample_quality_table(self):
        summary = report()
        text = "# Positioning replay\n\n" + summary + "\n\n## Crowd-learning samples\n\n" + report("20", "30", "40")
        self.assertEqual(learn.parse_benchmark(text), learn.parse_benchmark(summary))

    def test_gate_boundaries(self):
        learn.check_quality(learn.parse_benchmark(report()), learn.parse_benchmark(report("3.3", "9.5", "98.5")))
        for values in (("3.4", "8", "99"), ("3", "9.6", "99"), ("3", "8", "98.4")):
            for text in (report(*values), report(second=values)):
                with self.assertRaises(RuntimeError):
                    learn.check_quality(learn.parse_benchmark(report()), learn.parse_benchmark(text))

    def test_missing_empty_or_nonfinite_report_rejected(self):
        for text in ("", report(median="NaN"), report().replace("| 100 |", "| 0 |"), report() + "\n" + report()):
            with self.assertRaises(ValueError):
                learn.parse_benchmark(text)

    def test_map_transaction_and_rollback(self):
        original = b"  " + learn.map_bytes(radio_map())
        baseline = learn.merge_map(radio_map(), [])[0]
        merged = learn.merge_map(radio_map(), learn.aggregate([row()] * 3)[0])[0]
        for outcome in ("pass", "regression", "baseline_failure", "merge_failure", "interrupt"):
            with self.subTest(outcome=outcome), tempfile.TemporaryDirectory(dir=Path(__file__).parent) as tmp:
                path = Path(tmp) / "wifi.json"
                path.write_bytes(original)
                seen = []

                def benchmark(_):
                    seen.append(json.loads(path.read_bytes()))
                    if outcome == "baseline_failure" or (outcome == "merge_failure" and len(seen) == 2):
                        raise RuntimeError("Benchmark failed")
                    if outcome == "interrupt":
                        raise KeyboardInterrupt()
                    return learn.parse_benchmark(report(median="4" if outcome == "regression" and len(seen) == 2 else "3"))

                with patch.object(learn, "run_benchmark", side_effect=benchmark), patch("sys.stdout", new=io.StringIO()), patch("sys.stderr", new=io.StringIO()):
                    if outcome == "pass":
                        learn.install_map(path, original, baseline, merged, check=True)
                        self.assertEqual(json.loads(path.read_bytes()), merged)
                    else:
                        with self.assertRaises((RuntimeError, KeyboardInterrupt)):
                            learn.install_map(path, original, baseline, merged, check=True)
                        self.assertEqual(path.read_bytes(), original)
                self.assertEqual(path.with_name("wifi.json.prev").read_bytes(), original)
                self.assertEqual(seen[0], baseline)
                if len(seen) == 2:
                    self.assertEqual(seen[1], merged)
                self.assertEqual(sorted(p.name for p in Path(tmp).iterdir()), ["wifi.json", "wifi.json.prev"])

    def test_stale_report_cannot_pass_skipped_benchmark(self):
        with tempfile.TemporaryDirectory(dir=Path(__file__).parent) as tmp:
            root = Path(tmp)
            path = root / "app/build/validation/positioning.md"
            path.parent.mkdir(parents=True)
            path.write_text(report())
            with patch.object(learn.subprocess, "run") as run, patch.object(learn, "gradle_directory", contextlib.nullcontext):
                with self.assertRaises(RuntimeError):
                    learn.run_benchmark(root)
                self.assertIn("--rerun", run.call_args.args[0])
            self.assertFalse(path.exists())

    def test_subst_removed_on_failure(self):
        with patch.object(learn.os, "name", "nt"), patch.object(learn, "Path", side_effect=lambda p: p), patch.object(learn.os.path, "exists", return_value=False), patch.object(learn.subprocess, "run", return_value=subprocess.CompletedProcess([], 0)) as run:
            # A string avoids platform-dependent Path construction in the mock setup.
            with self.assertRaises(RuntimeError):
                with learn.gradle_directory("C:/non-ascii-\u00e9/repo"):
                    raise RuntimeError("Benchmark failed")
            self.assertEqual(run.call_args_list[0].args[0], ["subst", "Z:", "C:/non-ascii-\u00e9/repo"])
            self.assertEqual(run.call_args_list[-1].args[0], ["subst", "Z:", "/d"])


class InputAndCliTests(unittest.TestCase):
    def test_paged_rest(self):
        wire = dict(row(), day="2026-12-10")
        with patch.object(learn, "rest", side_effect=[[wire] * 1000, [wire]]) as rest:
            rows = learn.fetch_rows(("url", "secret"), date(2026, 12, 10))
        self.assertEqual(len(rows), 1001)
        self.assertIn("day=gte.2026-08-12", rest.call_args_list[0].args[2])
        self.assertEqual(rest.call_args_list[0].args[3], {"Range-Unit": "items", "Range": "0-999"})
        self.assertEqual(rest.call_args_list[1].args[3]["Range"], "1000-1999")

    def test_exact_page_reads_final_empty_page(self):
        with patch.object(learn, "rest", side_effect=[[dict(row(), day="2026-12-10")] * 1000, []]) as rest:
            self.assertEqual(len(learn.fetch_rows(("url", "secret"))), 1000)
        self.assertEqual(rest.call_count, 2)

    def test_daily_flood_cannot_outweigh_three_honest_days(self):
        poisoned = [dict(row(-25), day="2026-12-07")] * 100
        honest = [dict(row(rssi), day=day) for rssi, day in
                  ((-60, "2026-12-08"), (-61, "2026-12-09"), (-62, "2026-12-10"))]
        with patch.object(learn, "rest", return_value=poisoned + honest):
            rows = learn.fetch_rows(("url", "secret"), date(2026, 12, 10))
        self.assertEqual(learn.aggregate(rows[:100])[0], [])
        fp = learn.aggregate(rows)[0][0]
        self.assertEqual(set(fp["aps"].values()), {-61})
        self.assertEqual(fp["nScans"], 6)

    def test_publish_requires_check(self):
        with patch("sys.stderr", new=io.StringIO()), self.assertRaises(SystemExit) as caught:
            learn.main(["--publish"])
        self.assertEqual(caught.exception.code, 2)

    def test_offline_dry_run_never_writes_or_calls_external_tools(self):
        with tempfile.TemporaryDirectory(dir=Path(__file__).parent) as tmp:
            path = Path(tmp) / "wifi.json"
            original = learn.map_bytes(radio_map())
            path.write_bytes(original)
            source = Path(tmp) / "samples.json"
            source.write_text(json.dumps({str(i): [phone()] for i in range(3)}))
            with patch.object(learn, "WIFI", path), patch.object(learn, "credentials") as credentials, patch.object(learn, "rest") as rest, patch.object(learn, "install_map") as install, patch.object(learn.subprocess, "run") as run, patch("sys.stdout", new=io.StringIO()) as output:
                self.assertEqual(learn.main(["--input", str(source), "--dry-run", "--check", "--publish", "--prune-days", "180"]), 0)
                for mock in (credentials, rest, install, run):
                    mock.assert_not_called()
                self.assertIn("Floor 1: 1 fingerprints added", output.getvalue())
            self.assertEqual(path.read_bytes(), original)
            self.assertFalse(path.with_name("wifi.json.prev").exists())

    def test_publish_and_prune_only_after_passing_check(self):
        for passes in (True, False):
            with self.subTest(passes=passes), tempfile.TemporaryDirectory(dir=Path(__file__).parent) as tmp:
                path = Path(tmp) / "wifi.json"
                path.write_bytes(learn.map_bytes(radio_map()))
                source = Path(tmp) / "samples.json"
                source.write_text(json.dumps({str(i): [phone()] for i in range(3)}))
                events = []

                def install(*args):
                    self.assertTrue(args[4])
                    events.append("check")
                    if not passes:
                        raise RuntimeError("Quality gate failed")

                with patch.object(learn, "WIFI", path), patch.object(learn, "credentials", return_value=("url", "secret")), patch.object(learn, "rest", side_effect=lambda *args: events.append("prune")) as rest, patch.object(learn, "install_map", side_effect=install), patch.object(learn.subprocess, "run", side_effect=lambda *args, **kwargs: events.append("publish")) as run, patch("sys.stdout", new=io.StringIO()):
                    args = ["--input", str(source), "--check", "--publish", "--prune-days", "180"]
                    if passes:
                        self.assertEqual(learn.main(args), 0)
                        self.assertEqual(events, ["check", "publish", "prune"])
                        self.assertEqual(run.call_args.args[0], [sys.executable, "-I", str(learn.ROOT / "tools/navi_pack.py")])
                        self.assertEqual(rest.call_args.args[:2], (("url", "secret"), "DELETE"))
                        self.assertTrue(rest.call_args.args[2].startswith("day=lt."))
                    else:
                        with self.assertRaises(RuntimeError):
                            learn.main(args)
                        self.assertEqual(events, ["check"])
                        run.assert_not_called()
                        rest.assert_not_called()


if __name__ == "__main__":
    unittest.main()
