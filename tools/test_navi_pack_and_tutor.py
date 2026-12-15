"""Offline unit and security tests: python -I tools/test_navi_pack_and_tutor.py."""
import base64
import hashlib
import io
from pathlib import Path
import re
import secrets
import sys
import tempfile
import unittest
from unittest.mock import MagicMock, patch
import zipfile

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

# Isolated Python does not put the script directory on sys.path.
sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import navi_pack
import tutor_code


# Cross-compatibility fixture from app/src/test/.../NavigatorPackTest.kt
ANDROID_NAVI_KEY_B64 = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
ANDROID_NAVI_BLOB_B64 = "ZGVmZ2hpamtsbW5vJH69EgybP/9SQjGJrAxKjSOhbSr/CYAGcKgeC04J97frKDDulaOWsA=="
ANDROID_NAVI_PLAINTEXT = b"lecturial navi pack test"

# Cross-compatibility fixture from app/src/test/.../TutorAccessTest.kt
class NaviPackEncryptTests(unittest.TestCase):
    def test_encrypt_layout_and_roundtrip(self):
        self.assertEqual(navi_pack.AAD, b"lecturial-navi-pack-v1")
        key = secrets.token_bytes(32)
        for plaintext in (b"", b"zip", b"hello building map", bytes(range(256)) * 16):
            with self.subTest(length=len(plaintext)):
                blob = navi_pack.encrypt(key, plaintext)
                # 12-byte nonce + ciphertext (len == plaintext) + 16-byte GCM tag
                self.assertEqual(len(blob), 12 + len(plaintext) + 16)
                decrypted = AESGCM(key).decrypt(blob[:12], blob[12:], b"lecturial-navi-pack-v1")
                self.assertEqual(decrypted, plaintext)

    def test_encrypt_uses_unique_nonces_for_identical_plaintext(self):
        key = secrets.token_bytes(32)
        plaintext = b"identical navigator pack payload"
        blobs = [navi_pack.encrypt(key, plaintext) for _ in range(5)]
        nonces = [b[:12] for b in blobs]
        ciphertexts = [b[12:] for b in blobs]
        self.assertEqual(len(set(nonces)), len(blobs))
        self.assertEqual(len(set(ciphertexts)), len(blobs))
        for blob in blobs:
            self.assertEqual(AESGCM(key).decrypt(blob[:12], blob[12:], navi_pack.AAD), plaintext)

    def test_bit_flips_in_nonce_ciphertext_or_tag_raise_invalid_tag(self):
        key = secrets.token_bytes(32)
        plaintext = b"authenticated navigator map contents"
        blob = navi_pack.encrypt(key, plaintext)
        positions = {
            "nonce_first": 0,
            "nonce_last": 11,
            "ciphertext_first": 12,
            "ciphertext_middle": 12 + len(plaintext) // 2,
            "ciphertext_last": 12 + len(plaintext) - 1,
            "tag_first": len(blob) - 16,
            "tag_last": len(blob) - 1,
        }
        for label, idx in positions.items():
            with self.subTest(region=label, idx=idx):
                mutated = bytearray(blob)
                mutated[idx] ^= 0x01
                with self.assertRaises(InvalidTag):
                    AESGCM(key).decrypt(bytes(mutated[:12]), bytes(mutated[12:]), navi_pack.AAD)
        with self.subTest(region="truncated_tag"):
            with self.assertRaises(InvalidTag):
                AESGCM(key).decrypt(blob[:12], blob[12:-1], navi_pack.AAD)

    def test_wrong_aad_or_wrong_key_raises_invalid_tag(self):
        key = secrets.token_bytes(32)
        blob = navi_pack.encrypt(key, b"protected pack data")
        for bad_aad in (b"", b"wrong", b"lecturial-navi-pack-v2", b"lecturial-navi-pack-v1\x00", None):
            with self.subTest(aad=bad_aad):
                with self.assertRaises(InvalidTag):
                    AESGCM(key).decrypt(blob[:12], blob[12:], bad_aad)

        flipped_key = bytearray(key)
        flipped_key[0] ^= 0x01
        for bad_key in (bytes([7] * 32), bytes(flipped_key)):
            with self.subTest(bad_key_prefix=bad_key[:4].hex()):
                with self.assertRaises(InvalidTag):
                    AESGCM(bad_key).decrypt(blob[:12], blob[12:], navi_pack.AAD)

    def test_invalid_key_length_rejected(self):
        for bad_len in (0, 15, 31, 33):
            with self.subTest(key_len=bad_len):
                with self.assertRaises(ValueError):
                    navi_pack.encrypt(b"\x00" * bad_len, b"data")

    def test_cross_compatibility_with_android_navigator_pack_fixture(self):
        key = base64.b64decode(ANDROID_NAVI_KEY_B64)
        blob = base64.b64decode(ANDROID_NAVI_BLOB_B64)
        self.assertEqual(key, bytes(range(32)))
        self.assertEqual(len(blob), 12 + len(ANDROID_NAVI_PLAINTEXT) + 16)

        # Decrypt the Android test fixture with navi_pack's AAD.
        self.assertEqual(AESGCM(key).decrypt(blob[:12], blob[12:], navi_pack.AAD), ANDROID_NAVI_PLAINTEXT)

        # Re-encrypt using the fixture's nonce and confirm exact byte-for-byte identity.
        with patch.object(navi_pack.secrets, "token_bytes", return_value=blob[:12]) as tok:
            reproduced = navi_pack.encrypt(key, ANDROID_NAVI_PLAINTEXT)
        tok.assert_called_once_with(12)
        self.assertEqual(reproduced, blob)

        # Mirror NavigatorPackTest's negative checks: wrong key and byte-20 mutation.
        with self.assertRaises(InvalidTag):
            AESGCM(bytes([7] * 32)).decrypt(blob[:12], blob[12:], navi_pack.AAD)
        broken = bytearray(blob)
        broken[20] = (broken[20] + 1) & 0xFF
        with self.assertRaises(InvalidTag):
            AESGCM(key).decrypt(bytes(broken[:12]), bytes(broken[12:]), navi_pack.AAD)

    def test_selftest_passes(self):
        self.assertIsNone(navi_pack.selftest())


class NaviPackZipTests(unittest.TestCase):
    def test_pack_zip_order_and_strict_exclusion_of_backup_and_temp_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            assets = Path(tmp)
            (assets / "map").mkdir()
            (assets / "radio").mkdir()
            (assets / "other").mkdir()

            included = {
                "map/building.json": b'{"floors":[1,2]}',
                "map/meta.json": b'{"version":1}',
                "map/floor2.u16": b"\x02\x00" * 64,
                "map/floor1.u16": b"\x01\x00" * 64,
                "radio/ble.json": b'{"beacons":[]}',
                "radio/wifi.json": b'{"bssids":["aa:bb"]}',
                "radio/grid.u16": b"\x03\x00" * 32,
            }
            excluded = {
                "radio/wifi.json.prev": b"OWNER_ROLLBACK_SECRET_NEVER_LEAK",
                "radio/.wifi.json.abc123.tmp": b"OWNER_ATOMIC_TMP_NEVER_LEAK",
                "radio/.wifi.json.prev.xyz789.tmp": b"OWNER_PREV_TMP_NEVER_LEAK",
                "map/wifi.json.prev": b"MAP_ROLLBACK_NEVER_LEAK",
                "map/.wifi.json.deadbeef.tmp": b"MAP_ATOMIC_TMP_NEVER_LEAK",
                "secret.txt": b"TOP_LEVEL_NEVER_LEAK",
                "other/leak.json": b"OTHER_DIR_NEVER_LEAK",
            }
            for rel, content in {**included, **excluded}.items():
                (assets / rel).write_bytes(content)

            with patch.object(navi_pack, "ASSETS", str(assets)):
                raw_zip = navi_pack.pack_zip()

            with zipfile.ZipFile(io.BytesIO(raw_zip), "r") as z:
                self.assertIsNone(z.testzip())
                names = z.namelist()

                expected_order = [
                    "map/building.json",
                    "map/meta.json",
                    "radio/ble.json",
                    "radio/wifi.json",
                    "map/floor1.u16",
                    "map/floor2.u16",
                    "radio/grid.u16",
                ]
                self.assertEqual(names, expected_order)

                # Every .u16 navigation grid must come strictly after all non-.u16 files.
                first_u16 = next(i for i, n in enumerate(names) if n.endswith(".u16"))
                self.assertTrue(all(not n.endswith(".u16") for n in names[:first_u16]))
                self.assertTrue(all(n.endswith(".u16") for n in names[first_u16:]))

                # Excluded rollback/temp/outside files must never enter the archive.
                for forbidden in excluded:
                    self.assertNotIn(forbidden, names)
                for info in z.infolist():
                    self.assertEqual(info.compress_type, zipfile.ZIP_DEFLATED)
                    self.assertEqual(z.read(info.filename), included[info.filename])

    def test_pack_zip_then_encrypt_roundtrip(self):
        with tempfile.TemporaryDirectory() as tmp:
            assets = Path(tmp)
            (assets / "map").mkdir()
            (assets / "radio").mkdir()
            (assets / "map/plan.json").write_bytes(b'{"ok":true}')
            (assets / "map/nav.u16").write_bytes(b"\xff\x00" * 16)
            (assets / "radio/wifi.json").write_bytes(b'{"points":[]}')
            (assets / "radio/wifi.json.prev").write_bytes(b"rollback")
            (assets / "radio/.wifi.json.9999.tmp").write_bytes(b"temp")

            with patch.object(navi_pack, "ASSETS", str(assets)):
                packed = navi_pack.pack_zip()

            key = secrets.token_bytes(32)
            blob = navi_pack.encrypt(key, packed)
            decrypted = AESGCM(key).decrypt(blob[:12], blob[12:], navi_pack.AAD)
            self.assertEqual(decrypted, packed)
            with zipfile.ZipFile(io.BytesIO(decrypted), "r") as z:
                self.assertEqual(z.namelist(), ["map/plan.json", "radio/wifi.json", "map/nav.u16"])


class NaviPackLocalSecretTests(unittest.TestCase):
    def test_creates_once_and_reuses_without_calling_make_again(self):
        with tempfile.TemporaryDirectory() as tmp:
            make_first = MagicMock(return_value="first-generated-secret")
            make_second = MagicMock(side_effect=AssertionError("make() must not be called when secret exists"))
            with patch.object(navi_pack, "KEYSTORE", tmp):
                created = navi_pack.local_secret("navi-pack.key", make_first)
                reused = navi_pack.local_secret("navi-pack.key", make_second)

            self.assertEqual(created, "first-generated-secret")
            self.assertEqual(reused, "first-generated-secret")
            make_first.assert_called_once_with()
            make_second.assert_not_called()
            self.assertEqual((Path(tmp) / "navi-pack.key").read_text(encoding="ascii"), "first-generated-secret")

    def test_strips_trailing_newline_and_whitespace(self):
        with tempfile.TemporaryDirectory() as tmp:
            preexisting = Path(tmp) / "existing.key"
            preexisting.write_text(" \t existing-secret-value \r\n\n", encoding="ascii")

            make_fresh = MagicMock(return_value="  fresh-secret-value\r\n")
            make_unused = MagicMock(side_effect=AssertionError("must not overwrite existing secret"))
            with patch.object(navi_pack, "KEYSTORE", tmp):
                self.assertEqual(navi_pack.local_secret("existing.key", make_unused), "existing-secret-value")
                self.assertEqual(navi_pack.local_secret("fresh.key", make_fresh), "fresh-secret-value")
                self.assertEqual(navi_pack.local_secret("fresh.key", make_unused), "fresh-secret-value")

            make_fresh.assert_called_once_with()
            make_unused.assert_not_called()

    def test_dry_run_main_uses_local_secrets_and_never_touches_network(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            assets = root / "assets"
            keystore = root / "keystore"
            (assets / "map").mkdir(parents=True)
            (assets / "radio").mkdir(parents=True)
            keystore.mkdir()
            (assets / "map/a.json").write_bytes(b"{}")
            (assets / "radio/wifi.json").write_bytes(b"{}")

            buf = io.StringIO()
            with (
                patch.object(navi_pack, "ASSETS", str(assets)),
                patch.object(navi_pack, "KEYSTORE", str(keystore)),
                patch.object(navi_pack.urllib.request, "urlopen") as urlopen,
                patch.object(sys, "argv", ["navi_pack.py", "--dry-run"]),
                patch("sys.stdout", buf),
            ):
                navi_pack.main()

            urlopen.assert_not_called()
            key_raw = base64.b64decode((keystore / "navi-pack.key").read_text(encoding="ascii").strip())
            name_raw = (keystore / "navi-pack.name").read_text(encoding="ascii").strip()
            self.assertEqual(len(key_raw), 32)
            self.assertRegex(name_raw, r"^[0-9a-f]{32}$")
            self.assertIn("sha256 ", buf.getvalue())


class TutorCodeTests(unittest.TestCase):
    """tools/tutor_code.py must hash exactly as tutor_unlock in supabase/schema.sql: sha256(salt || code) in hex."""

    def test_insert_hashes_like_the_server_and_upserts(self):
        salt = "00112233445566778899aabbccddeeff"
        sql = tutor_code.insert("t2", "abc", salt)
        digest = hashlib.sha256((salt + "abc").encode("utf-8")).hexdigest()
        self.assertEqual(
            sql,
            "insert into lecturial_private.tutors (id, salt, code_hash) "
            f"values ('t2', '{salt}', '{digest}') "
            "on conflict (id) do update set salt = excluded.salt, code_hash = excluded.code_hash;",
        )
        self.assertNotIn("abc'", sql)

    def test_codes_are_random_and_unambiguous(self):
        codes = {tutor_code.new_code() for _ in range(200)}
        self.assertEqual(len(codes), 200)
        for code in codes:
            self.assertEqual(len(code), 12)
            self.assertTrue(set(code) <= set(tutor_code.ALPHABET))
            self.assertFalse(set(code) & set("01ilo"))

    def test_rejects_what_could_break_the_sql_or_the_check(self):
        good_salt = "0" * 32
        for bad_id in ["", "T1", "t1'; drop table x; --", "a" * 33, "t 1"]:
            with self.assertRaises(ValueError):
                tutor_code.insert(bad_id, "abc", good_salt)
        for bad_salt in ["0" * 31, "0" * 33, "G" * 32, "A" * 32]:
            with self.assertRaises(ValueError):
                tutor_code.insert("t1", "abc", bad_salt)
        for bad_code in ["", " abc", "abc "]:
            with self.assertRaises(ValueError):
                tutor_code.insert("t1", bad_code, good_salt)

    def test_schema_matches_the_tool(self):
        schema = (Path(__file__).resolve().parent.parent / "supabase" / "schema.sql").read_text(encoding="utf-8")
        self.assertIn("encode(sha256(convert_to(t.salt || p_code, 'UTF8')), 'hex')", schema)
        self.assertIn("revoke all on lecturial_private.tutors, lecturial_private.tutor_failures from public, anon, authenticated;", schema)
        self.assertIn("raise exception 'too many attempts'", schema)


if __name__ == "__main__":
    unittest.main()
