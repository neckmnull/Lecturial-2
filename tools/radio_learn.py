"""Merge independent crowd contributions into the navigator radio map (owner only).

Run from the repository root:
    python -I tools/radio_learn.py --dry-run
    python -I tools/radio_learn.py --check --publish
    python -I tools/radio_learn.py --input app/build/validation/crowd_samples.json --batches odd --check
    python -I tools/radio_learn.py --prune-days 180

Without --input, read the last 120 days from Supabase using SUPABASE_URL= and the
sb_secret_ line in sect.txt. --prune-days explicitly deletes older server rows;
--dry-run never writes, runs Gradle, publishes, or deletes. --check benchmarks a
map without crowd first, then the merged map, restoring wifi.json.prev on failure.
"""
import argparse
from collections import Counter, defaultdict
from contextlib import contextmanager
from datetime import date, timedelta
from decimal import Decimal
import json
import math
import os
from pathlib import Path
import statistics
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parent.parent
WIFI = ROOT / "navigator/src/main/assets/radio/wifi.json"
MIN_ROWS = 3  # Require distinct days from Supabase or distinct --input batches to resist single-source floods.
MIN_AP_ROWS = 2
MIN_BSSIDS = 8
PAGE_SIZE = 1000
BENCHMARK = "com.rassvet.lecturial.navi.PositioningReplayBenchmark"
GATE_CONFIGS = (
    "Fused (Wi-Fi + PDR + grid + baro), honest",
    "Fused, one scan per 30 s, honest",
)


def cell_key(row):
    return row["floor"], round(row["x"] / 2), round(row["y"] / 2)


def normalize_row(row, phone=False):
    """Convert either wire format to a finite, numeric row without logging data."""
    f, ap = ("f", "ap") if phone else ("floor", "aps")
    floor, x, y, n = (row[k] for k in (f, "x", "y", "n"))
    if any(isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(v)
           for v in (floor, x, y, n)):
        raise ValueError("Invalid contribution coordinates or scan count")
    if floor != int(floor) or n != int(n) or n < 1:
        raise ValueError("Invalid contribution floor or scan count")
    aps = row[ap]
    if not isinstance(aps, dict) or any(
        not isinstance(b, str) or isinstance(v, bool) or not isinstance(v, (int, float))
        or not math.isfinite(v) for b, v in aps.items()
    ):
        raise ValueError("Invalid contribution RSSI map")
    return dict(floor=int(floor), x=x, y=y, n=int(n), aps=dict(aps))


def batch_rows(batches, selection="all"):
    """One batch supplies at most one independent row source per rounded cell."""
    if not isinstance(batches, dict):
        raise ValueError("Input must be an object of named batches")
    rows = []
    for name, cells in batches.items():
        if selection != "all":
            try:
                parity = int(name) % 2
            except ValueError:
                continue
            if parity != (1 if selection == "odd" else 0):
                continue
        if not isinstance(cells, list):
            raise ValueError("Each input batch must be an array")
        for cell in cells:
            row = normalize_row(cell, phone=True)
            row["source"] = name
            rows.append(row)
    return rows


def collapse_source(rows):
    """Combine same-source cells that round to one key, weighting means by scans."""
    n = sum(r["n"] for r in rows)
    aps = defaultdict(list)
    for r in rows:
        for b, v in r["aps"].items():
            aps[b].append((v, r["n"]))
    return dict(floor=rows[0]["floor"], n=n,
                x=sum(r["x"] * r["n"] for r in rows) / n,
                y=sum(r["y"] * r["n"] for r in rows) / n,
                aps={b: sum(v * w for v, w in vs) / sum(w for _, w in vs) for b, vs in aps.items()})


def ap_values(rows):
    values = defaultdict(list)
    for row in rows:
        for bssid, rssi in row["aps"].items():
            values[bssid].append(rssi)
    return values


def aggregate(rows):
    """Return fingerprints and the number of candidate cells; inputs stay untouched."""
    cells = defaultdict(lambda: defaultdict(list))
    for i, row in enumerate(rows):
        source = ("batch", row["source"]) if "source" in row else ("row", i)
        cells[cell_key(row)][source].append(row)
    fingerprints = []
    for key, sources in sorted(cells.items()):
        cell = [collapse_source(rs) for rs in sources.values()]
        if len(cell) < MIN_ROWS:
            continue
        medians = {b: statistics.median(vs) for b, vs in ap_values(cell).items() if len(vs) >= MIN_AP_ROWS}
        # Drop rows with mean absolute disagreement > 12 dB on shared BSSIDs, then recompute medians once.
        kept = []
        for row in cell:
            differences = [abs(v - medians[b]) for b, v in row["aps"].items() if b in medians]
            if differences and statistics.mean(differences) <= 12:
                kept.append(row)
        if len(kept) < MIN_ROWS:
            continue
        aps = {b: statistics.median(vs) for b, vs in ap_values(kept).items() if len(vs) >= MIN_AP_ROWS}
        if len(aps) < MIN_BSSIDS:
            continue
        fingerprints.append(dict(floor=key[0], x=statistics.mean(r["x"] for r in kept),
                                 y=statistics.mean(r["y"] for r in kept),
                                 nScans=sum(r["n"] for r in kept), aps=aps))
    return fingerprints, len(cells)


def merge_map(radio, fingerprints):
    """Replace crowd points, preserve calibration and schema; count unknown AP entries."""
    fields = radio["fields"]
    required = {"session", "m", "owner", "seg", "floor", "x", "y", "nScans", "t_ms", "part", "outdoor", "ap_idx", "rssi"}
    if not required.issubset(fields) or len(set(fields)) != len(fields):
        raise ValueError("Unsupported radio map fields")
    at = {name: i for i, name in enumerate(fields)}
    sessions = list(radio["sessions"])
    crowd_ids = {i for i, name in enumerate(sessions) if name == "crowd"}
    crowd = min(crowd_ids) if crowd_ids else len(sessions)
    if not crowd_ids:
        sessions.append("crowd")
    points = [p for p in radio["points"] if p[at["session"]] not in crowd_ids]
    next_m = max((p[at["m"]] for p in radio["points"]), default=-1) + 1
    bssids = {b: i for i, b in enumerate(radio["bssids"])}
    added, dropped = Counter(), 0
    for fp in fingerprints:
        known = sorted((bssids[b], v) for b, v in fp["aps"].items() if b in bssids)
        dropped += len(fp["aps"]) - len(known)
        if len(known) < MIN_BSSIDS:
            continue
        values = dict(session=crowd, m=next_m, owner=next_m, seg=0, floor=fp["floor"],
                      x=fp["x"], y=fp["y"], nScans=fp["nScans"], t_ms=0, part=0, outdoor=0,
                      ap_idx=[i for i, _ in known], rssi=[float(v) for _, v in known])
        points.append([values.get(field, 0) for field in fields])
        next_m += 1
        added[fp["floor"]] += 1
    return {**radio, "sessions": sessions, "points": points}, added, dropped


def credentials(root=ROOT):
    with (root / "sect.txt").open(encoding="utf-8") as f:
        lines = [line.strip() for line in f]
    url = next((line.split("=", 1)[1].strip().rstrip("/") for line in lines if line.startswith("SUPABASE_URL=")), None)
    secret = next((line for line in lines if line.startswith("sb_secret_")), None)
    if not url or not secret:
        raise ValueError("sect.txt needs SUPABASE_URL= and an sb_secret_ line")
    return url, secret


def rest(auth, method, query, headers=None):
    url, secret = auth
    req = urllib.request.Request(url + "/rest/v1/radio_contrib?" + query, method=method,
                                 headers={"apikey": secret, "Authorization": "Bearer " + secret,
                                          **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=120) as response:
            return json.load(response) if method == "GET" else None
    except urllib.error.HTTPError as e:
        raise RuntimeError(f"Supabase {method} failed: HTTP {e.code}") from None
    except urllib.error.URLError:
        raise RuntimeError(f"Supabase {method} failed: connection error") from None


def fetch_rows(auth, today=None):
    cutoff = (today or date.today()) - timedelta(days=120)
    # Stable identity ordering prevents overlap between Range pages with same-day rows.
    query = f"select=day,floor,x,y,n,aps&day=gte.{cutoff.isoformat()}&order=id.asc"
    rows = []
    while True:
        start = len(rows)
        page = rest(auth, "GET", query, {"Range-Unit": "items", "Range": f"{start}-{start + PAGE_SIZE - 1}"})
        if not isinstance(page, list):
            raise ValueError("Supabase returned an invalid row page")
        rows.extend(dict(normalize_row(row), source=row["day"]) for row in page)
        if len(page) < PAGE_SIZE:
            return rows


def atomic_write(path, data):
    """Use a sibling temporary file so replace is atomic on the same filesystem."""
    path = Path(path)
    fd, temporary = tempfile.mkstemp(prefix="." + path.name + ".", suffix=".tmp", dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def map_bytes(radio):
    return (json.dumps(radio, ensure_ascii=False, separators=(",", ":"), allow_nan=False) + "\n").encode("utf-8")


@contextmanager
def gradle_directory(root):
    """Give Windows Gradle an ASCII working path, releasing only our own mapping."""
    if os.name != "nt" or str(root).isascii():
        yield root
        return
    drive = None
    for letter in "ZYXWVUTSRQPONMLKJIHGFED":
        candidate = letter + ":"
        if os.path.exists(candidate + "\\"):
            continue
        result = subprocess.run(["subst", candidate, str(root)], capture_output=True)
        if result.returncode == 0:
            drive = candidate
            break
    if drive is None:
        raise RuntimeError("No free drive letter for the Gradle repository mapping")
    try:
        yield Path(drive + "\\")
    finally:
        subprocess.run(["subst", drive, "/d"], check=True, capture_output=True)


def parse_benchmark(report):
    rows = {}
    for line in report.splitlines():
        # Later sample-quality tables reuse the config names with different columns.
        if rows and line.startswith("#"):
            break
        if not line.startswith(("| Fused (Wi-Fi", "| Fused, one scan per 30 s")):
            continue
        columns = [v.strip() for v in line.split("|")[1:-1]]
        if columns[0] not in GATE_CONFIGS:
            continue
        if columns[0] in rows or len(columns) < 5:
            raise ValueError("Duplicate or incomplete benchmark row")
        metrics = tuple(Decimal(v.replace("%", "").strip()) for v in columns[2:5])
        if int(columns[1]) <= 0 or not all(v.is_finite() for v in metrics):
            raise ValueError("Benchmark has no finite measurements")
        rows[columns[0]] = (metrics, line)
    if set(rows) != set(GATE_CONFIGS):
        raise ValueError("Benchmark report is missing required fused rows")
    return rows


def run_benchmark(root=ROOT):
    report = root / "app/build/validation/positioning.md"
    if report.exists():
        report.unlink()  # A skipped test must never pass using an earlier report.
    with gradle_directory(root) as work:
        command = [str(work / "gradlew.bat") if os.name == "nt" else "./gradlew",
                   # --rerun: the radio map is not a declared input, so an up-to-date test would reuse the old report
                   ":app:testDebugUnitTest", "--tests", BENCHMARK, "--rerun", "--no-configuration-cache", "-q",
                   "-Dorg.gradle.jvmargs=-Xmx1g -XX:MaxMetaspaceSize=512m -Dfile.encoding=UTF-8",
                   "-Pkotlin.compiler.execution.strategy=in-process"]
        subprocess.run(command, cwd=work, check=True)
    if not report.is_file():
        raise RuntimeError("Replay benchmark produced no report (recordings or building data may be missing)")
    return parse_benchmark(report.read_text(encoding="utf-8"))


def check_quality(baseline, merged):
    failures = []
    for config in GATE_CONFIGS:
        before, after = baseline[config][0], merged[config][0]
        if (after[0] - before[0] > Decimal("0.3") or after[1] - before[1] > Decimal("1.5")
                or before[2] - after[2] > Decimal("0.5")):
            failures.append(config)
    if failures:
        raise RuntimeError("Quality gate failed: " + "; ".join(failures))


def install_map(path, original, baseline, merged, check=False, root=ROOT):
    previous = path.with_name(path.name + ".prev")
    atomic_write(previous, original)
    try:
        if check:
            atomic_write(path, map_bytes(baseline))
            before = run_benchmark(root)
            print("Baseline (crowd removed):", flush=True)
            for config in GATE_CONFIGS:
                print(before[config][1], flush=True)
        atomic_write(path, map_bytes(merged))
        if check:
            after = run_benchmark(root)
            print("Merged:", flush=True)
            for config in GATE_CONFIGS:
                print(after[config][1], flush=True)
            check_quality(before, after)
            print("Quality gate passed.", flush=True)
    except BaseException:
        atomic_write(path, previous.read_bytes())
        print("Restored wifi.json.prev.", file=sys.stderr)
        raise


def positive_days(value):
    days = int(value)
    if days < 1:
        raise argparse.ArgumentTypeError("days must be positive")
    return days


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--input", type=Path)
    parser.add_argument("--batches", choices=("odd", "even", "all"), default="all")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--publish", action="store_true")
    parser.add_argument("--prune-days", type=positive_days)
    args = parser.parse_args(argv)
    if args.publish and not args.check:
        parser.error("--publish requires --check")
    if args.batches != "all" and args.input is None:
        parser.error("--batches requires --input")
    auth = credentials() if args.input is None else None
    if args.input is not None:
        with args.input.open(encoding="utf-8") as f:
            rows = batch_rows(json.load(f), args.batches)
    else:
        rows = fetch_rows(auth)
    original = WIFI.read_bytes()
    radio = json.loads(original)
    fingerprints, cells = aggregate(rows)
    merged, added, dropped = merge_map(radio, fingerprints)
    print(f"Rows read: {len(rows)}; cells: {cells}; BSSIDs dropped (fingerprint entries): {dropped}")
    for floor in sorted({row["floor"] for row in rows} | set(added)):
        print(f"Floor {floor}: {added[floor]} fingerprints added")
    if args.dry_run:
        print("Dry run: no files or server rows changed.")
        return 0
    # Resolve prune credentials before changing the map, including with offline input.
    if args.prune_days is not None and auth is None:
        auth = credentials()
    baseline, _, _ = merge_map(radio, [])
    install_map(WIFI, original, baseline, merged, args.check)
    if args.publish:
        subprocess.run([sys.executable, "-I", str(ROOT / "tools/navi_pack.py")], cwd=ROOT, check=True)
    if args.prune_days is not None:
        cutoff = date.today() - timedelta(days=args.prune_days)
        rest(auth, "DELETE", "day=lt." + cutoff.isoformat())
        print(f"Pruned contributions before {cutoff.isoformat()}.")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit("Interrupted.")
    except Exception as error:
        # Never echo request bodies, URLs, credentials, or exception values from external code.
        message = str(error) if isinstance(error, RuntimeError) else type(error).__name__
        print("radio_learn failed: " + message, file=sys.stderr)
        sys.exit(1)
