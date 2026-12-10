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
ANDROID_TUTOR_SALT = bytes(range(16))
ANDROID_TUTOR_CODE = "not-a-real-code-42"
ANDROID_TUTOR_MASKED_HASH = [
    105, -66, -124, -107, 45, -15, 42, -101,
    -117, 113, 77, 108, -118, 22, 12, -67,
    -38, -73, -88, 7, -13, -105, 84, -93,
    41, 110, 116, -120, -94, -69, 1, 73,
]
ANDROID_TUTOR_MASKED_SALT = [
    120, 127, -39, -85, -5, -3, 104, 9,
    21, 92, -77, -28, -50, 66, 58, -69,
]

TUTOR_ENTRY_RE = re.compile(
    r'^Tutor\(\s*"(?P<id>[^"]+)",\s*'
    r'byteArrayOf\((?P<hash>[^)]+)\),\s*'
    r'byteArrayOf\((?P<salt>[^)]+)\),\s*'
    r'\),$'
)
TUTOR_MASK = hashlib.sha256(b"Lecturial 2 / tutors").digest()


def parse_tutor_entry(text: str):
    match = TUTOR_ENTRY_RE.fullmatch(text.strip())
    if match is None:
        raise AssertionError(f"Generated Tutor entry did not match expected Kotlin format:\n{text}")
    hash_ints = [int(v.strip()) for v in match.group("hash").split(",")]
    salt_ints = [int(v.strip()) for v in match.group("salt").split(",")]
    return match.group("id"), hash_ints, salt_ints


def signed_kotlin_bytes(values):
    for v in values:
        if not (-128 <= v <= 127):
            raise AssertionError(f"Byte literal out of signed Kotlin Byte range -128..127: {v}")
    return bytes(v & 0xFF for v in values)


def unmask_tutor(hash_ints, salt_ints):
    masked_hash = signed_kotlin_bytes(hash_ints)
    masked_salt = signed_kotlin_bytes(salt_ints)
    raw_hash = bytes(b ^ TUTOR_MASK[i] for i, b in enumerate(masked_hash))
    raw_salt = bytes(b ^ TUTOR_MASK[16 + i] for i, b in enumerate(masked_salt))
    return raw_hash, raw_salt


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
    def test_entry_format_unmasking_and_kotlin_fixture_cross_compatibility(self):
        # PBKDF2 test 1 of 3: verifies Kotlin output format, signed byte range, masking, and TutorAccessTest fixture.
        output = tutor_code.entry("fixture", ANDROID_TUTOR_CODE, ANDROID_TUTOR_SALT)
        tutor_id, hash_ints, salt_ints = parse_tutor_entry(output)

        self.assertEqual(tutor_id, "fixture")
        self.assertEqual(len(hash_ints), 32)
        self.assertEqual(len(salt_ints), 16)
        self.assertTrue(all(-128 <= v <= 127 for v in hash_ints))
        self.assertTrue(all(-128 <= v <= 127 for v in salt_ints))
        self.assertEqual(hash_ints, ANDROID_TUTOR_MASKED_HASH)
        self.assertEqual(salt_ints, ANDROID_TUTOR_MASKED_SALT)

        raw_hash, raw_salt = unmask_tutor(hash_ints, salt_ints)
        expected_hash = hashlib.pbkdf2_hmac("sha256", ANDROID_TUTOR_CODE.encode("utf-8"), ANDROID_TUTOR_SALT, 210_000, 32)
        self.assertEqual(raw_salt, ANDROID_TUTOR_SALT)
        self.assertEqual(raw_hash, expected_hash)
        # Masking must actually obscure both hash and salt.
        self.assertNotEqual(signed_kotlin_bytes(hash_ints), raw_hash)
        self.assertNotEqual(signed_kotlin_bytes(salt_ints), raw_salt)

    def test_entry_strips_surrounding_whitespace(self):
        # PBKDF2 test 2 of 3: surrounding spaces, tabs, and newlines produce the exact same fixture entry.
        padded_code = f"  \t {ANDROID_TUTOR_CODE} \r\n "
        output = tutor_code.entry("fixture", padded_code, ANDROID_TUTOR_SALT)
        tutor_id, hash_ints, salt_ints = parse_tutor_entry(output)

        self.assertEqual(tutor_id, "fixture")
        self.assertEqual(hash_ints, ANDROID_TUTOR_MASKED_HASH)
        self.assertEqual(salt_ints, ANDROID_TUTOR_MASKED_SALT)

    def test_entry_unicode_password_support(self):
        # PBKDF2 test 3 of 3: Cyrillic, accented Latin, and non-BMP emoji encoded as UTF-8 after stripping.
        salt = bytes([0x00, 0x01, 0x7F, 0x80, 0x81, 0xFE, 0xFF, 0x10, 0x20, 0x30, 0x90, 0xA0, 0xB0, 0xC0, 0xD0, 0xE0])
        code = "  пароль-é-2026-🔑\n"
        output = tutor_code.entry("t_unicode", code, salt)
        tutor_id, hash_ints, salt_ints = parse_tutor_entry(output)

        self.assertEqual(tutor_id, "t_unicode")
        self.assertEqual(len(hash_ints), 32)
        self.assertEqual(len(salt_ints), 16)
        self.assertTrue(all(-128 <= v <= 127 for v in hash_ints + salt_ints))

        raw_hash, raw_salt = unmask_tutor(hash_ints, salt_ints)
        expected_hash = hashlib.pbkdf2_hmac("sha256", code.strip().encode("utf-8"), salt, 210_000, 32)
        self.assertEqual(raw_salt, salt)
        self.assertEqual(raw_hash, expected_hash)

    def test_signed_byte_boundaries_mask_slice_and_pbkdf2_parameters(self):
        # Fast deterministic test (mocked PBKDF2) exercising exact signed Byte boundaries: 0, 1, 127, -128, -127, -2, -1.
        target_masked_hash_unsigned = bytes(
            [0, 1, 127, 128, 129, 254, 255] + [i * 7 & 0xFF for i in range(25)]
        )
        target_masked_salt_unsigned = bytes(
            [0, 127, 128, 255, 1, 126, 129, 254, 64, 192, 10, 240, 33, 200, 55, 180]
        )
        fake_digest = bytes(b ^ TUTOR_MASK[i] for i, b in enumerate(target_masked_hash_unsigned))
        crafted_salt = bytes(b ^ TUTOR_MASK[16 + i] for i, b in enumerate(target_masked_salt_unsigned))

        with patch.object(tutor_code.hashlib, "pbkdf2_hmac", return_value=fake_digest) as pbkdf2:
            output = tutor_code.entry("t_edge", "  keep inner spaces \t", crafted_salt)

        pbkdf2.assert_called_once_with("sha256", b"keep inner spaces", crafted_salt, 210_000, 32)
        tutor_id, hash_ints, salt_ints = parse_tutor_entry(output)
        self.assertEqual(tutor_id, "t_edge")
        self.assertEqual(hash_ints[:7], [0, 1, 127, -128, -127, -2, -1])
        self.assertEqual(salt_ints[:4], [0, 127, -128, -1])

        raw_hash, raw_salt = unmask_tutor(hash_ints, salt_ints)
        self.assertEqual(raw_hash, fake_digest)
        self.assertEqual(raw_salt, crafted_salt)
        # Confirm salt uses mask[16:32], not mask[0:16].
        wrong_unmasked_salt = bytes(b ^ TUTOR_MASK[i] for i, b in enumerate(signed_kotlin_bytes(salt_ints)))
        self.assertNotEqual(wrong_unmasked_salt, crafted_salt)


if __name__ == "__main__":
    unittest.main()
