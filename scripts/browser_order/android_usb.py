"""Resolve the opt-in lab on a physical phone or the dedicated emulator. No installs, permission changes, or saved device identifiers."""
import hashlib
from pathlib import Path
import re
import subprocess


APP = "org.hermesmobile.app.browserlab"
TEST = APP + ".test"
RUNNER = "androidx.test.runner.AndroidJUnitRunner"


def _require(condition, reason):
    if not condition:
        raise RuntimeError(reason)


def _read(args):
    # ADB diagnostics may contain serials, package paths or transport details.
    try:
        result = subprocess.run(args, stdin=subprocess.DEVNULL, capture_output=True, timeout=20, check=False)
        if result.returncode == 0 and not result.stderr:
            return result.stdout.decode("ascii").replace("\r\n", "\n").removesuffix("\n")
    except (OSError, subprocess.SubprocessError, UnicodeError):
        pass
    raise RuntimeError("Android lab query failed. Check the ADB connection and authorization.")


def _transport(server):
    reason = "Expected exactly one authorized physical USB target."
    # Windows ADB can omit usb:... metadata. Let -d perform the USB-only selection.
    serial = _read([*server, "-d", "get-serialno"])
    _require(re.fullmatch(r"[A-Za-z0-9_-]+", serial) and serial != "unknown"
             and not serial.startswith("emulator-"), reason)
    return _bind_transport(server, serial, reason, usb=True)


def _bind_transport(server, serial, reason, *, usb):
    lines = _read([*server, "devices", "-l"]).splitlines()
    _require(lines and lines[0].rstrip() == "List of devices attached", reason)
    selected = None
    transports = set()
    for line in lines[1:]:
        if not line.strip():
            continue
        fields = line.split()
        ids = [part.removeprefix("transport_id:") for part in fields if part.startswith("transport_id:")]
        _require(len(fields) >= 3 and len(ids) == 1 and re.fullmatch(r"[1-9][0-9]*", ids[0])
                 and ids[0] not in transports, reason)
        transports.add(ids[0])
        if fields[0] == serial:
            _require(selected is None and fields[1] == "device", reason)
            if not usb:
                _require(not any(f.startswith("usb:") for f in fields), reason)
            selected = ids[0]
        elif usb:
            # Allow unrelated simulators and network transports, never another plausible USB row.
            _require(not any(f.startswith("usb:") for f in fields)
                     and re.fullmatch(r"emulator-[0-9]+|.+:[0-9]+|.+\._adb-tls-connect\._tcp\.?", fields[0]), reason)
    _require(selected, reason)
    base = [*server, "-t", selected]
    _require(_read([*base, "get-serialno"]) == serial, reason)
    return base


def _local_digest(apk):
    path = Path(apk)
    try:
        if path.suffix.lower() == ".apk" and path.is_file() and path.stat().st_size:
            with path.open("rb") as stream:
                return hashlib.file_digest(stream, "sha256").hexdigest()
    except OSError:
        pass
    raise RuntimeError("Expected a readable nonempty local lab APK.")


def _verify_package(base, package, expected):
    # Only a single package-specific base APK on internal storage is supported.
    # This full match also limits the characters forwarded to the device shell.
    result = _read([*base, "shell", "pm", "path", package])
    match = re.fullmatch(r"package:(/data/app/(?:~~[A-Za-z0-9_-]+={0,2}/)?"
                         + re.escape(package) + r"-[A-Za-z0-9_-]+={0,2}/base\.apk)", result)
    _require(match, "Expected one installed lab base APK for each package.")
    path = match[1]
    checksum = _read([*base, "shell", "sha256sum", path])
    _require(re.fullmatch(expected + r"[ \t]+" + re.escape(path), checksum),
             "The installed lab APK differs from the supplied build.")


def _verify_runner(base):
    reason = "Expected only the isolated lab AndroidJUnitRunner and its matching target."
    relevant = []
    for line in _read([*base, "shell", "pm", "list", "instrumentation"]).splitlines():
        match = re.fullmatch(r"instrumentation:([^/\s]+)/(\S+) \(target=([^\s()]+)\)", line)
        _require(match, reason)
        if match[1] in (APP, TEST) or match[3] in (APP, TEST):
            relevant.append(match.groups())
    _require(relevant == [(TEST, RUNNER, APP)], reason)


def _digests(app_apk, test_apk):
    pair = _local_digest(app_apk), _local_digest(test_apk)
    _require(pair[0] != pair[1], "Expected distinct app and companion APKs.")
    return pair


def foreground_identity(transport, app_apk, test_apk):
    """Portable package fingerprints. Keep device, process and account identifiers local."""
    _require(transport in ("emulator", "usb"), "Unknown Android lab transport.")
    app, test = _digests(app_apk, test_apk)
    return dict(transport=transport, app_sha256=app, test_sha256=test)


def _lab_pair(base, app_digest, test_digest):
    _verify_package(base, APP, app_digest)
    _verify_package(base, TEST, test_digest)
    _verify_runner(base)
    return base, APP


def usb_target(adb, app_apk, test_apk):
    """Bind later calls to the validated transport. Supply preverified debug app and companion files."""
    digests = _digests(app_apk, test_apk)
    base = _transport([str(adb), "-P", "5037"])

    def prop(key):
        return _read([*base, "shell", "getprop", key])

    sdk = prop("ro.build.version.sdk")
    _require(re.fullmatch(r"[1-9][0-9]{1,2}", sdk) and int(sdk) >= 26
             and prop("ro.product.cpu.abi") == "arm64-v8a"
             and prop("ro.kernel.qemu") in ("", "0") and prop("ro.boot.qemu") in ("", "0"),
             "This trial requires a physical ARM64 device running Android 8 or newer.")
    return _lab_pair(base, *digests)


def emulator_lab_target(adb, app_apk, test_apk):
    """Rehearse with the same disposable pair on the named API 26 emulator only."""
    digests = _digests(app_apk, test_apk)
    server = [str(adb), "-P", "5038"]
    serial = "emulator-5590"
    reason = "Expected the dedicated API 26 browser lab emulator."
    base = _bind_transport(server, serial, reason, usb=False)
    _require(_read([*base, "shell", "getprop", "ro.kernel.qemu"]) == "1"
             and _read([*base, "shell", "getprop", "ro.build.version.sdk"]) == "26", reason)
    # The emulator console addresses the serial. Pin all shell operations to the original transport.
    response = _read([*server, "-s", serial, "emu", "avd", "name"])
    _require(re.fullmatch(r"sg_browser_gateway_api26\r?\nOK\r?", response)
             and _read([*base, "get-serialno"]) == serial, reason)
    return _lab_pair(base, *digests)
