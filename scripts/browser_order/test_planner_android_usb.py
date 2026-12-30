"""No device, ADB server or gateway is needed for USB lab selection tests."""
import hashlib
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from android_usb import APP, RUNNER, TEST, usb_target


SERVER = ["adb", "-P", "5037"]
BASE = SERVER + ["-t", "35"]
SERIAL = "synthetic-usb-id"
ROW = SERIAL + " device product:sample model:test transport_id:35"
RUN = f"instrumentation:{TEST}/{RUNNER} (target={APP})"
INSTRUMENTATION = ("shell", "pm", "list", "instrumentation")


class AndroidUsbTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.app = Path(folder.name) / "app-debug.apk"
        self.test = Path(folder.name) / "app-debug-androidTest.apk"
        self.app.write_bytes(b"synthetic app")
        self.test.write_bytes(b"synthetic companion")
        self.responses = {
            ("-d", "get-serialno"): SERIAL,
            ("devices", "-l"): "List of devices attached\r\n" + ROW + "\r\n",
            ("get-serialno",): SERIAL,
            ("shell", "getprop", "ro.build.version.sdk"): "37",
            ("shell", "getprop", "ro.product.cpu.abi"): "arm64-v8a",
            ("shell", "getprop", "ro.kernel.qemu"): "",
            ("shell", "getprop", "ro.boot.qemu"): "0",
            INSTRUMENTATION: "instrumentation:org.example.other.test/Runner (target=org.example.other)\n" + RUN,
        }
        for name, file, prefix in ((APP, self.app, "~~sample-01==/"), (TEST, self.test, "")):
            path = f"/data/app/{prefix}{name}-trial_01==/base.apk"
            self.responses[("shell", "pm", "path", name)] = "package:" + path
            digest = hashlib.sha256(file.read_bytes()).hexdigest()
            self.responses[("shell", "sha256sum", path)] = digest + "  " + path
        mock = patch("android_usb.subprocess.run", side_effect=self.answer)
        self.adb = mock.start()
        self.addCleanup(mock.stop)

    def answer(self, argv, *, stdin, capture_output, timeout, check):
        self.assertIs(stdin, subprocess.DEVNULL)
        self.assertTrue(capture_output)
        self.assertGreater(timeout, 0)
        self.assertFalse(check)
        self.assertEqual(SERVER, argv[:3])
        if argv[3] in ("devices", "-d"):
            query = tuple(argv[3:])
        else:
            self.assertEqual(BASE, argv[:5])
            query = tuple(argv[5:])
        reply = self.responses[query]  # no unlisted command, install or device write
        if isinstance(reply, Exception):
            raise reply
        if isinstance(reply, subprocess.CompletedProcess):
            return reply
        return subprocess.CompletedProcess(argv, 0, (reply + "\r\n").encode(), b"")

    def target(self):
        return usb_target("adb", self.app, self.test)

    def refused(self, query, *values):
        for i, value in enumerate(values):
            with self.subTest(query=query, invalid=i), patch.dict(self.responses, {query: value}):
                with self.assertRaises(RuntimeError) as exc:
                    self.target()
                self.assertNotIn(SERIAL, str(exc.exception))
                self.assertNotIn("/data/app/", str(exc.exception))
                self.assertIsNone(exc.exception.__context__)

    def test_valid_mixed_transports_are_bound_to_one_usb_device(self):
        self.responses[("devices", "-l")] += ("emulator-5590 device transport_id:11\n"
                                              "192.0.2.1:5555 device transport_id:89")
        self.assertEqual((BASE, "org.hermesmobile.app.browserlab"), self.target())
        self.assertEqual(len(self.responses), self.adb.call_count)
        self.responses[("shell", "getprop", "ro.build.version.sdk")] = "26"
        self.assertEqual((BASE, APP), self.target())

    def test_missing_multiple_offline_or_ambiguous_usb(self):
        header = "List of devices attached\n"
        self.refused(("-d", "get-serialno"), "unknown", "", "emulator-5554", SERIAL + "\nextra", "host:5555")
        self.refused(("devices", "-l"), "", ROW, header, header + ROW.replace("device", "unauthorized"),
                     header + ROW.replace("device", "offline"), header + ROW + "\nother device transport_id:2",
                     header + ROW + "\n" + ROW.replace(":35", ":36"), header + ROW.replace(":35", ":0"),
                     header + ROW + " transport_id:33", header + ROW.replace("transport_id:35", ""),
                     header + ROW + "\nemulator-5590 device transport_id:35",
                     header + ROW + "\nhost:5555 device usb:2 transport_id:13")
        self.refused(("get-serialno",), "different", "unknown")

    def test_physical_arm64_only(self):
        self.refused(("shell", "getprop", "ro.product.cpu.abi"), "x86_64", "armeabi-v7a", "")
        self.refused(("shell", "getprop", "ro.build.version.sdk"), "25", "3.7", "26\n26", "", "026")
        for key in ("ro.kernel.qemu", "ro.boot.qemu"):
            self.refused(("shell", "getprop", key), "1", "true", "error")

    def test_base_path_and_both_installed_digests_must_match_exactly(self):
        for package in APP, TEST:
            query = ("shell", "pm", "path", package)
            line = self.responses[query]
            self.refused(query, "", line + "\n" + line.replace("base.apk", "split.apk"),
                         line.replace(package, "another.app"), line.replace("base.apk", "../base.apk"),
                         line + "; true", line.replace("/data/app/", "/sdcard/"))
            checksum = ("shell", "sha256sum", line.removeprefix("package:"))
            value = self.responses[checksum]
            self.refused(checksum, "", value[1:], value + "\n" + value, value.replace("base.apk", "split.apk"))
        with self.assertRaises(RuntimeError):
            usb_target("adb", self.test, self.app)

    def test_wrong_or_multiple_instrumentation_is_rejected(self):
        self.refused(INSTRUMENTATION, "", RUN + "\n" + RUN, RUN.replace(RUNNER, "OtherRunner"),
                     RUN.replace(TEST, "other.test"), RUN.replace("target=" + APP, "target=org.example.other"),
                     RUN + "\n" + RUN.replace(TEST, "other.test"),
                     RUN + "\n" + RUN.replace("target=" + APP, "target=org.example.other"))

    def test_adb_failures_are_sanitized(self):
        for reply in (subprocess.CompletedProcess([], 1, SERIAL.encode(), SERIAL.encode()),
                      subprocess.CompletedProcess([], 0, SERIAL.encode(), SERIAL.encode()),
                      subprocess.CompletedProcess([], 0, b"\xff", b""),
                      subprocess.TimeoutExpired([SERIAL], timeout=20), OSError(SERIAL)):
            self.refused(("get-serialno",), reply)

    def test_missing_empty_or_reused_apk_stops_before_any_device_query(self):
        for apk in self.app, self.app.with_name("missing.apk"), self.app.parent:
            with self.assertRaises(RuntimeError):
                usb_target("adb", self.app, apk)
        self.test.write_bytes(b"")
        with self.assertRaises(RuntimeError):
            self.target()
        self.adb.assert_not_called()
