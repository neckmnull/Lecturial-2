"""Makes a tutor's entry for TutorAccess.kt from a personal code; the code itself stays out of the repository.

    python tools/tutor_code.py t1
    (asks for the code without echoing it, then prints the Kotlin entry to paste into TutorAccess.tutors)

The id (t1, t2, …) is what the tutor's phone remembers: removing the entry in a release closes their tutor mode.
Mirrors TutorAccess.check: PBKDF2-HMAC-SHA256, 210 000 iterations, random 16-byte salt, both masked with
SHA-256("Lecturial 2 / tutors").
"""
import getpass
import hashlib
import os
import sys


def entry(tutor_id: str, code: str, salt: bytes) -> str:
    if len(salt) != 16:
        raise ValueError("salt must be 16 bytes")
    mask = hashlib.sha256("Lecturial 2 / tutors".encode()).digest()
    digest = hashlib.pbkdf2_hmac("sha256", code.strip().encode("utf-8"), salt, 210_000, 32)
    masked_hash = bytes(b ^ mask[i] for i, b in enumerate(digest))
    masked_salt = bytes(b ^ mask[16 + i] for i, b in enumerate(salt))

    def kotlin(data: bytes) -> str:
        return "byteArrayOf(" + ", ".join(str(b - 256 if b > 127 else b) for b in data) + ")"

    return f'Tutor(\n    "{tutor_id}",\n    {kotlin(masked_hash)},\n    {kotlin(masked_salt)},\n),'


if __name__ == "__main__":
    if len(sys.argv) != 2 or not sys.argv[1].strip():
        sys.exit("usage: python tools/tutor_code.py <tutor id, e.g. t1>")
    code = getpass.getpass("Personal tutor code: ").strip()
    if len(code) < 8:
        sys.exit("Use at least 8 characters.")
    print(entry(sys.argv[1].strip(), code, os.urandom(16)))
