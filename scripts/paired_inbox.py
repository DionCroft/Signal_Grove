"""Exercise durable private delivery on two disposable, preinstalled debug emulators.

No network listener, app credentials or APK installation. The host owns one
synthetic account and relays transcript frames and an exact read via ADB.
Use --run-paired-inbox only on dedicated test AVDs. It force-stops the debug
app on the second emulator while the first page is committed and Room is open.
With --reboot-between-pages, both named test AVDs also restart before recovery.
This option is for disposable emulators with no screen credential.
"""

import argparse
import base64
import json
import re
import subprocess
import threading
import time
import uuid

PACKAGE = "org.hermesmobile.app.debug"
RUNNER = PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"
TEST = "org.hermesmobile.app.MessengerCrossDeviceInboxTest"
IDS = [str(i) * 64 for i in (1, 2, 3)]
STATUS = "INSTRUMENTATION_STATUS: pairedInbox="


def require(ok, error):
    if not ok:
        raise RuntimeError(error)


class Store:
    """A tiny transcript authority. The two clients retain independent cursors."""

    def __init__(self):
        self.rows = []
        self.receipt = None

    def publish(self):
        require(not self.rows, "delivery already published")
        self.rows = [
            dict(row_kind="message", row_id=index, role="user", display_kind="internal_notification",
                 text="Same synthetic note", delivery=dict(kind="private", id=delivery_id))
            for index, delivery_id in enumerate(IDS, 1)
        ]

    def read(self, request):
        require(len(self.rows) == 3 and self.receipt is None, "unexpected read")
        expected = dict(session_id="chat", instance_id="runtime", authority_epoch=7, delivery_id=IDS[1], row_id=2)
        require(request == expected, "wrong read identity")
        self.receipt = dict(expected, read=True)

    @staticmethod
    def frame(requested, cursor, rows=(), reads=()):
        return dict(requested=requested, result=dict(session_id="chat", rows=rows, delivery_reads=reads,
                                                     reset=False, next_cursor=cursor))

    def page(self, cursor):
        if cursor is None or not self.rows:
            return self.frame(cursor, "start")
        if cursor == "start":
            return self.frame(cursor, "middle", self.rows[:2], [IDS[1]] if self.receipt else [])
        if cursor == "middle":
            # The second row deliberately overlaps, including after a cold restart.
            return self.frame(cursor, "tail", self.rows[1:], [IDS[1]] if self.receipt else [])
        if cursor == "tail" and self.receipt:
            return self.frame(cursor, "updated", reads=[IDS[1]])
        require(cursor in ("tail", "updated"), "unknown cursor")
        return self.frame(cursor, cursor)


class Emulator:
    def __init__(self, adb, serial, expected_avd, sdk):
        require(re.fullmatch(r"emulator-\d+", serial), "emulator serial required")
        self.prefix = [adb, "-s", serial]
        self.avd = expected_avd
        self.sdk = sdk
        self.cursor = None
        self.last_pid = None
        require(self.call("emu", "avd", "name").splitlines()[0] == expected_avd, "wrong AVD")
        require(self.call("shell", "getprop", "ro.hardware") in {"ranchu", "goldfish"}, "not an emulator")
        require(self.call("shell", "getprop", "ro.build.version.sdk") == str(sdk), "wrong API")
        require(self.call("shell", "getprop", "sys.boot_completed") == "1", "AVD not booted")
        require("instrumentation:" + RUNNER + " (target=" + PACKAGE + ")" in
                self.call("shell", "pm", "list", "instrumentation").splitlines(), "debug pair required")

    def call(self, *args):
        result = subprocess.run([*self.prefix, *args], check=True, capture_output=True, text=True, timeout=20)
        return result.stdout.strip()

    def stop(self):
        self.call("shell", "am", "force-stop", PACKAGE)
        pid = subprocess.run([*self.prefix, "shell", "pidof", PACKAGE], capture_output=True, timeout=15)
        require(pid.returncode in (0, 1) and not pid.stdout.strip() and not pid.stderr.strip(), "app still running")

    def boot_count(self):
        value = self.call("shell", "settings", "get", "global", "boot_count")
        require(re.fullmatch(r"[0-9]{1,9}", value), "missing Android boot counter")
        return int(value)

    def restart(self):
        # Revalidate the serial immediately before reboot. An unsettled reboot is never retried.
        before = self.boot_count()
        Emulator(self.prefix[0], self.prefix[-1], self.avd, self.sdk)
        self.call("reboot")
        deadline = time.monotonic() + 180
        while time.monotonic() < deadline:
            time.sleep(2)
            try:
                if self.call("shell", "getprop", "sys.boot_completed") != "1":
                    continue
                value = self.boot_count()
                if value == before:
                    continue
                require(value == before + 1, "unexpected additional Android restart")
                Emulator(self.prefix[0], self.prefix[-1], self.avd, self.sdk)
                unlocked = self.call("shell", "dumpsys", "user")
                if "RUNNING_UNLOCKED" not in unlocked:
                    continue
            except subprocess.SubprocessError:
                # The transport or Android services can still be starting up.
                continue
            print(f"API {self.sdk} restart confirmed by Android boot counter", flush=True)
            self.last_pid = None  # Android may reuse a PID after a restart.
            return
        raise RuntimeError(f"API {self.sdk} boot could not be confirmed")

    def send(self, stage, payload):
        encoded = base64.urlsafe_b64encode(json.dumps(payload, separators=(",", ":")).encode()).decode().rstrip("=")
        require(len(encoded) <= 3500, "ADB fixture frame too large")
        args = [*self.prefix, "shell", "am", "instrument", "-w", "-r", "-e", "class", TEST,
                "-e", "pairedInboxFixture", "true", "-e", "inboxFrame", encoded, RUNNER]
        with subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                              encoding="utf-8", errors="replace") as proc:
            output = []
            reported = threading.Event()

            def consume():
                for line in proc.stdout:
                    output.append(line.strip())
                    if line.startswith(STATUS):
                        reported.set()
                reported.set()

            reader = threading.Thread(target=consume, daemon=True)
            reader.start()
            try:
                require(reported.wait(90), "timed out waiting for durable checkpoint")
                statuses = [line[len(STATUS):] for line in output if line.startswith(STATUS)]
                require(len(statuses) == 1, f"API {self.sdk} {stage} missing checkpoint\n" + "\n".join(output[-20:]))
                result = json.loads(base64.urlsafe_b64decode(statuses[0] + "==="))
                require(result["run"] == payload["run"] and result["stage"] == stage, "wrong phase")
                require(result["pid"] != self.last_pid, "expected a new process")
                self.last_pid = result["pid"]
                if stage == "interrupt":
                    require(self.call("shell", "pidof", PACKAGE) == str(self.last_pid), "lost catch-up process")
                    self.stop()
                code = proc.wait(timeout=25)
                reader.join(timeout=10)
                require(not reader.is_alive() and sum(line.startswith(STATUS) for line in output) == 1,
                        "incomplete or duplicate result")
                if stage != "interrupt":
                    require(code == 0 and "OK (1 test)" in output and "INSTRUMENTATION_CODE: -1" in output,
                            f"API {self.sdk} {stage} incomplete\n" + "\n".join(output[-20:]))
                return result
            finally:
                if proc.poll() is None:
                    proc.kill()


def run(first, second, *, reboot_between_pages=False):
    run_id = uuid.uuid4().hex
    store = Store()

    def step(device, stage, count):
        cursor, pages = device.cursor, []
        for _ in range(count):
            page = store.page(cursor)
            pages.append(page)
            cursor = page["result"]["next_cursor"]
        payload = dict(run=run_id, stage=stage, pages=pages,
                       other=store.frame(None if stage == "prime" else "empty", "empty"))
        if stage == "confirm":
            payload["receipt"] = store.receipt
        result = device.send(stage, payload)
        require(result["cursor"] == cursor, "persisted cursor mismatch")
        device.cursor = cursor
        if stage == "read":
            store.read(result["request"])
        else:
            require("request" not in result, "unexpected repeated receipt")
        print(f"API {device.sdk} {stage} cursor={cursor} unread={result['state']['unread']}", flush=True)
        return result["state"]

    step(first, "prime", 2)
    step(second, "prime", 2)
    second.stop()  # no client process during publication and first-device acknowledgement
    store.publish()
    step(first, "read", 3)
    step(first, "confirm", 2)
    step(second, "interrupt", 1)
    if reboot_between_pages:
        for device in (first, second):
            device.restart()
    step(second, "catchup", 3)
    expected = dict(order=IDS, read=[IDS[1]], unread=2, pending=[IDS[0], IDS[2]])
    for device in (first, second):
        require(step(device, "verify", 0) == expected, "cold inbox diverged")
    print("Paired synthetic inbox passed. Three ordered deliveries, one exact read, two unread, second profile empty.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--run-paired-inbox", action="store_true", required=True)
    parser.add_argument("--api26", nargs=2, metavar=("SERIAL", "AVD"), required=True)
    parser.add_argument("--api37", nargs=2, metavar=("SERIAL", "AVD"), required=True)
    parser.add_argument("--reboot-between-pages", action="store_true",
                        help="Reboot both disposable emulators once before reading back the interrupted inbox.")
    args = parser.parse_args()
    require(args.api26[0] != args.api37[0] and args.api26[1] != args.api37[1], "distinct AVDs required")
    run(Emulator(args.adb, *args.api26, 26), Emulator(args.adb, *args.api37, 37),
        reboot_between_pages=args.reboot_between_pages)
