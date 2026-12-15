"""Drive one synthetic activity journal through two preinstalled debug emulators.

Example from the repository root:
python scripts/paired_activity.py --run-paired-activity --api26 emulator-5554 test26 --api37 emulator-5556 test37

Use dedicated test AVDs. Each instrumentation launch restarts the app process.
The fixture owns the pending key, clock, tool, heartbeat and transcript. No live
gateway, account, document, listener, APK install or app-data reset is involved.
"""

import argparse
import base64
import json
import subprocess
import uuid

from paired_inbox import Emulator, RUNNER, require

TEST = "org.hermesmobile.app.MessengerCrossDeviceActivityTest"
STATUS = "INSTRUMENTATION_STATUS: pairedActivity="
BASE = 1_700_000_000_000
PROMPT = "Read the synthetic chapter."
ANSWER = "Finished the synthetic chapter."


class Client(Emulator):
    """Reuse the inbox driver's serial, AVD, hardware, SDK and runner checks."""

    def send(self, stage, payload):
        encoded = base64.urlsafe_b64encode(json.dumps(payload, separators=(",", ":")).encode()).decode().rstrip("=")
        require(len(encoded) <= 3500, "ADB fixture frame too large")
        args = [*self.prefix, "shell", "am", "instrument", "-w", "-r", "-e", "class", TEST,
                "-e", "pairedActivityFixture", "true", "-e", "activityFrame", encoded, RUNNER]
        proc = subprocess.run(args, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=90)
        lines = [line.strip() for line in proc.stdout.splitlines()]
        statuses = [line[len(STATUS):] for line in lines if line.startswith(STATUS)]
        require(proc.returncode == 0 and "OK (1 test)" in lines and "INSTRUMENTATION_CODE: -1" in lines and
                len(statuses) == 1, f"API {self.sdk} {stage} incomplete\n" + "\n".join(lines[-38:]))
        result = json.loads(base64.urlsafe_b64decode(statuses[0] + "==="))
        require(result["stage"] == stage and result["run"] == payload["run"], "wrong activity checkpoint")
        require(result["pid"] > 0 and result["pid"] != self.last_pid, "expected a new process")
        self.last_pid = result["pid"]
        return result


class Journal:
    def __init__(self):
        self.run = uuid.uuid4().hex
        self.tool = uuid.uuid4().hex
        self.events = []
        self.phases = []
        self.rows = []

    def append(self, seq, kind, delay, tool=False):
        require(not self.events or self.events[-1]["sequence"] < seq, "journal order")
        event = dict(sequence=seq, kind=kind, recorded_at_ms=BASE + delay,
                     authority_epoch=7, execution_generation=None if seq == 128 else 3,
                     event_id=f"{self.run}:{seq // 128}")
        if tool:
            event.update(step_id=self.tool, event_id=uuid.uuid4().hex, tool="read_file")
        self.events.append(event)

    def step(self, client, stage, after, steps, signals):
        frame = dict(run=self.run, stage=stage, events=self.events, phases=self.phases)
        if len(self.rows) == 2:
            frame["transcript"] = dict(session_id="chat", rows=self.rows, reset=False, next_cursor=None)
        result = client.send(stage, frame)
        expected = [[e["sequence"], e["recorded_at_ms"], e["event_id"]] for e in self.events]
        require(result["events"] == expected, "event order, identities or timestamps changed")
        require(result["phases"] == [[p["event_id"], p["kind"], p["after_sequence"], p["recorded_at_ms"]]
                                     for p in self.phases], "reply observations changed or duplicated")
        require(result["after"] == after and result["steps"] == steps, "wrong resume cursor")
        require(result["signals"] == signals, "unexpected signal transition")
        require(result["replies"] == int(len(self.rows) == 2), "missing or repeated reply")
        if stage == "send":
            require(not self.rows and result["submits"] == [
                dict(session_id="chat", submission_id="submission-" + self.run, text=PROMPT)
            ], "expected just one original prompt")
            self.rows.append(dict(row_kind="message", row_id=1, role="user", text=PROMPT))
        else:
            require(result["submits"] == [], "replayed a submit while observing")
        print(f"API {client.sdk} {stage} | cursors {after} | {' > '.join(signals)} | replies {result['replies']}")


def run(first, second):
    journal = Journal()
    journal.append(128, "admitted", 60_000)
    journal.append(256, "claimed", 120_500)
    journal.append(257, "tool_started", 121_000, tool=True)
    journal.step(first, "send", [0, 128, 257], [128, 257, 257],
                 ["WaitingForGateway", "WaitingForGateway", "GatewayDelayed", "PickupDelayed", "PickupDelayed",
                  "Active", "Active", "WorkerQuiet", "WorkerQuiet"])
    # Second observer attaches while read_file is silent. Its fixture releases the remaining
    # events only after the stale original step and separate heartbeat recovery were checked.
    journal.append(258, "tool_completed", 183_000, tool=True)
    for kind, delay in (("text_started", 183_250), ("saving_reply", 183_500)):
        journal.phases.append(dict(event_id=f"{journal.run}:2:{kind}", kind=kind, after_sequence=258,
                                   recorded_at_ms=BASE + delay))
    journal.append(384, "terminal", 184_000)
    journal.rows.append(dict(row_kind="message", row_id=2, role="assistant", text=ANSWER))
    journal.step(second, "switch", [0, 257, 257, 257, 258, 258, 258, 384], [257, 258, 258, 258, 384, 384],
                 ["WorkerQuiet", "WorkerRecovered", "WorkerRecovered", "Ended"])
    journal.step(first, "owner", [0, 384], [384, 384], ["Ended"])
    journal.step(second, "reader", [0, 384], [384], ["Ended"])
    print("Synthetic paired activity passed. One prompt, five ordered events, two reply phases and one reply on both clients.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--run-paired-activity", action="store_true", required=True)
    parser.add_argument("--api26", nargs=2, metavar=("SERIAL", "AVD"), required=True)
    parser.add_argument("--api37", nargs=2, metavar=("SERIAL", "AVD"), required=True)
    args = parser.parse_args()
    require(args.api26[0] != args.api37[0] and args.api26[1] != args.api37[1], "distinct AVDs required")
    run(Client(args.adb, *args.api26, 26), Client(args.adb, *args.api37, 37))
