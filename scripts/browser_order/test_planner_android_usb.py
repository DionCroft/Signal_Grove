"""No device, ADB server or gateway is needed for lab transport selection tests."""
import hashlib
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from android_usb import APP, RUNNER, TEST, emulator_lab_target, foreground_identity, usb_target
from audit_phone_steps import check_foreground


SERVER = ["adb", "-P", "5037"]
BASE = SERVER + ["-t", "35"]
SERIAL = "synthetic-usb-id"
ROW = SERIAL + " device product:sample model:test transport_id:35"
RUN = f"instrumentation:{TEST}/{RUNNER} (target={APP})"
INSTRUMENTATION = ("shell", "pm", "list", "instrumentation")


class ForegroundEvidence(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.app = Path(scratch.name) / "app.apk"
        self.test = Path(scratch.name) / "test.apk"
        self.app.write_bytes(b"fixture app")
        self.test.write_bytes(b"fixture test")
        self.emulator = foreground_identity("emulator", self.app, self.test)
        self.usb = foreground_identity("usb", self.app, self.test)
        self.report = dict(foreground_lab=self.emulator, physical_usb_lab=False,
                           android_process_restart_verified=False)

    def test_lab_transport_must_match_the_requested_trial(self):
        check_foreground({}, None)
        check_foreground(self.report, self.emulator)
        check_foreground(dict(self.report, foreground_lab=self.usb, physical_usb_lab=True), self.usb)
        for expected, changes in ((None, {}), (self.usb, {}), (self.emulator, dict(physical_usb_lab=True)),
                                  (self.emulator, dict(physical_usb_lab=0)), (self.emulator, dict(foreground_lab=None))):
            with self.assertRaises(AssertionError):
                check_foreground(dict(self.report, **changes), expected)
        with self.assertRaises(RuntimeError):
            foreground_identity("auto", self.app, self.test)

    def test_only_the_lost_acknowledgement_has_a_full_viewer_gap_with_restart(self):
        restart = dict(self.report, android_process_restart_verified=True,
                       disconnect_all={}, case="phone_ack_lost_after_commit")
        check_foreground(restart, self.emulator)
        for invalid in (dict(restart, case="deny"), dict(restart, android_process_restart_verified=False),
                        dict(restart, android_process_restart_verified=1),
                        dict(self.report, android_process_restart_verified=None)):
            with self.assertRaises(AssertionError):
                check_foreground(invalid, self.emulator)

    def test_wrong_files_or_an_unwitnessed_restart_are_not_a_match(self):
        for files in ((self.test, self.app), (self.app, self.test)):
            if files[0] == self.app:
                self.test.write_bytes(b"another build")
            with self.assertRaises(AssertionError):
                check_foreground(self.report, foreground_identity("emulator", *files))
        with self.assertRaises(AssertionError):
            check_foreground(dict(self.report, android_process_restart_verified=True), self.emulator)


class LabPairCase(unittest.TestCase):
    server = SERVER
    base = BASE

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
        self.assertEqual(self.server, argv[:3])
        if argv[3] in ("devices", "-d", "-s"):
            query = tuple(argv[3:])
        else:
            self.assertEqual(self.base, argv[:5])
            query = tuple(argv[5:])
        reply = self.responses[query]  # no unlisted command, install or device write
        if isinstance(reply, Exception):
            raise reply
        if isinstance(reply, subprocess.CompletedProcess):
            return reply
        return subprocess.CompletedProcess(argv, 0, (reply + "\r\n").encode(), b"")

    def refused(self, query, *values):
        for i, value in enumerate(values):
            with self.subTest(query=query, invalid=i), patch.dict(self.responses, {query: value}):
                with self.assertRaises(RuntimeError) as exc:
                    self.target()
                self.assertNotIn(SERIAL, str(exc.exception))
                self.assertNotIn("/data/app/", str(exc.exception))
                self.assertIsNone(exc.exception.__context__)


class AndroidUsbTest(LabPairCase):
    def target(self):
        return usb_target("adb", self.app, self.test)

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


class AndroidEmulatorLabTest(LabPairCase):
    server = ["adb", "-P", "5038"]
    base = server + ["-t", "11"]
    serial = "emulator-5590"
    row = serial + " device product:sample transport_id:11"
    console = ("-s", serial, "emu", "avd", "name")
    name = "sg_browser_gateway_api26"

    def setUp(self):
        super().setUp()
        del self.responses[("-d", "get-serialno")]
        self.responses.update({
            ("devices", "-l"): "List of devices attached\n" + ROW + "\n" + self.row,
            ("get-serialno",): self.serial,
            ("shell", "getprop", "ro.build.version.sdk"): "26",
            ("shell", "getprop", "ro.kernel.qemu"): "1",
            self.console: self.name + "\r\r\nOK\r",
        })

    def target(self):
        return emulator_lab_target("adb", self.app, self.test)

    def test_private_emulator_ignores_usb_and_binds_shell_to_validated_transport(self):
        for reply in self.name + "\nOK", self.name + "\r\r\nOK\r":
            with patch.dict(self.responses, {self.console: reply}):
                self.assertEqual((self.base, APP), self.target())
        for call in self.adb.call_args_list:
            self.assertNotIn("-d", call.args[0])
            if "shell" in call.args[0]:
                self.assertEqual(self.base, call.args[0][:5])

    def test_no_fallback_to_usb_other_emulator_or_ambiguous_transport(self):
        header = "List of devices attached\n"
        self.refused(("devices", "-l"), header + ROW, header + self.row.replace("5590", "5554"),
                     header + self.row + " usb:1", header + self.row + "\n" + ROW.replace(":35", ":11"),
                     header + self.row + "\n" + self.row.replace(":11", ":12"),
                     header + self.row.replace(" device ", " offline "))
        self.refused(("get-serialno",), SERIAL, "unknown", self.serial + "\nextra")
        self.refused(("shell", "getprop", "ro.kernel.qemu"), "0", "", "1\n1")
        self.refused(("shell", "getprop", "ro.build.version.sdk"), "27", "026", "37", "")
        self.refused(self.console, "other\nOK", self.name + "\nKO", self.name, self.name + "\nOK\nextra")

    def test_transport_replacement_during_console_query_stops_before_package_checks(self):
        def replaced(argv, **kwargs):
            result = self.answer(argv, **kwargs)
            if tuple(argv[3:]) == self.console:
                self.responses[("get-serialno",)] = SERIAL
            return result

        self.adb.side_effect = replaced
        with self.assertRaises(RuntimeError):
            self.target()
        self.assertFalse(any("pm" in call.args[0] for call in self.adb.call_args_list))

    def test_same_package_digest_and_runner_requirements_as_usb(self):
        for package in APP, TEST:
            query = ("shell", "pm", "path", package)
            line = self.responses[query]
            self.refused(query, line.replace(package, "org.hermesmobile.app.debug"), line + "\n" + line)
            path = line.removeprefix("package:")
            self.refused(("shell", "sha256sum", path), "0" * 64 + "  " + path)
        self.refused(INSTRUMENTATION, "", RUN.replace(RUNNER, "OtherRunner"), RUN + "\n" + RUN)
        with self.assertRaises(RuntimeError):
            emulator_lab_target("adb", self.test, self.app)
