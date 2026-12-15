"""Offline offensive security tests for tools/radio_learn.py and supabase/schema.sql.

Run from the repository root:
    python -I tools/test_radio_learn_security.py
"""
import copy
from datetime import date
import io
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import urllib.error

# Isolated Python does not put the script directory on sys.path.
sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import radio_learn as learn


TOOLS_DIR = Path(__file__).resolve().parent
ROOT_DIR = TOOLS_DIR.parent
RADIO_LEARN = TOOLS_DIR / "radio_learn.py"
SCHEMA_SQL = ROOT_DIR / "supabase" / "schema.sql"

FIELDS = [
    "session", "m", "owner", "seg", "floor", "x", "y",
    "nScans", "t_ms", "part", "outdoor", "ap_idx", "rssi",
]
BSSIDS = [f"00:11:22:33:44:{i:02x}" for i in range(16)]
FAKE_SECRET = "sb_secret_SUPERSECRET123"
FAKE_URL = "https://secret-proj-audit.supabase.co"


def make_row(rssi=-60, n=2, x=10.0, y=30.0, floor=1, count=8, start=0, extra_aps=None):
    aps = {b: rssi for b in BSSIDS[start:start + count]}
    if extra_aps:
        aps.update(extra_aps)
    return dict(floor=floor, x=x, y=y, n=n, aps=aps)


def make_phone(rssi=-60, **kwargs):
    r = make_row(rssi, **kwargs)
    return dict(f=r["floor"], x=r["x"], y=r["y"], n=r["n"], ap=r["aps"])


def make_radio_map(fields=None, sessions=None, points=None, bssids=None):
    fields = FIELDS if fields is None else list(fields)
    sessions = ["calibration", "crowd"] if sessions is None else list(sessions)
    bssids = BSSIDS[:8] if bssids is None else list(bssids)
    if points is None:
        cal = dict(
            session=0, m=4, owner=4, seg=8, floor=1, x=10.0, y=30.0, nScans=2,
            t_ms=25000, part=7, outdoor=0, ap_idx=list(range(8)), rssi=[-60.0] * 8,
        )
        old_crowd = dict(cal, session=1, m=90, owner=90)
        raw_points = [cal, old_crowd] if "crowd" in sessions else [cal]
        points = [[p.get(f, 0) for f in fields] for p in raw_points]
    return dict(sessions=sessions, bssids=bssids, fields=fields, points=points)


def strip_sql_comments(sql):
    """Strip PostgreSQL -- line comments while preserving single-quoted literals."""
    return re.sub(
        r"('(?:''|[^'])*')|--[^\r\n]*",
        lambda m: m.group(1) or "",
        sql,
    )


def run_cli_subprocess_with_injected_error(mode, secret=FAKE_SECRET, url=FAKE_URL):
    """Run tools/radio_learn.py __main__ in an isolated subprocess with mocked I/O."""
    driver = r"""
import io
import pathlib
import runpy
import sys
import urllib.error
import urllib.request

script, mode, secret, url = sys.argv[1:5]
orig_open = pathlib.Path.open

def fake_open(self, *args, **kwargs):
    if self.name == "sect.txt":
        if mode == "bad_sect":
            return io.StringIO(f"SUPABASE_URL={url}\nnot_a_secret={secret}\n")
        return io.StringIO(f"SUPABASE_URL={url}\n{secret}\n")
    return orig_open(self, *args, **kwargs)

def fake_urlopen(req, timeout=120):
    if mode == "http_error":
        body = io.BytesIO(f"denied key={secret} host={url}".encode("utf-8"))
        raise urllib.error.HTTPError(
            req.full_url, 401, f"Unauthorized {secret} {url}", {}, body
        )
    if mode == "url_error":
        raise urllib.error.URLError(f"dial failed for {url} apikey={secret}")
    if mode == "value_error":
        raise ValueError(f"parse crash for {url} token={secret}")
    if mode == "json_error":
        return io.BytesIO(f"not-json {secret} {url}".encode("utf-8"))
    raise AssertionError(f"unknown mode: {mode}")

pathlib.Path.open = fake_open
urllib.request.urlopen = fake_urlopen
sys.argv = [script, "--dry-run"]
runpy.run_path(script, run_name="__main__")
"""
    return subprocess.run(
        [sys.executable, "-B", "-I", "-c", driver, str(RADIO_LEARN), mode, secret, url],
        capture_output=True,
        text=True,
        check=False,
    )


class NormalizeAndInputValidationSecurityTests(unittest.TestCase):
    def test_bool_type_confusion_rejected_in_server_and_phone_formats(self):
        for phone_fmt in (False, True):
            f_key, ap_key = ("f", "ap") if phone_fmt else ("floor", "aps")
            builder = make_phone if phone_fmt else make_row
            for field in (f_key, "x", "y", "n"):
                for bad_bool in (True, False):
                    with self.subTest(phone=phone_fmt, field=field, value=bad_bool):
                        payload = builder()
                        payload[field] = bad_bool
                        with self.assertRaises(ValueError):
                            learn.normalize_row(payload, phone=phone_fmt)
            for bad_bool in (True, False):
                with self.subTest(phone=phone_fmt, field="rssi", value=bad_bool):
                    payload = builder()
                    payload[ap_key][BSSIDS[0]] = bad_bool
                    with self.assertRaises(ValueError):
                        learn.normalize_row(payload, phone=phone_fmt)

    def test_bool_type_confusion_rejected_through_batch_and_fetch_pipelines(self):
        bad_phone = make_phone()
        bad_phone["n"] = True
        with self.assertRaises(ValueError):
            learn.batch_rows({"1": [bad_phone]})

        bad_server = dict(make_row(), day="2026-12-10")
        bad_server["floor"] = True
        with patch.object(learn, "rest", return_value=[bad_server]):
            with self.assertRaises(ValueError):
                learn.fetch_rows((FAKE_URL, FAKE_SECRET), date(2026, 12, 10))

    def test_non_finite_floats_rejected_for_all_numeric_fields_and_rssi(self):
        non_finite = (float("nan"), float("inf"), float("-inf"))
        for phone_fmt in (False, True):
            f_key, ap_key = ("f", "ap") if phone_fmt else ("floor", "aps")
            builder = make_phone if phone_fmt else make_row
            for bad_val in non_finite:
                for field in (f_key, "x", "y", "n"):
                    with self.subTest(phone=phone_fmt, field=field, value=bad_val):
                        payload = builder()
                        payload[field] = bad_val
                        with self.assertRaises(ValueError):
                            learn.normalize_row(payload, phone=phone_fmt)
                with self.subTest(phone=phone_fmt, field="rssi", value=bad_val):
                    payload = builder()
                    payload[ap_key][BSSIDS[1]] = bad_val
                    with self.assertRaises(ValueError):
                        learn.normalize_row(payload, phone=phone_fmt)

    def test_non_integer_floor_and_invalid_scan_counts_rejected(self):
        cases = (
            ("floor", 1.5),
            ("floor", -0.25),
            ("n", 2.5),
            ("n", 0.5),
            ("n", 0),
            ("n", -1),
            ("n", -5),
            ("n", -5.0),
        )
        for phone_fmt in (False, True):
            builder = make_phone if phone_fmt else make_row
            for field, bad_val in cases:
                wire_key = "f" if (phone_fmt and field == "floor") else field
                with self.subTest(phone=phone_fmt, field=wire_key, value=bad_val):
                    payload = builder()
                    payload[wire_key] = bad_val
                    with self.assertRaises(ValueError):
                        learn.normalize_row(payload, phone=phone_fmt)

    def test_non_numeric_values_rejected(self):
        bad_values = ("1", None, [], {}, object())
        for field in ("floor", "x", "y", "n"):
            for bad in bad_values:
                with self.subTest(field=field, value=type(bad).__name__):
                    payload = make_row()
                    payload[field] = bad
                    with self.assertRaises(ValueError):
                        learn.normalize_row(payload)
        for bad in bad_values:
            with self.subTest(field="rssi", value=type(bad).__name__):
                payload = make_row()
                payload["aps"][BSSIDS[0]] = bad
                with self.assertRaises(ValueError):
                    learn.normalize_row(payload)

    def test_non_dict_aps_and_non_string_bssid_keys_rejected(self):
        for bad_aps in (None, [], "00:11:22:33:44:00", 123, [(BSSIDS[0], -60)], True):
            with self.subTest(bad_aps=type(bad_aps).__name__):
                payload = make_row()
                payload["aps"] = bad_aps
                with self.assertRaises(ValueError):
                    learn.normalize_row(payload)

        for bad_key in (123, None, (1, 2), True, 3.14):
            with self.subTest(bad_key=repr(bad_key)):
                payload = make_row()
                payload["aps"] = {bad_key: -60}
                with self.assertRaises(ValueError):
                    learn.normalize_row(payload)

    def test_batch_rows_rejects_non_dict_top_level_and_non_list_batches(self):
        for bad_top in ([], [make_phone()], "batches", None, 42, True):
            with self.subTest(bad_top=repr(bad_top)):
                with self.assertRaises(ValueError):
                    learn.batch_rows(bad_top)

        for bad_entry in ({}, make_phone(), "not-a-list", None, 123, False):
            with self.subTest(bad_entry=repr(bad_entry)):
                with self.assertRaises(ValueError):
                    learn.batch_rows({"1": bad_entry})

    def test_fetch_rows_rejects_non_list_page(self):
        for bad_page in ({}, {"error": "bad"}, None, "rows", 123):
            with self.subTest(bad_page=repr(bad_page)):
                with patch.object(learn, "rest", return_value=bad_page):
                    with self.assertRaises(ValueError):
                        learn.fetch_rows((FAKE_URL, FAKE_SECRET), date(2026, 12, 10))

    def test_integer_valued_floats_normalized_and_aps_copied(self):
        raw = make_row(floor=2.0, n=3.0)
        norm = learn.normalize_row(raw)
        self.assertIs(type(norm["floor"]), int)
        self.assertIs(type(norm["n"]), int)
        self.assertEqual((norm["floor"], norm["n"]), (2, 3))
        raw["aps"][BSSIDS[0]] = -99
        self.assertEqual(norm["aps"][BSSIDS[0]], -60)


class SybilAndPoisoningSecurityTests(unittest.TestCase):
    def test_single_batch_1000_row_flood_never_reaches_min_rows(self):
        exact_flood = {"attacker": [make_phone(rssi=-40, n=50)] * 1000}
        fps, cells = learn.aggregate(learn.batch_rows(exact_flood))
        self.assertEqual((fps, cells), ([], 1))

        # Slight coordinate jitter inside the same rounded cell (floor=1, round(x/2)=5, round(y/2)=15).
        jittered = {
            "attacker": [
                make_phone(rssi=-40, n=10, x=9.2 + (i % 16) * 0.1, y=29.2 + (i % 16) * 0.1)
                for i in range(1000)
            ]
        }
        fps_j, cells_j = learn.aggregate(learn.batch_rows(jittered))
        self.assertEqual((fps_j, cells_j), ([], 1))

    def test_two_batches_1000_row_flood_each_never_reaches_min_rows(self):
        batches = {
            "sybil_1": [make_phone(rssi=-45, n=20)] * 1000,
            "sybil_2": [make_phone(rssi=-45, n=20)] * 1000,
        }
        fps, cells = learn.aggregate(learn.batch_rows(batches))
        self.assertEqual((fps, cells), ([], 1))

    def test_fetch_rows_one_or_two_day_floods_never_reach_min_rows(self):
        day1 = [dict(make_row(-40, n=10), day="2026-12-09")] * 1000
        day2 = [dict(make_row(-40, n=10), day="2026-12-10")] * 1000
        for pages in ([day1, []], [day1, day2, []]):
            with self.subTest(days=len(pages) - 1):
                with patch.object(learn, "rest", side_effect=pages):
                    rows = learn.fetch_rows((FAKE_URL, FAKE_SECRET), date(2026, 12, 10))
                self.assertEqual(learn.aggregate(rows), ([], 1))

    def test_poisoned_source_plus_30db_shift_high_n_rejected_without_bias(self):
        # 3 honest sources centered at -66 dB, x=10.0, y=30.0, total nScans=9.
        honest = {
            "honest_1": [make_phone(rssi=-65, n=2, x=10.0, y=30.0)],
            "honest_2": [make_phone(rssi=-66, n=3, x=10.2, y=30.2)],
            "honest_3": [make_phone(rssi=-67, n=4, x=9.8, y=29.8)],
        }
        # 1 poisoned source: +30 dB shift (-36 dB), n=1000, shifted position + forged BSSID.
        poisoned_single = dict(
            honest,
            attacker=[make_phone(rssi=-36, n=1000, x=10.9, y=30.9, extra_aps={BSSIDS[12]: -25})],
        )
        # Same attacker flooding 100 rows x n=10 = 1000 scans in one batch.
        poisoned_flood = dict(
            honest,
            attacker=[make_phone(rssi=-36, n=10, x=10.9, y=30.9, extra_aps={BSSIDS[12]: -25})] * 100,
        )
        for label, batches in (("single_high_n", poisoned_single), ("flood_batch", poisoned_flood)):
            with self.subTest(variant=label):
                fps, cells = learn.aggregate(learn.batch_rows(batches))
                self.assertEqual((len(fps), cells), (1, 1))
                fp = fps[0]
                self.assertEqual(set(fp["aps"].values()), {-66})
                self.assertNotIn(BSSIDS[12], fp["aps"])
                self.assertAlmostEqual(fp["x"], 10.0, places=9)
                self.assertAlmostEqual(fp["y"], 30.0, places=9)
                self.assertEqual(fp["nScans"], 9)

    def test_two_poisoned_sources_fail_safe_against_two_or_three_honest(self):
        # 2 poisoned (+30 dB) vs 2 honest: median sits midway (-45), all 4 disagree by 15 dB -> fails safe.
        split = {
            "h1": [make_phone(-60)],
            "h2": [make_phone(-60)],
            "p1": [make_phone(-30, n=500)],
            "p2": [make_phone(-30, n=500)],
        }
        self.assertEqual(learn.aggregate(learn.batch_rows(split))[0], [])

        # 2 poisoned (+30 dB) vs 3 honest: median is -60, both poisoned rows rejected.
        majority_honest = dict(split, h3=[make_phone(-60)])
        fps, _ = learn.aggregate(learn.batch_rows(majority_honest))
        self.assertEqual(len(fps), 1)
        self.assertEqual(set(fps[0]["aps"].values()), {-60})
        self.assertEqual(fps[0]["nScans"], 6)

    def test_disjoint_bssid_attacker_cannot_bypass_mad_filter(self):
        batches = {
            "h1": [make_phone(-60, x=10.0, y=30.0, n=2, start=0, count=8)],
            "h2": [make_phone(-60, x=10.0, y=30.0, n=2, start=0, count=8)],
            "h3": [make_phone(-60, x=10.0, y=30.0, n=2, start=0, count=8)],
            # Completely disjoint BSSIDs -> empty shared differences -> must be dropped.
            "attacker": [make_phone(-30, x=10.9, y=30.9, n=1000, start=8, count=8)],
        }
        fps, _ = learn.aggregate(learn.batch_rows(batches))
        self.assertEqual(len(fps), 1)
        self.assertAlmostEqual(fps[0]["x"], 10.0)
        self.assertAlmostEqual(fps[0]["y"], 30.0)
        self.assertEqual(fps[0]["nScans"], 6)
        self.assertEqual(set(fps[0]["aps"].keys()), set(BSSIDS[:8]))

    def test_mad_filter_boundary_12_0_db_kept_vs_12_1_db_rejected(self):
        # 3 honest sources all at -60.0 -> initial 4-source median is exact -60.0.
        base = {
            "h1": [make_phone(-60.0, x=10.0, n=2)],
            "h2": [make_phone(-60.0, x=10.0, n=2)],
            "h3": [make_phone(-60.0, x=10.0, n=2)],
        }
        for delta in (12.0, -12.0):
            with self.subTest(kept_delta=delta):
                batches = dict(base, probe=[make_phone(-60.0 + delta, x=10.8, n=10)])
                fp = learn.aggregate(learn.batch_rows(batches))[0][0]
                self.assertEqual(fp["nScans"], 16)
                self.assertAlmostEqual(fp["x"], 10.2, places=9)

        for delta in (12.1, -12.1):
            with self.subTest(rejected_delta=delta):
                batches = dict(base, probe=[make_phone(-60.0 + delta, x=10.8, n=10)])
                fp = learn.aggregate(learn.batch_rows(batches))[0][0]
                self.assertEqual(fp["nScans"], 6)
                self.assertAlmostEqual(fp["x"], 10.0, places=9)

        # Mixed per-BSSID absolute errors averaging exactly 12.0 dB vs 12.1 dB.
        exact_12_aps = {b: (-50.0 if i < 4 else -46.0) for i, b in enumerate(BSSIDS[:8])}
        over_12_aps = {b: (-50.0 if i < 4 else -45.8) for i, b in enumerate(BSSIDS[:8])}
        kept_fp = learn.aggregate(learn.batch_rows(
            dict(base, probe=[dict(f=1, x=10.8, y=30.0, n=10, ap=exact_12_aps)])
        ))[0][0]
        dropped_fp = learn.aggregate(learn.batch_rows(
            dict(base, probe=[dict(f=1, x=10.8, y=30.0, n=10, ap=over_12_aps)])
        ))[0][0]
        self.assertEqual(kept_fp["nScans"], 16)
        self.assertEqual(dropped_fp["nScans"], 6)

    def test_cell_key_boundary_rounding_and_cross_cell_isolation(self):
        # Verify Python round-half-to-even semantics on cell_key = (floor, round(x/2), round(y/2)).
        self.assertEqual(learn.cell_key(make_row(floor=1, x=1.0, y=3.0)), (1, 0, 2))
        self.assertEqual(learn.cell_key(make_row(floor=1, x=5.0, y=7.0)), (1, 2, 4))
        self.assertEqual(learn.cell_key(make_row(floor=1, x=9.0, y=30.0)), (1, 4, 15))
        self.assertEqual(learn.cell_key(make_row(floor=1, x=9.01, y=30.0)), (1, 5, 15))
        self.assertEqual(learn.cell_key(make_row(floor=1, x=10.99, y=30.0)), (1, 5, 15))
        self.assertEqual(learn.cell_key(make_row(floor=1, x=11.0, y=30.0)), (1, 6, 15))
        self.assertNotEqual(
            learn.cell_key(make_row(floor=1, x=10.0, y=30.0)),
            learn.cell_key(make_row(floor=2, x=10.0, y=30.0)),
        )

        # Two sources just below x=9.0 (cell 4) and two just above x=9.01 (cell 5) must NOT combine.
        straddling = {
            "s1": [make_phone(x=8.9, y=30.0)],
            "s2": [make_phone(x=9.0, y=30.0)],
            "s3": [make_phone(x=9.01, y=30.0)],
            "s4": [make_phone(x=10.99, y=30.0)],
            "s5": [make_phone(x=11.0, y=30.0)],
            "s6": [make_phone(x=11.1, y=30.0)],
        }
        fps, cells = learn.aggregate(learn.batch_rows(straddling))
        self.assertEqual((fps, cells), ([], 3))

        # Identical (x, y) across 3 floors must stay isolated (1 source per floor -> 0 fingerprints).
        cross_floor = {
            "s1": [make_phone(floor=1, x=10.0, y=30.0)],
            "s2": [make_phone(floor=2, x=10.0, y=30.0)],
            "s3": [make_phone(floor=3, x=10.0, y=30.0)],
        }
        self.assertEqual(learn.aggregate(learn.batch_rows(cross_floor)), ([], 3))


class MergeMapAndSerializationSecurityTests(unittest.TestCase):
    def test_merge_map_rejects_duplicate_fields(self):
        for dup_fields in (FIELDS + ["x"], FIELDS + ["extra", "extra"], ["session"] + FIELDS):
            with self.subTest(dup=dup_fields[-1]):
                radio = make_radio_map(fields=dup_fields, points=[])
                with self.assertRaises(ValueError):
                    learn.merge_map(radio, [])

    def test_merge_map_rejects_each_missing_required_field(self):
        for missing in FIELDS:
            with self.subTest(missing=missing):
                reduced = [f for f in FIELDS if f != missing]
                radio = make_radio_map(fields=reduced, points=[])
                with self.assertRaises(ValueError):
                    learn.merge_map(radio, [])

    def test_merge_map_strips_all_duplicate_crowd_session_ids(self):
        sessions = ["calibration", "crowd", "walk", "crowd"]
        base = dict(
            m=1, owner=1, seg=8, floor=1, x=10.0, y=30.0, nScans=2,
            t_ms=1000, part=1, outdoor=0, ap_idx=list(range(8)), rssi=[-60.0] * 8,
        )
        raw_points = [
            dict(base, session=0, m=10, owner=10),   # calibration -> keep
            dict(base, session=1, m=50, owner=50),   # legacy crowd #1 -> strip
            dict(base, session=2, m=20, owner=20),   # walk -> keep
            dict(base, session=3, m=120, owner=120), # legacy crowd #2 -> strip
        ]
        points = [[p[f] for f in FIELDS] for p in raw_points]
        radio = make_radio_map(sessions=sessions, points=points)
        fps, _ = learn.aggregate([make_row(-62)] * 3)

        merged, added, dropped = learn.merge_map(radio, fps)
        self.assertEqual(merged["sessions"], sessions)
        self.assertEqual((dict(added), dropped), ({1: 1}, 0))
        self.assertEqual(len(merged["points"]), 3)
        by_m = {dict(zip(FIELDS, p))["m"]: dict(zip(FIELDS, p)) for p in merged["points"]}
        self.assertEqual(set(by_m.keys()), {10, 20, 121})
        self.assertEqual(by_m[10]["session"], 0)
        self.assertEqual(by_m[20]["session"], 2)
        self.assertEqual(by_m[121]["session"], 1)  # min(crowd_ids)

    def test_merge_map_never_mutates_input_radio_or_fingerprints(self):
        radio = make_radio_map()
        fps, _ = learn.aggregate([make_row(-63, count=10)] * 3)
        radio_before = copy.deepcopy(radio)
        fps_before = copy.deepcopy(fps)

        merged, _, _ = learn.merge_map(radio, fps)
        self.assertEqual(radio, radio_before)
        self.assertEqual(fps, fps_before)

        # Mutating returned containers must not alter original top-level structures.
        merged["sessions"].append("tampered")
        merged["points"].clear()
        self.assertEqual(radio, radio_before)

    def test_map_bytes_rejects_nan_and_inf(self):
        for bad in (float("nan"), float("inf"), float("-inf")):
            with self.subTest(bad=bad):
                radio = make_radio_map()
                radio["points"][0][FIELDS.index("x")] = bad
                with self.assertRaises(ValueError):
                    learn.map_bytes(radio)

                radio_rssi = make_radio_map()
                radio_rssi["points"][0][FIELDS.index("rssi")][0] = bad
                with self.assertRaises(ValueError):
                    learn.map_bytes(radio_rssi)

        good = learn.map_bytes(make_radio_map())
        self.assertTrue(good.endswith(b"\n"))
        self.assertEqual(json.loads(good), make_radio_map())

    def test_merge_map_drops_unknown_bssids_and_zero_fills_extra_schema_columns(self):
        extra_fields = FIELDS + ["extra_meta"]
        radio = make_radio_map(fields=extra_fields)
        fps, _ = learn.aggregate([make_row(-65, count=10)] * 3)
        merged, added, dropped = learn.merge_map(radio, fps)
        self.assertEqual((dict(added), dropped), ({1: 1}, 2))
        self.assertEqual(merged["bssids"], BSSIDS[:8])
        new_point = dict(zip(extra_fields, merged["points"][-1]))
        self.assertEqual(new_point["extra_meta"], 0)
        self.assertEqual(new_point["ap_idx"], list(range(8)))


class AtomicWriteSafetyTests(unittest.TestCase):
    def test_atomic_write_mid_write_failure_removes_tmp_and_preserves_original(self):
        real_fdopen = learn.os.fdopen

        class FailingMidWriteFile:
            def __init__(self, wrapped):
                self._wrapped = wrapped

            def write(self, data):
                self._wrapped.write(data[:4])
                self._wrapped.flush()
                raise OSError("simulated disk full mid-write")

            def flush(self):
                return self._wrapped.flush()

            def fileno(self):
                return self._wrapped.fileno()

            def __enter__(self):
                return self

            def __exit__(self, exc_type, exc, tb):
                return self._wrapped.__exit__(exc_type, exc, tb)

        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / "wifi.json"
            original = b'{"original":true}\n'
            target.write_bytes(original)

            with patch.object(learn.os, "fdopen", side_effect=lambda fd, mode: FailingMidWriteFile(real_fdopen(fd, mode))):
                with self.assertRaises(OSError):
                    learn.atomic_write(target, b'{"corrupt":false}\n')

            self.assertEqual(target.read_bytes(), original)
            self.assertEqual([p.name for p in Path(tmp).iterdir()], ["wifi.json"])

    def test_atomic_write_fsync_failure_removes_tmp_and_preserves_original(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / "wifi.json"
            original = b'{"original":true}\n'
            target.write_bytes(original)

            with patch.object(learn.os, "fsync", side_effect=OSError("fsync failed")):
                with self.assertRaises(OSError):
                    learn.atomic_write(target, b'{"new":true}\n')

            self.assertEqual(target.read_bytes(), original)
            self.assertEqual([p.name for p in Path(tmp).iterdir()], ["wifi.json"])

    def test_atomic_write_replace_failure_removes_tmp_and_preserves_original(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / "wifi.json"
            original = b'{"original":true}\n'
            target.write_bytes(original)

            with patch.object(learn.os, "replace", side_effect=PermissionError("replace denied")):
                with self.assertRaises(PermissionError):
                    learn.atomic_write(target, b'{"new":true}\n')

            self.assertEqual(target.read_bytes(), original)
            self.assertEqual([p.name for p in Path(tmp).iterdir()], ["wifi.json"])

    def test_atomic_write_success_replaces_and_leaves_no_tmp(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / "wifi.json"
            target.write_bytes(b"old")
            learn.atomic_write(target, b"new-content\n")
            self.assertEqual(target.read_bytes(), b"new-content\n")
            self.assertEqual([p.name for p in Path(tmp).iterdir()], ["wifi.json"])


class SecretRedactionSecurityTests(unittest.TestCase):
    def test_rest_http_error_redacts_secret_url_and_body_and_suppresses_context(self):
        for method in ("GET", "DELETE"):
            with self.subTest(method=method):
                err = urllib.error.HTTPError(
                    f"{FAKE_URL}/rest/v1/radio_contrib?apikey={FAKE_SECRET}",
                    401,
                    f"Unauthorized {FAKE_SECRET} {FAKE_URL}",
                    {},
                    io.BytesIO(f"error body {FAKE_SECRET} {FAKE_URL}".encode("utf-8")),
                )
                with patch.object(learn.urllib.request, "urlopen", side_effect=err):
                    with self.assertRaises(RuntimeError) as caught:
                        learn.rest((FAKE_URL, FAKE_SECRET), method, "select=id")
                msg = str(caught.exception)
                self.assertEqual(msg, f"Supabase {method} failed: HTTP 401")
                self.assertNotIn(FAKE_SECRET, msg)
                self.assertNotIn(FAKE_URL, msg)
                self.assertIsNone(caught.exception.__cause__)
                self.assertTrue(caught.exception.__suppress_context__)

    def test_rest_url_error_redacts_secret_and_url_and_suppresses_context(self):
        for method in ("GET", "DELETE"):
            with self.subTest(method=method):
                err = urllib.error.URLError(f"cannot reach {FAKE_URL} using {FAKE_SECRET}")
                with patch.object(learn.urllib.request, "urlopen", side_effect=err):
                    with self.assertRaises(RuntimeError) as caught:
                        learn.rest((FAKE_URL, FAKE_SECRET), method, "select=id")
                msg = str(caught.exception)
                self.assertEqual(msg, f"Supabase {method} failed: connection error")
                self.assertNotIn(FAKE_SECRET, msg)
                self.assertNotIn(FAKE_URL, msg)
                self.assertIsNone(caught.exception.__cause__)
                self.assertTrue(caught.exception.__suppress_context__)

    def test_rest_sends_secret_only_in_headers_not_url(self):
        captured = {}

        def fake_urlopen(req, timeout=120):
            captured["url"] = req.full_url
            captured["headers"] = {k.lower(): v for k, v in req.header_items()}
            return io.BytesIO(b"[]")

        with patch.object(learn.urllib.request, "urlopen", side_effect=fake_urlopen):
            self.assertEqual(learn.rest((FAKE_URL, FAKE_SECRET), "GET", "select=day"), [])
        self.assertNotIn(FAKE_SECRET, captured["url"])
        self.assertEqual(captured["headers"]["apikey"], FAKE_SECRET)
        self.assertEqual(captured["headers"]["authorization"], "Bearer " + FAKE_SECRET)

    def test_subprocess_cli_http_url_value_and_json_errors_never_leak_secret_or_url(self):
        expected = {
            "http_error": "radio_learn failed: Supabase GET failed: HTTP 401",
            "url_error": "radio_learn failed: Supabase GET failed: connection error",
            "value_error": "radio_learn failed: ValueError",
            "json_error": "radio_learn failed: JSONDecodeError",
            "bad_sect": "radio_learn failed: ValueError",
        }
        for mode, expected_line in expected.items():
            with self.subTest(mode=mode):
                proc = run_cli_subprocess_with_injected_error(mode, FAKE_SECRET, FAKE_URL)
                self.assertEqual(proc.returncode, 1)
                self.assertEqual(proc.stderr.strip(), expected_line)
                combined = proc.stdout + proc.stderr
                self.assertNotIn(FAKE_SECRET, combined)
                self.assertNotIn(FAKE_URL, combined)
                self.assertNotIn("secret-proj-audit", combined)

    def test_direct_cli_subprocess_redacts_secrets_in_malformed_input_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            bad_json = Path(tmp) / "malformed.json"
            bad_json.write_text(f"{{broken {FAKE_SECRET} {FAKE_URL}", encoding="utf-8")

            bad_row = Path(tmp) / "bad_row.json"
            bad_row.write_text(
                json.dumps({"1": [dict(make_phone(), ap={BSSIDS[0]: f"{FAKE_SECRET} {FAKE_URL}"})]}),
                encoding="utf-8",
            )

            for path, expected_exc in ((bad_json, "JSONDecodeError"), (bad_row, "ValueError")):
                with self.subTest(file=path.name):
                    proc = subprocess.run(
                        [sys.executable, "-B", "-I", str(RADIO_LEARN), "--input", str(path), "--dry-run"],
                        capture_output=True,
                        text=True,
                        check=False,
                    )
                    self.assertEqual(proc.returncode, 1)
                    self.assertEqual(proc.stderr.strip(), f"radio_learn failed: {expected_exc}")
                    combined = proc.stdout + proc.stderr
                    self.assertNotIn(FAKE_SECRET, combined)
                    self.assertNotIn(FAKE_URL, combined)


class SupabaseSchemaSecurityAuditTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.raw_sql = SCHEMA_SQL.read_text(encoding="utf-8")
        cls.sql = strip_sql_comments(cls.raw_sql)
        cls.func_pattern = re.compile(
            r"\bcreate\s+(?:or\s+replace\s+)?function\s+"
            r"(?P<name>[a-z_][a-z0-9_]*\.[a-z_][a-z0-9_]*)\s*"
            r"\((?P<args>[^)]*)\)"
            r"(?P<header>.*?)\bas\s+(?P<tag>\$[a-zA-Z_]*\$)(?P<body>.*?)(?P=tag)\s*;",
            re.IGNORECASE | re.DOTALL,
        )
        cls.functions = {
            m.group("name").lower(): {
                "args": m.group("args"),
                "header": m.group("header"),
                "body": m.group("body"),
                "full": m.group(0),
            }
            for m in cls.func_pattern.finditer(cls.sql)
        }

    def test_rls_enabled_for_all_five_public_tables(self):
        expected_tables = {
            "curator_groups",
            "schedule_overrides",
            "schedule_snapshots",
            "tracked_groups",
            "radio_contrib",
        }
        created_public = {
            m.group(1).lower()
            for m in re.finditer(
                r"\bcreate\s+table\s+(?:if\s+not\s+exists\s+)?public\.([a-z_][a-z0-9_]*)\b",
                self.sql,
                re.IGNORECASE,
            )
        }
        self.assertEqual(created_public, expected_tables)

        for table in sorted(expected_tables | created_public):
            with self.subTest(table=table):
                self.assertRegex(
                    self.sql,
                    re.compile(
                        rf"\balter\s+table\s+public\.{re.escape(table)}\s+enable\s+row\s+level\s+security\s*;",
                        re.IGNORECASE,
                    ),
                )

    def test_direct_anon_access_revoked_and_no_anon_table_grants(self):
        # Collect all tables explicitly mentioned in `revoke ... on <tables> from ... anon`.
        revoked_from_anon = set()
        for m in re.finditer(
            r"\brevoke\s+[^;]*?\bon\s+(?:table\s+)?([^;]+?)\s+from\s+([^;]+?);",
            self.sql,
            re.IGNORECASE | re.DOTALL,
        ):
            targets, roles = m.group(1), m.group(2)
            if re.search(r"\bfunction\b|\bschema\b|\bsequence\b", targets, re.IGNORECASE):
                continue
            if re.search(r"\banon\b", roles, re.IGNORECASE):
                for tbl in re.findall(r"\bpublic\.([a-z_][a-z0-9_]*)\b", targets, re.IGNORECASE):
                    revoked_from_anon.add(tbl.lower())

        for table in ("schedule_overrides", "schedule_snapshots", "tracked_groups", "radio_contrib"):
            with self.subTest(revoked_table=table):
                self.assertIn(table, revoked_from_anon)

        # Sequence for radio_contrib must also be revoked from anon/public/authenticated.
        self.assertRegex(
            self.sql,
            re.compile(
                r"\brevoke\s+all\s+on\s+sequence\s+public\.radio_contrib_id_seq\s+from\s+[^;]*\banon\b",
                re.IGNORECASE,
            ),
        )

        # No table grant may grant access to anon on any public table.
        for m in re.finditer(
            r"\bgrant\s+[^;]*?\bon\s+(?:table\s+)?([^;]+?)\s+to\s+([^;]+?);",
            self.sql,
            re.IGNORECASE | re.DOTALL,
        ):
            targets, roles = m.group(1), m.group(2)
            if re.search(r"\bfunction\b|\bschema\b|\bsequence\b", targets, re.IGNORECASE):
                continue
            self.assertNotRegex(
                roles,
                re.compile(r"\banon\b|\bpublic\b", re.IGNORECASE),
                msg=f"Unexpected anon/public table grant: {m.group(0)}",
            )

        # Legacy permissive read policies must be dropped and never recreated.
        self.assertRegex(
            self.sql,
            re.compile(r'\bdrop\s+policy\s+if\s+exists\s+"read changes"\s+on\s+public\.schedule_overrides\s*;', re.I),
        )
        self.assertRegex(
            self.sql,
            re.compile(r'\bdrop\s+policy\s+if\s+exists\s+"read snapshots"\s+on\s+public\.schedule_snapshots\s*;', re.I),
        )
        self.assertNotRegex(
            self.sql,
            re.compile(r'\bcreate\s+policy\s+"(?:read changes|read snapshots)"', re.I),
        )

    def test_lecturial_private_schema_revoked_and_hashed_tokens(self):
        self.assertRegex(
            self.sql,
            re.compile(r"\bcreate\s+schema\s+if\s+not\s+exists\s+lecturial_private\s*;", re.I),
        )
        self.assertRegex(
            self.sql,
            re.compile(
                r"\brevoke\s+all\s+on\s+schema\s+lecturial_private\s+from\s+public\s*,\s*anon\s*,\s*authenticated\s*;",
                re.I,
            ),
        )
        self.assertRegex(
            self.sql,
            re.compile(
                r"\brevoke\s+all\s+on\s+function\s+lecturial_private\.check_refresher\s*\(\s*text\s*\)\s+from\s+public\s*;",
                re.I,
            ),
        )
        # Never grant anything in lecturial_private to public, anon, or authenticated.
        for m in re.finditer(r"\bgrant\s+[^;]*?\blecturial_private\b[^;]*;", self.sql, re.I):
            self.assertNotRegex(m.group(0), re.compile(r"\bto\s+[^;]*\b(public|anon|authenticated)\b", re.I))

        check_body = self.functions["lecturial_private.check_refresher"]["body"]
        self.assertRegex(
            check_body,
            re.compile(r"\btoken_hash\s*=\s*encode\s*\(\s*sha256\s*\(\s*convert_to\s*\(\s*p_token\s*,\s*'UTF8'\s*\)\s*\)\s*,\s*'hex'\s*\)", re.I),
        )

    def test_every_security_definer_function_sets_empty_search_path_and_revokes_public(self):
        # Cross-check raw occurrences so no security definer function can slip past the parser.
        total_definer_occurrences = len(re.findall(r"\bsecurity\s+definer\b", self.sql, re.IGNORECASE))
        definer_funcs = {
            name: info
            for name, info in self.functions.items()
            if re.search(r"\bsecurity\s+definer\b", info["header"], re.IGNORECASE)
        }
        self.assertEqual(len(definer_funcs), total_definer_occurrences)
        self.assertEqual(
            set(definer_funcs.keys()),
            {
                "public.schedule_changes",
                "public.want_schedule",
                "lecturial_private.check_refresher",
                "public.refresher_stale_groups",
                "public.refresher_overrides",
                "public.refresher_publish",
                "public.refresher_drop",
                "public.contribute_radio",
                "public.tutor_unlock",
                "public.tutor_active",
            },
        )

        # Collect all functions explicitly revoked from public.
        revoked_funcs = set()
        for m in re.finditer(
            r"\brevoke\s+all\s+on\s+function\s+(?P<targets>[^;]+?)\s+from\s+[^;]*\bpublic\b[^;]*;",
            self.sql,
            re.IGNORECASE | re.DOTALL,
        ):
            for fn in re.findall(r"\b([a-z_][a-z0-9_]*\.[a-z_][a-z0-9_]*)\s*\(", m.group("targets"), re.I):
                revoked_funcs.add(fn.lower())

        for name, info in sorted(definer_funcs.items()):
            with self.subTest(function=name):
                self.assertRegex(
                    info["header"],
                    re.compile(r"\bset\s+search_path\s*=\s*''", re.IGNORECASE),
                    msg=f"{name} is SECURITY DEFINER without `set search_path = ''`",
                )
                self.assertIn(
                    name,
                    revoked_funcs,
                    msg=f"{name} is SECURITY DEFINER without `revoke all on function ... from public`",
                )

    def test_contribute_radio_security_invariants(self):
        body = self.functions["public.contribute_radio"]["body"]

        # Table lock must serialize flood checks BEFORE the count queries and INSERT.
        lock_match = re.search(
            r"\block\s+table\s+public\.radio_contrib\s+in\s+share\s+row\s+exclusive\s+mode\s*;",
            body,
            re.IGNORECASE,
        )
        self.assertIsNotNone(lock_match)
        daily_match = re.search(
            r"\bwhere\s+day\s*=\s*current_date\b[^;]*\+\s*jsonb_array_length\s*\(\s*p_cells\s*\)\s*>\s*10000\b",
            body,
            re.IGNORECASE,
        )
        table_match = re.search(
            r"\bfrom\s+public\.radio_contrib\s*\)\s*\+\s*jsonb_array_length\s*\(\s*p_cells\s*\)\s*>\s*100000\b",
            body,
            re.IGNORECASE,
        )
        insert_match = re.search(r"\binsert\s+into\s+public\.radio_contrib\b", body, re.IGNORECASE)
        self.assertIsNotNone(daily_match)
        self.assertIsNotNone(table_match)
        self.assertIsNotNone(insert_match)
        self.assertLess(lock_match.start(), daily_match.start())
        self.assertLess(lock_match.start(), table_match.start())
        self.assertLess(daily_match.start(), insert_match.start())
        self.assertLess(table_match.start(), insert_match.start())

        # Strict input validation invariants.
        self.assertIn("'^[0-9a-f]{2}(:[0-9a-f]{2}){5}$'", body)
        self.assertRegex(body, re.compile(r"\bnot\s+between\s+-100\s+and\s+-20\b", re.I))
        self.assertRegex(body, re.compile(r"\bjsonb_array_length\s*\(\s*p_cells\s*\)\s+not\s+between\s+1\s+and\s+300\b", re.I))
        self.assertRegex(body, re.compile(r"\bcount_ap\s+not\s+between\s+5\s+and\s+60\b", re.I))
        self.assertRegex(body, re.compile(r"\bf\s+not\s+in\s*\(\s*1\s*,\s*2\s*,\s*3\s*\)", re.I))
        self.assertRegex(body, re.compile(r"\bx\s+not\s+between\s+0\s+and\s+380\b", re.I))
        self.assertRegex(body, re.compile(r"\by\s+not\s+between\s+20\s+and\s+420\b", re.I))
        self.assertRegex(body, re.compile(r"\bn\s+not\s+between\s+1\s+and\s+1000\b", re.I))
        self.assertRegex(body, re.compile(r"\bn\s*<>\s*trunc\s*\(\s*n\s*\)", re.I))
        for expected_type in ("'array'", "'object'", "'number'"):
            self.assertIn(expected_type, body)

    def test_want_schedule_security_invariants(self):
        body = self.functions["public.want_schedule"]["body"]

        # Group name validation (length + character allowlist regex).
        self.assertRegex(body, re.compile(r"\blength\s*\(\s*p_group\s*\)\s+not\s+between\s+2\s+and\s+40\b", re.I))
        self.assertIn("'^[0-9A-Za-zА-Яа-яЁё./ _-]+$'", body)

        # Busy cap of 300 unrefreshed groups.
        self.assertRegex(
            body,
            re.compile(
                r"\bfrom\s+public\.tracked_groups\s+where\s+refreshed_at\s+is\s+null\s*\)\s*>=\s*300\s+then\s+raise\s+exception\s+'busy'",
                re.I | re.S,
            ),
        )

        # Install identifier length bounds 8..64.
        self.assertRegex(
            body,
            re.compile(
                r"\bp_install\s+is\s+null\s+or\s+length\s*\(\s*p_install\s*\)\s+not\s+between\s+8\s+and\s+64\b",
                re.I,
            ),
        )

        # Date range cap and self-confirmation prevention.
        self.assertRegex(body, re.compile(r"\bp_to\s*-\s*p_from\s*>\s*70\b", re.I))
        self.assertRegex(body, re.compile(r"\bs\.pending_install\s*=\s*p_install\b", re.I))

    def test_refresher_publish_and_refresher_rpc_security_invariants(self):
        # Every refresher_* RPC must call lecturial_private.check_refresher(p_token) first.
        for fn_name in (
            "public.refresher_stale_groups",
            "public.refresher_overrides",
            "public.refresher_publish",
            "public.refresher_drop",
        ):
            with self.subTest(function=fn_name):
                body = self.functions[fn_name]["body"]
                self.assertRegex(
                    body,
                    re.compile(
                        r"\bbegin\s+perform\s+lecturial_private\.check_refresher\s*\(\s*p_token\s*\)\s*;",
                        re.I | re.S,
                    ),
                )

        pub_body = self.functions["public.refresher_publish"]["body"]
        self.assertRegex(pub_body, re.compile(r"\bjsonb_array_length\s*\(\s*p_weeks\s*\)\s*>\s*6\b", re.I))
        self.assertRegex(
            pub_body,
            re.compile(r"\babs\s*\(\s*\(\s*w\s*->>\s*'week_start'\s*\)\s*::\s*date\s*-\s*current_date\s*\)\s*>\s*70\b", re.I),
        )
        self.assertRegex(
            pub_body,
            re.compile(r"\blength\s*\(\s*w\s*->>\s*'payload'\s*\)\s*>\s*500000\b", re.I),
        )
        self.assertRegex(
            pub_body,
            re.compile(r"\bnot\s+exists\s*\(\s*select\s+1\s+from\s+public\.tracked_groups\s+where\s+group_name\s*=\s*p_group\s*\)", re.I),
        )

    def test_curator_overrides_and_schedule_changes_soft_policy(self):
        # Prevent javascript:/http: links in schedule overrides.
        self.assertRegex(
            self.sql,
            re.compile(r"\bonline_url\s+is\s+null\s+or\s+online_url\s*~\s*'\^https://'", re.I),
        )
        # Curators can only write as themselves for their own assigned groups.
        self.assertRegex(
            self.sql,
            re.compile(r"\bwith\s+check\s*\(\s*created_by\s*=\s*auth\.uid\s*\(\s*\)\s+and\s+exists\b", re.I),
        )
        # Public schedule_changes RPC must never serialize created_by or updated_at and enforces caps.
        sc_body = self.functions["public.schedule_changes"]["body"]
        obj_match = re.search(r"\bjsonb_build_object\s*\((?P<args>.*?)\)", sc_body, re.I | re.S)
        self.assertIsNotNone(obj_match)
        self.assertNotIn("created_by", obj_match.group("args").lower())
        self.assertNotIn("updated_at", obj_match.group("args").lower())
        self.assertRegex(sc_body, re.compile(r"\bcardinality\s*\(\s*p_groups\s*\)\s*<=\s*20\b", re.I))
        self.assertRegex(sc_body, re.compile(r"\bp_to\s*-\s*p_from\s*<=\s*70\b", re.I))


if __name__ == "__main__":
    unittest.main()
