"""Adds a tutor on the server (Supabase): makes a random personal code and the line for the SQL editor.

    python -I tools/tutor_code.py t2

Prints the code (give it to the tutor; it is not saved anywhere) and an insert to run in the Supabase SQL editor.
Only a salted SHA-256 of the code reaches the server, where tutor_unlock (supabase/schema.sql) checks codes; the APK
holds neither. Running it again for the same id gives that tutor a new code; the old one stops working.

Close a tutor's mode (their phone leaves it on its next start):
    delete from lecturial_private.tutors where id = 't2';
"""
import hashlib
import re
import secrets
import sys

# No 0/o and 1/l/i, so the code survives being read out or retyped; 12 of 31 letters are about 59 bits.
ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"
CODE_LENGTH = 12


def new_code() -> str:
    return "".join(secrets.choice(ALPHABET) for _ in range(CODE_LENGTH))


def insert(tutor_id: str, code: str, salt: str) -> str:
    """The SQL for one tutor; mirrors tutor_unlock: sha256(salt || code), both as text, the salt 16 bytes in hex."""
    if not re.fullmatch(r"[a-z0-9_-]{1,32}", tutor_id):
        raise ValueError("tutor id: 1-32 of a-z, 0-9, _ and -")
    if not re.fullmatch(r"[0-9a-f]{32}", salt):
        raise ValueError("salt must be 16 bytes in lowercase hex")
    if not code or code != code.strip():
        raise ValueError("code must be non-empty without surrounding spaces")
    digest = hashlib.sha256((salt + code).encode("utf-8")).hexdigest()
    return (
        "insert into lecturial_private.tutors (id, salt, code_hash) "
        f"values ('{tutor_id}', '{salt}', '{digest}') "
        "on conflict (id) do update set salt = excluded.salt, code_hash = excluded.code_hash;"
    )


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("usage: python -I tools/tutor_code.py <tutor id, e.g. t2>")
    code = new_code()
    sql = insert(sys.argv[1].strip(), code, secrets.token_hex(16))
    print(f"Code for the tutor (shown once, not saved): {code}\n\nRun in the Supabase SQL editor:\n{sql}")
