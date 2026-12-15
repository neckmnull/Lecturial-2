"""Offline contract + live non-destructive API & protocol security audit.

Offline mode (always runs, zero network access):
    python -I tools/test_api_and_protocol_audit.py -v

Live non-destructive read-only / pre-write-rejection audit:
    LECTURIAL_LIVE_API_AUDIT=1 python -I tools/test_api_and_protocol_audit.py -v

STRICT SAFETY INVARIANTS:
- NEVER uses sb_secret_ or legacy service_role keys against any live endpoint.
- NEVER prints, logs, or embeds raw URLs, keys, tokens, or session cookies from sect.txt.
- NEVER inserts, updates, or deletes any row in Supabase (strictly read-only GET/HEAD or
  pre-write validation rejections that abort before any DML).
"""

import base64
from datetime import date, timedelta
from email.utils import parsedate_to_datetime
import http.client
import json
import math
import os
from pathlib import Path
import re
import socket
import ssl
import sys
import unittest
import urllib.error
import urllib.parse
import urllib.request

from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.serialization import load_der_public_key

sys.dont_write_bytecode = True

ROOT = Path(__file__).resolve().parent.parent


def _read_repo_file(*parts: str) -> str:
    return (ROOT.joinpath(*parts)).read_text(encoding="utf-8")


def _jwt_role(token: str) -> str | None:
    """Faithful port of app/build.gradle.kts lines 27-29 JWT role extraction."""
    if not token.startswith("eyJ"):
        return None
    parts = token.split(".")
    if len(parts) < 2:
        return None
    payload_b64 = parts[1]
    padded = payload_b64 + "=" * (-len(payload_b64) % 4)
    try:
        decoded = base64.urlsafe_b64decode(padded.encode("ascii")).decode("utf-8")
    except Exception:
        return None
    m = re.search(r'"role"\s*:\s*"([^"]+)"', decoded)
    return m.group(1) if m else None


def _simulate_build_gradle_sect_parser(sect_text: str) -> dict[str, str]:
    """Faithful simulation of app/build.gradle.kts lines 19-33 sect.txt parser & guards."""
    sect_lines = [line.strip() for line in sect_text.splitlines()]
    supabase: dict[str, str] = {}
    for line in sect_lines:
        if "=" in line:
            k, v = line.split("=", 1)
            supabase[k.strip()] = v.strip()

    supabase_url = supabase.get("SUPABASE_URL", "").rstrip("/")
    supabase_key = supabase.get("SUPABASE_PUBLISHABLE_KEY")
    if supabase_key is None:
        supabase_key = next((line for line in sect_lines if line.startswith("sb_publishable_")), "")

    supabase_key_role = _jwt_role(supabase_key)
    if supabase_key.startswith("sb_secret_") or supabase_key_role == "service_role":
        raise ValueError(
            "SUPABASE_PUBLISHABLE_KEY in sect.txt is a secret (admin) key: "
            "use the publishable or legacy anon key"
        )
    if supabase_url != "" and not supabase_url.startswith("https://"):
        raise ValueError("SUPABASE_URL in sect.txt must be https://...")

    return {
        "SUPABASE_URL": supabase_url,
        "SUPABASE_KEY": supabase_key,
        "SNAPSHOT_PUBLIC_KEY": supabase.get("SNAPSHOT_PUBLIC_KEY", ""),
        "NAVI_ACCESS_URL": supabase.get("NAVI_ACCESS_URL", ""),
    }


def _make_fake_jwt(payload: dict, pad: bool = False) -> str:
    header = base64.urlsafe_b64encode(b'{"alg":"HS256","typ":"JWT"}').decode("ascii")
    body = base64.urlsafe_b64encode(json.dumps(payload).encode("utf-8")).decode("ascii")
    if not pad:
        header = header.rstrip("=")
        body = body.rstrip("=")
    return f"{header}.{body}.fakesignature"


class OfflineApiContractAuditTests(unittest.TestCase):
    """Static / offline client-vs-server API and protocol security contract parity tests."""

    def test_radio_contributions_bounds_and_crowd_cells_sql_parity(self):
        radio_kt = _read_repo_file(
            "app", "src", "main", "java", "com", "rassvet", "lecturial",
            "data", "navigator", "RadioContributions.kt",
        )
        crowd_kt = _read_repo_file(
            "navigator", "src", "main", "java", "com", "gmcnav", "navi",
            "core", "CrowdCells.kt",
        )
        schema_sql = _read_repo_file("supabase", "schema.sql")

        # Client bounds in RadioContributions.kt
        self.assertIn("sample.floor !in 1..3", radio_kt)
        self.assertIn("sample.x !in 0.0..<380.0", radio_kt)
        self.assertIn("sample.y !in 20.0..<420.0", radio_kt)
        self.assertIn("it in -100f..-20f", radio_kt)
        self.assertIn("limit = 300", radio_kt)
        self.assertIn("TimeUnit.HOURS.toMillis(20)", radio_kt)
        self.assertIn("/rest/v1/rpc/contribute_radio", radio_kt)
        self.assertIn(r'{\"p_cells\":$exported}', radio_kt)

        # Aggregator bounds in CrowdCells.kt
        self.assertIn("if (cells.size >= 400) return", crowd_kt)
        self.assertIn("if (cell.n >= 1000) return", crowd_kt)
        self.assertIn("it.value.n >= 2 && it.value.ap.size >= 5", crowd_kt)
        self.assertIn(".take(60)", crowd_kt)
        self.assertIn("key.x * 2.0 + 1", crowd_kt)
        self.assertIn("key.y * 2.0 + 1", crowd_kt)

        # Mathematical parity: every (x, y) accepted by RadioContributions maps into SQL bounds
        for x in (0.0, 0.001, 1.999, 2.0, 190.5, 378.0, 379.9999):
            cell_x = math.floor(x / 2.0) * 2.0 + 1.0
            self.assertGreaterEqual(cell_x, 0.0)
            self.assertLessEqual(cell_x, 380.0)
        for y in (20.0, 20.001, 21.999, 22.0, 200.5, 418.0, 419.9999):
            cell_y = math.floor(y / 2.0) * 2.0 + 1.0
            self.assertGreaterEqual(cell_y, 20.0)
            self.assertLessEqual(cell_y, 420.0)

        # Server bounds in supabase/schema.sql contribute_radio
        m = re.search(
            r"create or replace function public\.contribute_radio\(p_cells jsonb\)(.*?)end \$\$;",
            schema_sql,
            re.DOTALL | re.IGNORECASE,
        )
        self.assertIsNotNone(m, "contribute_radio SQL definition missing")
        fn = m.group(1)
        self.assertIn("jsonb_array_length(p_cells) not between 1 and 300", fn)
        self.assertIn("f not in (1, 2, 3)", fn)
        self.assertIn("x not between 0 and 380", fn)
        self.assertIn("y not between 20 and 420", fn)
        self.assertIn("n not between 1 and 1000", fn)
        self.assertIn("n <> trunc(n)", fn)
        self.assertIn("count_ap not between 5 and 60", fn)
        self.assertIn("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$", fn)
        self.assertIn("not between -100 and -20", fn)
        self.assertIn("lock table public.radio_contrib in share row exclusive mode", fn)
        self.assertIn("> 10000 then", fn)
        self.assertIn("+ jsonb_array_length(p_cells) > 100000 then", fn)

        # Table isolation for radio_contrib
        self.assertIn("alter table public.radio_contrib enable row level security;", schema_sql)
        self.assertIn(
            "revoke all on public.radio_contrib from public, anon, authenticated, service_role;",
            schema_sql,
        )
        self.assertIn("grant select, delete on public.radio_contrib to service_role;", schema_sql)

    def test_security_md_matches_schema_radio_limits(self):
        # docs/SECURITY.md states the same limits supabase/schema.sql enforces.
        security_md = _read_repo_file("docs", "SECURITY.md")
        schema_sql = _read_repo_file("supabase", "schema.sql")
        self.assertNotIn("200 000", security_md)
        self.assertIn("10 000", security_md)
        self.assertIn("100 000", security_md)
        self.assertIn("where day = current_date) + jsonb_array_length(p_cells) > 10000", schema_sql)
        self.assertIn("from public.radio_contrib) + jsonb_array_length(p_cells) > 100000", schema_sql)

    def test_navigator_pack_and_navi_access_protocol_parity(self):
        pack_kt = _read_repo_file(
            "app", "src", "main", "java", "com", "rassvet", "lecturial",
            "data", "navigator", "NavigatorPack.kt",
        )
        navi_pack_py = _read_repo_file("tools", "navi_pack.py")
        navi_access_js = _read_repo_file("yandex", "navi-access", "index.js")
        lks_client_kt = _read_repo_file(
            "app", "src", "main", "java", "com", "rassvet", "lecturial",
            "data", "lks", "LksClient.kt",
        )

        # Exact AAD parity between Android client and Python pack builder
        kt_aad = re.search(r'AAD\s*=\s*"([^"]+)"\.toByteArray\(\)', pack_kt)
        py_aad = re.search(r'AAD\s*=\s*b"([^"]+)"', navi_pack_py)
        self.assertIsNotNone(kt_aad)
        self.assertIsNotNone(py_aad)
        self.assertEqual(kt_aad.group(1), "lecturial-navi-pack-v1")
        self.assertEqual(kt_aad.group(1), py_aad.group(1))

        # Crypto layout parity: 12-byte nonce + AES/GCM/NoPadding + 128-bit tag
        self.assertIn('Cipher.getInstance("AES/GCM/NoPadding")', pack_kt)
        self.assertIn("GCMParameterSpec(128, blob, 0, 12)", pack_kt)
        self.assertIn("secrets.token_bytes(12)", navi_pack_py)
        self.assertIn("secrets.token_bytes(32)", navi_pack_py)

        # Client checks HTTPS on returned pack URL and handles 403 as NeedLks
        self.assertIn('if (url.toHttpUrlOrNull()?.isHttps != true)', pack_kt)
        self.assertIn("if (r.code == 403) return null", pack_kt)
        self.assertIn('SecretBox("lecturial_navi_pack")', pack_kt)
        self.assertIn("noBackupFilesDir", pack_kt)

        # Yandex navi-access server contract
        self.assertIn('const LKS = "https://lks.siriusuniversity.ru";', navi_access_js)
        self.assertIn('"Cache-Control": "no-store"', navi_access_js)
        self.assertIn('event.httpMethod !== "POST") return answer(405', navi_access_js)
        self.assertIn("cookie.length > 8192 || !/^[\\x20-\\x7e]+$/.test(cookie)", navi_access_js)
        self.assertIn("return answer(400", navi_access_js)
        self.assertIn("return answer(403", navi_access_js)
        self.assertIn("return answer(200, { url: process.env.NAVI_URL, key: process.env.NAVI_KEY })", navi_access_js)

        # Dashboard detection parity between navi-access and LksClient
        for marker in ("/dashboard", "/login", "wire:initial-data", "user-notifications-menu"):
            self.assertIn(marker, navi_access_js)
            self.assertIn(marker, lks_client_kt)

    def test_shared_schedule_signing_and_override_soft_policy_parity(self):
        shared_kt = _read_repo_file(
            "app", "src", "main", "java", "com", "rassvet", "lecturial",
            "data", "supabase", "SharedSchedule.kt",
        )
        curated_kt = _read_repo_file(
            "app", "src", "main", "java", "com", "rassvet", "lecturial",
            "data", "supabase", "CuratedSchedule.kt",
        )
        curator_kt = _read_repo_file(
            "app", "src", "main", "java", "com", "rassvet", "lecturial",
            "data", "supabase", "CuratorAccount.kt",
        )
        submit_ts = _read_repo_file("supabase", "functions", "submit-schedule", "submit.ts")
        submit_idx_ts = _read_repo_file("supabase", "functions", "submit-schedule", "index.ts")
        refresh_js = _read_repo_file("yandex", "refresh-schedule", "index.js")
        schema_sql = _read_repo_file("supabase", "schema.sql")

        # Envelope version v = 1 across client, edge submitter, and Yandex refresher
        self.assertIn('o["v"]?.jsonPrimitive?.content != "1"', shared_kt)
        self.assertIn("v: 1, group, weekStart: w.weekStart, fetchedAt: now", submit_ts)
        self.assertIn("v: 1, group, weekStart: w.weekStart, fetchedAt, data: { events: w.events }", refresh_js)

        # ECDSA P-256 / SHA-256 raw 64-byte r||s parity
        self.assertIn("if (rawSignature.size != 64) return false", shared_kt)
        self.assertIn('Signature.getInstance("SHA256withECDSA")', shared_kt)
        self.assertIn("rawToDer(rawSignature)", shared_kt)
        self.assertIn('{ name: "ECDSA", namedCurve: "P-256" }', submit_ts)
        self.assertIn('{ name: "ECDSA", hash: "SHA-256" }', submit_ts)
        self.assertIn('{ name: "ECDSA", namedCurve: "P-256" }', refresh_js)
        self.assertIn('{ name: "ECDSA", hash: "SHA-256" }', refresh_js)

        # MAX_WEEKS = 6 parity across client, edge function, and SQL refresher_publish
        self.assertIn("private const val SHARED_MAX_WEEKS = 6", curated_kt)
        self.assertIn("const MAX_WEEKS = 6;", submit_ts)
        self.assertIn("jsonb_array_length(p_weeks) > 6", schema_sql)

        # 70-day window and 20-group cap parity
        self.assertIn("Math.abs(daysBetween(today, w.weekStart)) > 70", submit_ts)
        self.assertIn("p_to - p_from <= 70", schema_sql)
        self.assertIn("p_to - p_from > 70", schema_sql)
        self.assertIn("abs((w->>'week_start')::date - current_date) > 70", schema_sql)
        self.assertIn("groups.take(20)", curated_kt)
        self.assertIn("cardinality(p_groups) <= 20", schema_sql)

        # Soft policy: OVERRIDE_COLUMNS exact parity across SQL, Edge, Yandex refresher, and Client
        expected_public_cols = {
            "id", "group_name", "date", "start_time", "action",
            "new_start_time", "end_time", "discipline", "type",
            "classroom", "teachers", "comment", "online_url",
        }
        forbidden_private_cols = {"created_by", "updated_at"}

        m_edge = re.search(r'const OVERRIDE_COLUMNS = "([^"]+)";', submit_ts)
        self.assertIsNotNone(m_edge)
        edge_cols = set(m_edge.group(1).split(","))
        self.assertEqual(edge_cols, expected_public_cols)
        self.assertTrue(edge_cols.isdisjoint(forbidden_private_cols))

        m_sql = re.search(
            r"function public\.schedule_changes.*?jsonb_build_object\((.*?)\)\s*order by",
            schema_sql,
            re.DOTALL,
        )
        self.assertIsNotNone(m_sql)
        sql_cols = set(re.findall(r"'([a-z_]+)'\s*,\s*o\.[a-z_]+", m_sql.group(1)))
        self.assertEqual(sql_cols, expected_public_cols)
        self.assertTrue(sql_cols.isdisjoint(forbidden_private_cols))

        # Yandex refresher strips created_by and updated_at before signing
        self.assertIn(".map(({ created_by, updated_at, ...pair }) => pair)", refresh_js)

        # Client parseOverrides reads the exact same 13 public fields (and never created_by/updated_at)
        m_parse = re.search(r"internal fun parseOverrides\(rows: JsonArray\).*?\n\}", curated_kt, re.DOTALL)
        self.assertIsNotNone(m_parse)
        parse_body = m_parse.group(0)
        client_cols = set(re.findall(r'o(?:\.text\(|\[\s*)"([a-z_]+)"', parse_body))
        self.assertEqual(client_cols, expected_public_cols)
        self.assertTrue(client_cols.isdisjoint(forbidden_private_cols))

        # CuratorAccount actions match SQL schedule_overrides check constraint
        self.assertIn("check (action in ('cancel', 'change', 'add'))", schema_sql)
        for act in ('"cancel"', '"change"', '"add"'):
            self.assertIn(act, curator_kt)
        self.assertIn("status === 500 ? \"internal error\"", submit_idx_ts)
        self.assertIn("export const MAX_BODY = 1_500_000;", submit_ts)

    def test_supabase_schema_rls_and_security_definer_hardening(self):
        schema_sql = _read_repo_file("supabase", "schema.sql")

        # All 5 public tables have RLS enabled
        for table in (
            "curator_groups",
            "schedule_overrides",
            "schedule_snapshots",
            "tracked_groups",
            "radio_contrib",
        ):
            self.assertIn(f"alter table public.{table} enable row level security;", schema_sql)

        # Direct anon access revoked on all sensitive tables
        self.assertIn("revoke all on public.schedule_overrides, public.curator_groups from anon;", schema_sql)
        self.assertIn(
            "revoke all on public.schedule_snapshots, public.tracked_groups from anon, authenticated;",
            schema_sql,
        )
        self.assertIn(
            "revoke all on public.radio_contrib from public, anon, authenticated, service_role;",
            schema_sql,
        )
        self.assertNotRegex(schema_sql, r"grant\s+[^;]*\bon\s+public\.curator_groups\s+to\s+[^;]*\banon\b")

        # Private schema holds only hashed refresher tokens
        self.assertIn("revoke all on schema lecturial_private from public, anon, authenticated;", schema_sql)
        self.assertIn("encode(sha256(convert_to(p_token, 'UTF8')), 'hex')", schema_sql)

        # Every SECURITY DEFINER function sets search_path = ''
        definer_names: set[str] = set()
        for fn_block in re.finditer(
            r"create or replace function\s+([a-z0-9_.]+)\(([^)]*)\).*?as \$\$",
            schema_sql,
            re.DOTALL | re.IGNORECASE,
        ):
            header = fn_block.group(0)
            fn_name = fn_block.group(1)
            if "security definer" in header.lower():
                definer_names.add(fn_name.lower())
                self.assertIn(
                    "set search_path = ''",
                    header.lower(),
                    f"SECURITY DEFINER function {fn_name} missing set search_path = ''",
                )
        self.assertEqual(
            definer_names,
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

        # All 4 refresher_* functions verify token as first action
        for fn_name in ("refresher_stale_groups", "refresher_overrides", "refresher_publish", "refresher_drop"):
            m = re.search(
                rf"create or replace function public\.{fn_name}\(.*?begin\s+(.*?)end \$\$;",
                schema_sql,
                re.DOTALL | re.IGNORECASE,
            )
            self.assertIsNotNone(m, f"Missing {fn_name}")
            first_stmt = m.group(1).strip().splitlines()[0].strip()
            self.assertEqual(first_stmt, "perform lecturial_private.check_refresher(p_token);")

        # want_schedule validates group, range, install, and busy cap before INSERT
        m_want = re.search(
            r"create or replace function public\.want_schedule\(.*?begin(.*?)end \$\$;",
            schema_sql,
            re.DOTALL | re.IGNORECASE,
        )
        self.assertIsNotNone(m_want)
        want_body = m_want.group(1)
        idx_bad_group = want_body.index("raise exception 'bad group'")
        idx_bad_range = want_body.index("raise exception 'bad range'")
        idx_bad_install = want_body.index("raise exception 'bad install'")
        idx_busy = want_body.index("raise exception 'busy'")
        idx_insert = want_body.index("insert into public.tracked_groups")
        self.assertLess(idx_bad_group, idx_insert)
        self.assertLess(idx_bad_range, idx_insert)
        self.assertLess(idx_bad_install, idx_insert)
        self.assertLess(idx_busy, idx_insert)

    def test_build_gradle_sect_txt_parser_and_secret_guards(self):
        gradle_kts = _read_repo_file("app", "build.gradle.kts")

        # Verify source guards exist verbatim in app/build.gradle.kts
        self.assertIn('!supabaseKey.startsWith("sb_secret_") && !supabaseKey.startsWith("sbp_")', gradle_kts)
        self.assertIn('supabaseKeyRole == "anon"', gradle_kts)
        self.assertIn('supabaseUrl.isEmpty() || supabaseUrl.startsWith("https://")', gradle_kts)
        self.assertIn('buildConfigField("String", "SUPABASE_URL"', gradle_kts)
        self.assertIn('buildConfigField("String", "SUPABASE_KEY"', gradle_kts)
        self.assertIn('buildConfigField("String", "SNAPSHOT_PUBLIC_KEY"', gradle_kts)
        self.assertIn('buildConfigField("String", "NAVI_ACCESS_URL"', gradle_kts)

        # Reject sb_secret_ key
        with self.assertRaises(ValueError):
            _simulate_build_gradle_sect_parser(
                "SUPABASE_URL=https://example.supabase.co\n"
                "SUPABASE_PUBLISHABLE_KEY=sb_secret_dummy_test_value\n"
            )

        # Reject legacy service_role JWT (unpadded and padded)
        for pad in (False, True):
            svc_jwt = _make_fake_jwt({"iss": "supabase", "role": "service_role"}, pad=pad)
            with self.assertRaises(ValueError):
                _simulate_build_gradle_sect_parser(
                    f"SUPABASE_URL=https://example.supabase.co\nSUPABASE_PUBLISHABLE_KEY={svc_jwt}\n"
                )

        # Reject non-HTTPS SUPABASE_URL
        for bad_url in ("http://example.supabase.co", "ftp://example.supabase.co", "example.supabase.co"):
            with self.assertRaises(ValueError):
                _simulate_build_gradle_sect_parser(
                    f"SUPABASE_URL={bad_url}\nSUPABASE_PUBLISHABLE_KEY=sb_publishable_dummy_ok\n"
                )

        # Accept explicit sb_publishable_ key and trim trailing slash
        cfg = _simulate_build_gradle_sect_parser(
            "SUPABASE_URL=https://example.supabase.co/\n"
            "SUPABASE_PUBLISHABLE_KEY=sb_publishable_dummy_ok\n"
            "SNAPSHOT_PUBLIC_KEY=AAAA\n"
            "NAVI_ACCESS_URL=https://functions.yandexcloud.net/dummy\n"
        )
        self.assertEqual(cfg["SUPABASE_URL"], "https://example.supabase.co")
        self.assertEqual(cfg["SUPABASE_KEY"], "sb_publishable_dummy_ok")

        # Accept bare sb_publishable_ line even when a bare sb_secret_ line is in the same sect.txt
        cfg_bare = _simulate_build_gradle_sect_parser(
            "sb_secret_should_never_be_picked\n"
            "SUPABASE_URL=https://example.supabase.co\n"
            "sb_publishable_bare_line_ok\n"
        )
        self.assertEqual(cfg_bare["SUPABASE_KEY"], "sb_publishable_bare_line_ok")
        self.assertFalse(cfg_bare["SUPABASE_KEY"].startswith("sb_secret_"))

        # Accept legacy anon JWT
        anon_jwt = _make_fake_jwt({"iss": "supabase", "role": "anon"})
        cfg_anon = _simulate_build_gradle_sect_parser(
            f"SUPABASE_URL=https://example.supabase.co\nSUPABASE_PUBLISHABLE_KEY={anon_jwt}\n"
        )
        self.assertEqual(cfg_anon["SUPABASE_KEY"], anon_jwt)

        # Empty sect.txt disables Supabase feature cleanly
        cfg_empty = _simulate_build_gradle_sect_parser("")
        self.assertEqual(cfg_empty["SUPABASE_URL"], "")
        self.assertEqual(cfg_empty["SUPABASE_KEY"], "")

        # NAVI_ACCESS_URL is checked at build time like SUPABASE_URL: https and a real host.
        self.assertIn("NAVI_ACCESS_URL", gradle_kts.split("android {")[0])
        self.assertIn('Regex("""https://[^/?#@]+[.][^/?#@]+(/.*)?""")', gradle_kts)

    def test_network_security_config_and_updater_supply_chain_contract(self):
        nsc_xml = _read_repo_file("app", "src", "main", "res", "xml", "network_security_config.xml")
        updater_kt = _read_repo_file(
            "app", "src", "main", "java", "com", "rassvet", "lecturial",
            "data", "network", "GitHubUpdateChecker.kt",
        )

        self.assertIn('cleartextTrafficPermitted="false"', nsc_xml)
        self.assertIn('<certificates src="system" />', nsc_xml)
        base_section = nsc_xml.split("<debug-overrides>")[0]
        self.assertNotIn('src="user"', base_section)

        self.assertIn('"https://api.github.com/repos/neckmnull/Lecturial-2/releases/latest"', updater_kt)
        self.assertIn('"https://github.com/neckmnull/Lecturial-2/releases/"', updater_kt)
        self.assertIn('"https://github.com/neckmnull/Lecturial-2/releases/download/"', updater_kt)
        self.assertIn("MAX_APK_BYTES = 250L * 1024L * 1024L", updater_kt)
        self.assertIn('removePrefix("sha256:")', updater_kt)
        self.assertIn('Regex("sha256:[0-9a-f]{64}")', updater_kt)
        self.assertIn("internal fun isSameAppUpdate", updater_kt)


def _load_public_sect_config() -> dict[str, str]:
    """Load ONLY APK-public endpoints and keys from sect.txt in memory.
    NEVER reads or exposes sb_secret_.
    """
    sect_path = ROOT / "sect.txt"
    if not sect_path.is_file():
        raise unittest.SkipTest("sect.txt not present; cannot run live API audit")
    lines = [line.strip() for line in sect_path.read_text(encoding="utf-8").splitlines()]
    kv: dict[str, str] = {}
    for line in lines:
        if "=" in line:
            k, v = line.split("=", 1)
            kv[k.strip()] = v.strip()

    supabase_url = kv.get("SUPABASE_URL", "").rstrip("/")
    publishable_key = kv.get("SUPABASE_PUBLISHABLE_KEY") or next(
        (line for line in lines if line.startswith("sb_publishable_")), ""
    )
    navi_access_url = kv.get("NAVI_ACCESS_URL", "").strip()
    snapshot_public_key = kv.get("SNAPSHOT_PUBLIC_KEY", "").strip()

    if not supabase_url or not publishable_key:
        raise unittest.SkipTest("SUPABASE_URL or publishable key missing in sect.txt")
    if publishable_key.startswith("sb_secret_") or _jwt_role(publishable_key) == "service_role":
        raise AssertionError("SAFETY ABORT: refusing to use secret/service_role key against live API!")

    return {
        "supabase_url": supabase_url,
        "publishable_key": publishable_key,
        "navi_access_url": navi_access_url,
        "snapshot_public_key": snapshot_public_key,
    }


def _redact(text: str, cfg: dict[str, str]) -> str:
    """Scrub all URLs, hosts, and keys from any diagnostic text."""
    out = text
    for key, placeholder in (
        ("supabase_url", "<SUPABASE_URL>"),
        ("navi_access_url", "<NAVI_ACCESS_URL>"),
        ("publishable_key", "<SUPABASE_PUBLISHABLE_KEY>"),
        ("snapshot_public_key", "<SNAPSHOT_PUBLIC_KEY>"),
    ):
        val = cfg.get(key, "")
        if val:
            out = out.replace(val, placeholder)
            parsed = urllib.parse.urlparse(val)
            if parsed.netloc:
                out = out.replace(parsed.netloc, f"{placeholder}_HOST")
    out = re.sub(r"sb_secret_[A-Za-z0-9._-]+", "<REDACTED_SB_SECRET>", out)
    out = re.sub(r"sb_publishable_[A-Za-z0-9._-]+", "<REDACTED_SB_PUBLISHABLE>", out)
    out = re.sub(r"https?://[a-z0-9-]+\.supabase\.co", "<SUPABASE_URL>", out, flags=re.IGNORECASE)
    out = re.sub(r"[a-z0-9-]+\.supabase\.co", "<SUPABASE_URL>_HOST", out, flags=re.IGNORECASE)
    out = re.sub(
        r"https?://functions\.yandexcloud\.net/[A-Za-z0-9_-]+",
        "<NAVI_ACCESS_URL>",
        out,
        flags=re.IGNORECASE,
    )
    return out


def _http_call(
    url: str,
    method: str = "GET",
    headers: dict[str, str] | None = None,
    body: bytes | None = None,
    timeout: int = 20,
) -> tuple[int, dict[str, str], str]:
    req = urllib.request.Request(url, data=body, method=method, headers=headers or {})
    ctx = ssl.create_default_context()
    try:
        with urllib.request.urlopen(req, timeout=timeout, context=ctx) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            hdrs = {k.lower(): v for k, v in resp.headers.items()}
            return resp.status, hdrs, raw
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", errors="replace")
        hdrs = {k.lower(): v for k, v in exc.headers.items()} if exc.headers else {}
        return exc.code, hdrs, raw


def _parse_set_cookie_flags(cookie_headers: list[str]) -> list[dict[str, object]]:
    """Extract ONLY cookie names and security flags (never cookie values)."""
    parsed = []
    for raw in cookie_headers:
        parts = [p.strip() for p in raw.split(";") if p.strip()]
        if not parts:
            continue
        name = parts[0].split("=", 1)[0].strip()
        flags_lower = {p.lower(): p for p in parts[1:]}
        samesite = None
        for k, orig in flags_lower.items():
            if k.startswith("samesite="):
                samesite = orig.split("=", 1)[1].strip()
        parsed.append({
            "name": name,
            "secure": "secure" in flags_lower,
            "httponly": "httponly" in flags_lower,
            "samesite": samesite,
        })
    return parsed


def _https_inspect_endpoint(host: str, path: str, user_agent: str, timeout: int = 15) -> dict[str, object]:
    """Single read-only GET over verified TLS returning TLS version, cipher, status, and security headers."""
    ctx = ssl.create_default_context()
    conn = http.client.HTTPSConnection(host, 443, timeout=timeout, context=ctx)
    try:
        conn.request("GET", path, headers={"User-Agent": user_agent, "Accept": "text/html,application/xhtml+xml"})
        resp = conn.getresponse()
        # Drain a small prefix only (no need to keep body)
        resp.read(4096)
        tls_version = conn.sock.version() if conn.sock else None
        cipher = conn.sock.cipher()[0] if conn.sock and conn.sock.cipher() else None
        set_cookies = _parse_set_cookie_flags(resp.headers.get_all("Set-Cookie") or [])
        sec_headers = {
            name: resp.getheader(name)
            for name in (
                "Strict-Transport-Security",
                "X-Frame-Options",
                "Content-Security-Policy",
                "X-Content-Type-Options",
                "Referrer-Policy",
                "Location",
            )
            if resp.getheader(name) is not None
        }
        return {
            "status": resp.status,
            "tls": tls_version,
            "cipher": cipher,
            "headers": sec_headers,
            "cookies": set_cookies,
        }
    finally:
        conn.close()


@unittest.skipUnless(
    os.environ.get("LECTURIAL_LIVE_API_AUDIT") == "1",
    "Set LECTURIAL_LIVE_API_AUDIT=1 for live non-destructive API audit",
)
class LiveReadOnlyApiSecurityAuditTests(unittest.TestCase):
    """Non-destructive read-only & pre-write-rejection live API security audit."""

    cfg: dict[str, str] = {}

    @classmethod
    def setUpClass(cls):
        cls.cfg = _load_public_sect_config()

    def _sb_headers(self, json_body: bool = False) -> dict[str, str]:
        h = {"apikey": self.cfg["publishable_key"], "Accept": "application/json"}
        if json_body:
            h["Content-Type"] = "application/json"
        return h

    def _log_fact(self, label: str, detail: str) -> None:
        print(f"\n[LIVE_FACT] {label}: {_redact(detail, self.cfg)}", flush=True)

    def test_01_public_sect_config_and_snapshot_pubkey_valid(self):
        self.assertTrue(self.cfg["supabase_url"].startswith("https://"))
        self.assertTrue(self.cfg["publishable_key"].startswith("sb_publishable_"))
        self.assertFalse(self.cfg["publishable_key"].startswith("sb_secret_"))
        if self.cfg["navi_access_url"]:
            self.assertTrue(self.cfg["navi_access_url"].startswith("https://"))

        spki_b64 = self.cfg["snapshot_public_key"]
        self.assertTrue(bool(spki_b64), "SNAPSHOT_PUBLIC_KEY should be present in sect.txt")
        spki_der = base64.b64decode(spki_b64)
        pub = load_der_public_key(spki_der)
        self.assertIsInstance(pub, ec.EllipticCurvePublicKey)
        self.assertIsInstance(pub.curve, ec.SECP256R1)
        self._log_fact("PUBLIC_CONFIG", f"supabase=https, key=sb_publishable, spki_der_bytes={len(spki_der)}, curve=P-256")

    def test_02_supabase_rls_and_table_lockdown(self):
        tables = (
            "schedule_overrides",
            "curator_groups",
            "schedule_snapshots",
            "tracked_groups",
            "radio_contrib",
        )
        summary = {}
        for table in tables:
            url = f"{self.cfg['supabase_url']}/rest/v1/{table}?select=*&limit=5"
            status, _hdrs, body = _http_call(url, method="GET", headers=self._sb_headers())
            if status == 200:
                parsed = json.loads(body)
                self.assertEqual(parsed, [], f"Table {table} leaked rows to anon!")
                shape = "empty_list"
            else:
                self.assertIn(status, (401, 403, 404), f"Unexpected status {status} on table {table}")
                try:
                    err = json.loads(body)
                    shape = f"error(code={err.get('code')},msg={err.get('message')})"
                except Exception:
                    shape = f"non_json(len={len(body)})"
            summary[table] = f"HTTP {status} {shape}"
        self._log_fact("SUPABASE_RLS_TABLES", json.dumps(summary, ensure_ascii=False))

    def test_03_supabase_postgrest_openapi_root(self):
        url = f"{self.cfg['supabase_url']}/rest/v1/"
        results = {}
        for accept in ("application/openapi+json", "application/json"):
            hdrs = {"apikey": self.cfg["publishable_key"], "Accept": accept}
            status, _rhdrs, body = _http_call(url, method="GET", headers=hdrs)
            # Never leaks private schema regardless of whether OpenAPI is enabled
            self.assertNotIn("lecturial_private", body)
            self.assertNotIn("refresher_tokens", body)
            self.assertIn(status, (200, 401, 403, 404))
            if status == 200:
                doc = json.loads(body)
                paths = sorted(doc.get("paths", {}).keys())
                defs = sorted(doc.get("definitions", {}).keys())
                spec_ver = doc.get("swagger") or doc.get("openapi")
                results[accept] = f"HTTP 200 EXPOSED spec={spec_ver} paths={paths} defs={defs}"
            else:
                results[accept] = f"HTTP {status} {_redact(body.strip()[:120], self.cfg)}"
        self._log_fact("SUPABASE_OPENAPI", json.dumps(results, ensure_ascii=False))

    def test_04_supabase_storage_navi_bucket_listing_closed(self):
        url = f"{self.cfg['supabase_url']}/storage/v1/object/list/navi"
        status, _hdrs, body = _http_call(
            url,
            method="POST",
            headers=self._sb_headers(json_body=True),
            body=json.dumps({"prefix": ""}).encode("utf-8"),
        )
        if status == 200:
            items = json.loads(body)
            self.assertEqual(items, [], "navi storage bucket listing exposed files to anon!")
            self._log_fact("SUPABASE_STORAGE_NAVI_LIST", "HTTP 200 [] (listing closed)")
        else:
            self.assertIn(status, (400, 401, 403, 404))
            self._log_fact("SUPABASE_STORAGE_NAVI_LIST", f"HTTP {status} {_redact(body[:160], self.cfg)}")

    def test_05_supabase_rpc_schedule_changes_readonly_and_caps(self):
        url = f"{self.cfg['supabase_url']}/rest/v1/rpc/schedule_changes"
        # 1. Single nonexistent group
        s1, _, b1 = _http_call(
            url, method="POST", headers=self._sb_headers(json_body=True),
            body=json.dumps({
                "p_groups": ["__audit_readonly_nonexistent__"],
                "p_from": "2026-12-07",
                "p_to": "2026-12-13",
            }).encode("utf-8"),
        )
        self.assertEqual(s1, 200)
        self.assertEqual(json.loads(b1), [])

        # 2. 21-group cap (> 20 returns [])
        s2, _, b2 = _http_call(
            url, method="POST", headers=self._sb_headers(json_body=True),
            body=json.dumps({
                "p_groups": [f"__audit_g{i}__" for i in range(21)],
                "p_from": "2026-12-07",
                "p_to": "2026-12-13",
            }).encode("utf-8"),
        )
        self.assertEqual(s2, 200)
        self.assertEqual(json.loads(b2), [])

        # 3. 80-day cap (> 70 returns [])
        s3, _, b3 = _http_call(
            url, method="POST", headers=self._sb_headers(json_body=True),
            body=json.dumps({
                "p_groups": ["__audit_readonly_nonexistent__"],
                "p_from": "2026-10-01",
                "p_to": "2026-12-20",
            }).encode("utf-8"),
        )
        self.assertEqual(s3, 200)
        self.assertEqual(json.loads(b3), [])
        self._log_fact("RPC_SCHEDULE_CHANGES", f"single={s1}[], 21groups={s2}[], 80days={s3}[]")

    def test_06_supabase_rpc_refresher_auth_gate(self):
        url_stale = f"{self.cfg['supabase_url']}/rest/v1/rpc/refresher_stale_groups"
        s1, _, b1 = _http_call(
            url_stale, method="POST", headers=self._sb_headers(json_body=True),
            body=json.dumps({
                "p_token": "invalid_audit_probe",
                "p_limit": 1,
                "p_stale_minutes": 30,
                "p_wanted_days": 14,
            }).encode("utf-8"),
        )
        self.assertIn(s1, (400, 401, 403))
        self.assertIn("forbidden", b1.lower())
        self.assertNotIn("group_name", b1)

        url_ovr = f"{self.cfg['supabase_url']}/rest/v1/rpc/refresher_overrides"
        s2, _, b2 = _http_call(
            url_ovr, method="POST", headers=self._sb_headers(json_body=True),
            body=json.dumps({
                "p_token": "invalid_audit_probe",
                "p_group": "__audit_readonly_nonexistent__",
                "p_from": "2026-12-07",
                "p_to": "2026-12-13",
            }).encode("utf-8"),
        )
        self.assertIn(s2, (400, 401, 403))
        self.assertIn("forbidden", b2.lower())
        self._log_fact(
            "RPC_REFRESHER_AUTH",
            f"stale_groups=HTTP {s1} {b1.strip()[:120]} | overrides=HTTP {s2} {b2.strip()[:120]}",
        )

    def test_07_supabase_rpc_contribute_radio_prewrite_validation(self):
        url = f"{self.cfg['supabase_url']}/rest/v1/rpc/contribute_radio"
        # Empty array fails at line 284 ('bad batch size') before lock/insert
        s1, _, b1 = _http_call(
            url, method="POST", headers=self._sb_headers(json_body=True),
            body=json.dumps({"p_cells": []}).encode("utf-8"),
        )
        self.assertEqual(s1, 400)
        self.assertIn("bad batch size", b1)

        # Floor 99 fails at line 298 ('bad cell range') before lock/insert
        s2, _, b2 = _http_call(
            url, method="POST", headers=self._sb_headers(json_body=True),
            body=json.dumps({
                "p_cells": [{"f": 99, "x": 10, "y": 30, "n": 2, "ap": {"aa:bb:cc:dd:ee:01": -60}}],
            }).encode("utf-8"),
        )
        self.assertEqual(s2, 400)
        self.assertIn("bad cell range", b2)
        self._log_fact(
            "RPC_CONTRIBUTE_RADIO",
            f"empty=HTTP {s1} ({json.loads(b1).get('message')}) | floor99=HTTP {s2} ({json.loads(b2).get('message')})",
        )

    def test_08_supabase_rpc_want_schedule_prewrite_validation(self):
        # Strictly invalid group '!' fails at schema.sql:150 ('bad group') BEFORE line 159 INSERT.
        url = f"{self.cfg['supabase_url']}/rest/v1/rpc/want_schedule"
        s1, _, b1 = _http_call(
            url, method="POST", headers=self._sb_headers(json_body=True),
            body=json.dumps({
                "p_group": "!",
                "p_from": "2026-12-07",
                "p_to": "2026-12-13",
                "p_install": "audit_probe_1234",
            }).encode("utf-8"),
        )
        self.assertEqual(s1, 400)
        self.assertIn("bad group", b1)
        self._log_fact("RPC_WANT_SCHEDULE", f"bad_group_bang=HTTP {s1} ({json.loads(b1).get('message')})")

    def test_09_supabase_edge_submit_schedule_non_destructive(self):
        url = f"{self.cfg['supabase_url']}/functions/v1/submit-schedule"
        # 1. GET -> 405 Method Not Allowed (also grabs live server Date for valid Monday calculation)
        s_get, h_get, b_get = _http_call(url, method="GET", headers=self._sb_headers())
        self.assertEqual(s_get, 405)

        if "date" in h_get:
            server_today = parsedate_to_datetime(h_get["date"]).date()
        else:
            server_today = date.today()
        valid_monday = (server_today - timedelta(days=server_today.weekday())).isoformat()

        # 2. POST invalid JSON -> 400
        s_bad_json, _, b_bad_json = _http_call(
            url, method="POST", headers=self._sb_headers(json_body=True), body=b"{bad",
        )
        self.assertEqual(s_bad_json, 400)

        # 3. POST impossible calendar date "2026-02-99" -> empirically observe 400 vs 500, no info leak
        s_bad_date, _, b_bad_date = _http_call(
            url, method="POST", headers=self._sb_headers(json_body=True),
            body=json.dumps({
                "group": "test",
                "lease": "00000000-0000-0000-0000-000000000000",
                "install": "audit_12345678",
                "weeks": [{"weekStart": "2026-02-99", "events": {}}],
            }).encode("utf-8"),
        )
        self.assertIn(s_bad_date, (400, 500))
        bad_date_lower = b_bad_date.lower()
        for leak_token in (
            "tracked_groups", "schedule_snapshots", "schedule_overrides",
            "lease_token", "pending_ip", "rangeerror", ".ts:", "at mondayof",
        ):
            self.assertNotIn(leak_token, bad_date_lower, f"Error body leaked internal detail: {leak_token}")

        # 4. POST valid Monday + fake UUID lease -> 403 ("no lease"), 0 rows modified
        s_no_lease, _, b_no_lease = _http_call(
            url, method="POST", headers=self._sb_headers(json_body=True),
            body=json.dumps({
                "group": "__audit_readonly_nonexistent__",
                "lease": "00000000-0000-0000-0000-000000000000",
                "install": "audit_12345678",
                "weeks": [{"weekStart": valid_monday, "events": {}}],
            }).encode("utf-8"),
        )
        self.assertEqual(s_no_lease, 403)
        self.assertIn("no lease", b_no_lease)

        self._log_fact(
            "EDGE_SUBMIT_SCHEDULE",
            f"GET={s_get}({b_get.strip()}) | bad_json={s_bad_json}({b_bad_json.strip()[:80]}) | "
            f"date_2026-02-99={s_bad_date}({b_bad_date.strip()[:80]}) | "
            f"fake_lease({valid_monday})={s_no_lease}({b_no_lease.strip()[:80]})",
        )

    def test_10_yandex_navi_access_non_destructive(self):
        url = self.cfg["navi_access_url"]
        if not url:
            self.skipTest("NAVI_ACCESS_URL not configured in sect.txt")

        # 1. GET -> 405 + Cache-Control: no-store
        s_get, h_get, b_get = _http_call(url, method="GET")
        self.assertEqual(s_get, 405)
        self.assertIn("no-store", h_get.get("cache-control", "").lower())

        # 2. POST CRLF cookie -> 400 (rejected before upstream fetch)
        s_crlf, h_crlf, b_crlf = _http_call(
            url,
            method="POST",
            headers={"Content-Type": "application/json"},
            body=json.dumps({"lks": "session=1\r\nX-Injected: 1"}).encode("utf-8"),
        )
        self.assertEqual(s_crlf, 400)
        self.assertIn("no-store", h_crlf.get("cache-control", "").lower())

        # 3. POST invalid session cookie -> 403, must NOT return url or key
        s_inv, h_inv, b_inv = _http_call(
            url,
            method="POST",
            headers={"Content-Type": "application/json"},
            body=json.dumps({"lks": "laravel_session=invalid_audit_probe"}).encode("utf-8"),
        )
        self.assertEqual(s_inv, 403)
        self.assertIn("no-store", h_inv.get("cache-control", "").lower())
        inv_obj = json.loads(b_inv)
        self.assertNotIn("url", inv_obj)
        self.assertNotIn("key", inv_obj)

        sec_hdrs = {
            k: h_inv[k]
            for k in ("cache-control", "content-type", "strict-transport-security", "x-content-type-options")
            if k in h_inv
        }
        self._log_fact(
            "YANDEX_NAVI_ACCESS",
            f"GET={s_get}({b_get.strip()}) | CRLF={s_crlf}({b_crlf.strip()}) | "
            f"invalid_cookie={s_inv}({b_inv.strip()}) | headers={json.dumps(sec_hdrs)}",
        )

    def test_11_github_latest_release_supply_chain(self):
        url = "https://api.github.com/repos/neckmnull/Lecturial-2/releases/latest"
        try:
            status, _hdrs, body = _http_call(
                url,
                method="GET",
                headers={
                    "Accept": "application/vnd.github+json",
                    "X-GitHub-Api-Version": "2022-11-28",
                    "User-Agent": "Lecturial-2/1.15.2 (SecurityAudit)",
                },
            )
        except (urllib.error.URLError, TimeoutError, socket.timeout) as exc:
            self.skipTest(f"GitHub API unreachable from host network: {exc}")

        if status in (403, 429):
            self._log_fact("GITHUB_LATEST_RELEASE", f"HTTP {status} rate-limited (gracefully skipped)")
            self.skipTest(f"GitHub API rate-limited (HTTP {status})")

        self.assertEqual(status, 200)
        rel = json.loads(body)
        self.assertFalse(rel.get("draft", False))
        self.assertFalse(rel.get("prerelease", False))
        tag = rel.get("tag_name", "")
        html_url = rel.get("html_url", "")
        self.assertTrue(html_url.startswith("https://github.com/neckmnull/Lecturial-2/releases/"))

        apk_assets = [
            a for a in rel.get("assets", [])
            if isinstance(a, dict) and str(a.get("name", "")).lower().endswith(".apk")
        ]
        self.assertTrue(len(apk_assets) >= 1, "No .apk asset found in latest GitHub release")
        apk = apk_assets[0]
        dl_url = str(apk.get("browser_download_url", ""))
        self.assertTrue(dl_url.startswith("https://github.com/neckmnull/Lecturial-2/releases/download/"))
        digest_raw = apk.get("digest")
        has_valid_sha256_digest = bool(
            isinstance(digest_raw, str) and re.fullmatch(r"sha256:[0-9a-f]{64}", digest_raw.strip().lower())
        )
        self._log_fact(
            "GITHUB_LATEST_RELEASE",
            f"HTTP 200 tag={tag} apk={apk.get('name')} size={apk.get('size')} "
            f"digest_present={has_valid_sha256_digest}",
        )

    def test_12_university_lks_and_schedule_tls_and_headers(self):
        targets = (
            ("lks.siriusuniversity.ru", "/login", "Mozilla/5.0 (Linux; Android) Lecturial/2"),
            ("schedule.siriusuniversity.ru", "/", "Lecturial/1.0 (Android; schedule client)"),
        )
        results: dict[str, object] = {}
        reachable_count = 0
        for host, path, ua in targets:
            try:
                info = _https_inspect_endpoint(host, path, ua, timeout=15)
                self.assertIn(info["tls"], ("TLSv1.2", "TLSv1.3"))
                results[f"{host}{path}"] = info
                reachable_count += 1
            except (OSError, http.client.HTTPException, ssl.SSLError) as exc:
                results[f"{host}{path}"] = f"UNREACHABLE ({type(exc).__name__}: {exc})"

        self._log_fact("UNIVERSITY_ENDPOINTS", json.dumps(results, ensure_ascii=False))
        if reachable_count == 0:
            self.skipTest("University endpoints unreachable from host network (likely geo-restricted)")


if __name__ == "__main__":
    unittest.main()
