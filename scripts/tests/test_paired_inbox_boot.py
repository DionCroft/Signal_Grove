"""No real devices. Pin the opt-in reboot and exact-emulator guards."""
from contextlib import redirect_stdout
from io import StringIO
import subprocess
import unittest
from unittest.mock import patch

from scripts import paired_inbox as inbox


class InboxBootTest(unittest.TestCase):
    def setUp(self):
        self.properties = {
            ("emu", "avd", "name"): "Synthetic",
            ("shell", "getprop", "ro.hardware"): "ranchu",
            ("shell", "getprop", "ro.build.version.sdk"): "26",
            ("shell", "getprop", "sys.boot_completed"): "1",
            ("shell", "pm", "list", "instrumentation"):
                f"instrumentation:{inbox.RUNNER} (target={inbox.PACKAGE})",
            ("shell", "dumpsys", "user"): "State: RUNNING_UNLOCKED",
        }
        self.reboots = 0
        self.boots = iter(["3", "3", "4"])

        def call(_device, *args):
            if args == ("shell", "settings", "get", "global", "boot_count"):
                return next(self.boots)
            if args == ("reboot",):
                self.reboots += 1
                return ""
            return self.properties[args]

        mock = patch.object(inbox.Emulator, "call", call)
        mock.start()
        self.addCleanup(mock.stop)
        self.device = inbox.Emulator("adb", "emulator-5554", "Synthetic", 26)

    def test_non_emulator_or_changed_target_never_reboots(self):
        with self.assertRaises(RuntimeError):
            inbox.Emulator("adb", "physical-device", "Synthetic", 26)
        self.properties[("emu", "avd", "name")] = "Different"
        with self.assertRaises(RuntimeError):
            self.device.restart()
        self.assertEqual(0, self.reboots)

    @patch.object(inbox.time, "sleep")
    def test_same_counter_is_not_a_restart_and_reboot_is_not_repeated(self, sleep):
        self.device.cursor = "committed"
        self.device.last_pid = 123
        with redirect_stdout(StringIO()):
            self.device.restart()
        self.assertEqual(2, sleep.call_count)
        self.assertEqual(1, self.reboots)
        self.assertEqual("committed", self.device.cursor)
        self.assertIsNone(self.device.last_pid)

    def test_lost_ack_is_not_retried(self):
        real = self.device.call

        def lost(*args):
            if args == ("reboot",):
                real(*args)
                raise subprocess.TimeoutExpired("synthetic reboot", 20)
            return real(*args)

        with patch.object(self.device, "call", lost), self.assertRaises(subprocess.TimeoutExpired):
            self.device.restart()
        self.assertEqual(1, self.reboots)
