"""Check the signed release APK before publication (stdlib only)."""

import argparse
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

# Public release certificate; debug and replacement signing keys must fail.
RELEASE_CERT_SHA256 = "01dcdc24591d5a269f64a453ac03a6ac7775e302abdd8efdf7c46707d2e3ae3f"
ANDROID = "{http://schemas.android.com/apk/res/android}"
# New permissions and exported components must be reviewed and added on purpose.
# These are from app and navigator source manifests, with library additions below.
ALLOWED_PERMISSIONS = {
    "android.permission.INTERNET",
    "android.permission.READ_CALENDAR",
    "android.permission.WRITE_CALENDAR",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.POST_PROMOTED_NOTIFICATIONS",
    "android.permission.SCHEDULE_EXACT_ALARM",
    "android.permission.RECEIVE_BOOT_COMPLETED",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
    "android.permission.REQUEST_INSTALL_PACKAGES",
    "android.permission.BLUETOOTH",
    "android.permission.BLUETOOTH_ADMIN",
    "android.permission.BLUETOOTH_SCAN",
    "android.permission.BLUETOOTH_ADVERTISE",
    "android.permission.BLUETOOTH_CONNECT",
    "android.permission.ACCESS_BACKGROUND_LOCATION",
    "android.permission.ACCESS_WIFI_STATE",
    "android.permission.CHANGE_WIFI_STATE",
    "android.permission.ACCESS_FINE_LOCATION",
    "android.permission.ACCESS_COARSE_LOCATION",
    "android.permission.NEARBY_WIFI_DEVICES",
    # AndroidX Core protects its dynamic receivers with this application permission.
    "com.rassvet.lecturial2.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
}
ALLOWED_EXPORTED_COMPONENTS = {
    "com.rassvet.lecturial.MainActivity",
    "com.rassvet.lecturial.ui.OutlookAuthActivity",
    "com.rassvet.lecturial.notify.BootCompletedReceiver",
    # AndroidX Profile Installer; the merged release entry is documented in SECURITY.md.
    "androidx.profileinstaller.ProfileInstallReceiver",
}
BUILDING_FILES = {"places.json", "meta.json", "wifi.json", "pack.bin"}
SECRET_FILES = {"sect.txt", "local.properties", "keystore.properties"}
SECRET_SUFFIXES = (".jks", ".keystore", ".p12", ".pem", ".key")
SECRET_PATTERNS = (b"sb_secret_", b"service_role", b"-----BEGIN", b"PRIVATE KEY")


def find_apksigner():
    candidates = []
    for variable in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if not os.environ.get(variable):
            continue
        directory = Path(os.environ[variable]) / "build-tools"
        if not directory.is_dir():
            continue
        for version in directory.iterdir():
            match = re.fullmatch(r"(\d+)\.(\d+)\.(\d+)(?:[- ](.+))?", version.name)
            signer = version / ("apksigner.bat" if os.name == "nt" else "apksigner")
            if match and signer.is_file():
                key = tuple(map(int, match.group(1, 2, 3))) + (match[4] is None,)
                preview = tuple(int(n) for n in re.findall(r"\d+", match[4] or ""))
                candidates.append((key + (preview,), signer))
    return max(candidates, key=lambda item: item[0])[1] if candidates else None


def check_signature(apk, signer):
    if signer is None:
        return ["signature: apksigner not found"]
    command = [str(signer), "verify", "--verbose", "--print-certs", str(apk)]
    # A Python stand-in lets tests exercise the same subprocess path without an SDK.
    if Path(signer).suffix.lower() == ".py":
        command = [sys.executable, "-I"] + command
    try:
        result = subprocess.run(command, capture_output=True, text=True, errors="replace")
    except OSError:
        return ["signature: could not run apksigner"]
    failures = []
    if result.returncode:
        failures.append("signature: apksigner verification failed")
    lines = {line.strip() for line in result.stdout.splitlines()}
    for scheme in (2, 3):
        if f"Verified using v{scheme} scheme (APK Signature Scheme v{scheme}): true" not in lines:
            failures.append(f"signature: v{scheme} verification required")
    counts = re.findall(r"^Number of signers: (\d+)\s*$", result.stdout, re.MULTILINE)
    digests = re.findall(r"^Signer #(\d+) certificate SHA-256 digest: ([0-9a-fA-F]+)\s*$",
                         result.stdout, re.MULTILINE)
    if counts != ["1"] or len(digests) != 1 or digests[0][0] != "1":
        failures.append("signature: exactly one signer required")
    if len(digests) != 1 or digests[0][1].lower() != RELEASE_CERT_SHA256:
        failures.append("signature: release certificate SHA-256 mismatch")
    return failures


def check_entries(apk):
    failures = []
    try:
        with zipfile.ZipFile(apk) as archive:
            for entry in archive.infolist():
                name = entry.filename
                # Escape control characters so every failure stays on one line.
                label = ascii(name)
                filename = PurePosixPath(name).name
                if name.startswith(("assets/map/", "assets/radio/")) or filename in BUILDING_FILES:
                    failures.append(f"APK entry {label}: building data forbidden")
                if filename in SECRET_FILES or filename.endswith(SECRET_SUFFIXES):
                    failures.append(f"APK entry {label}: secret or signing file forbidden")
                found = set()
                with archive.open(entry) as stream:
                    tail = b""
                    while chunk := stream.read(1024 * 1024):
                        data = tail + chunk
                        found.update(pattern for pattern in SECRET_PATTERNS if pattern in data)
                        tail = data[-max(map(len, SECRET_PATTERNS)):]
                for pattern in SECRET_PATTERNS:
                    if pattern in found:
                        failures.append(f"APK entry {label}: forbidden pattern {pattern.decode('ascii')}")
    except (OSError, ValueError, zipfile.BadZipFile, RuntimeError, NotImplementedError):
        failures.append("APK: could not read all ZIP entries")
    return failures


def component_name(name, package):
    if name.startswith("."):
        return package + name
    return name if "." in name else package + "." + name


def check_manifest(path):
    try:
        root = ET.parse(path).getroot()
    except (OSError, ET.ParseError):
        return ["manifest: could not read text XML"]
    failures = []
    application = root.find("application")
    if root.tag != "manifest" or application is None:
        return ["manifest: application missing"]
    for attribute, forbidden in (("debuggable", "true"), ("usesCleartextTraffic", "true")):
        if application.get(ANDROID + attribute) == forbidden:
            failures.append(f"manifest: android:{attribute} must not be true")
    if application.get(ANDROID + "allowBackup") != "false":
        failures.append("manifest: android:allowBackup must be false")
    for permission in root:
        if permission.tag in ("uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m"):
            name = permission.get(ANDROID + "name", "")
            if name not in ALLOWED_PERMISSIONS:
                failures.append(f"manifest: permission {ascii(name)} is not allowed")
    for component in application:
        if component.tag in ("activity", "activity-alias", "service", "receiver", "provider"):
            if component.get(ANDROID + "exported") == "true":
                name = component_name(component.get(ANDROID + "name", ""), root.get("package", ""))
                if name not in ALLOWED_EXPORTED_COMPONENTS:
                    failures.append(f"manifest: exported component {ascii(name)} is not allowed")
    return failures


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--apksigner", type=Path)
    parser.add_argument("--manifest", type=Path)
    args = parser.parse_args(argv)
    try:
        signer = args.apksigner if args.apksigner is not None else find_apksigner()
    except OSError:
        signer = None
    failures = check_signature(args.apk, signer) + check_entries(args.apk)
    if args.manifest is not None:
        failures.extend(check_manifest(args.manifest))
    else:
        print("manifest: not checked")
    for failure in failures:
        print(failure)
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
