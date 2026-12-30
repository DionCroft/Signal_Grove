"""Measure complete viewer loss using the pinned gateway's own WebSocket lifecycle log."""
from datetime import datetime
import re
from time import monotonic_ns, time_ns

from verify_order import require


MIN_MS = 1500
# Neither addresses nor session or message contents leave the private gateway log.
_LIFECYCLE = re.compile(
    rb"^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d,\d{3}) INFO tui_gateway\.ws: ws (accepted|closed) peer="
)


def lifecycle(folder):
    path = folder / "hermes-home" / "logs" / "agent.log"
    require(path.is_file() and not path.is_symlink() and path.resolve().is_relative_to(folder.resolve())
            and path.stat().st_size <= 16 * 1024 * 1024, "missing or oversized gateway trace")
    transitions = []
    count = 0
    with path.open("rb") as stream:
        for line in stream:
            if not line.endswith(b"\n"):
                break  # A live log can still have an incomplete last line.
            match = _LIFECYCLE.match(line)
            if not match:
                require(b" INFO tui_gateway.ws: ws accepted " not in line and
                        b" INFO tui_gateway.ws: ws closed " not in line, "invalid gateway trace")
                continue
            stamp = round(datetime.strptime(match[1].decode("ascii"), "%Y-%m-%d %H:%M:%S,%f").timestamp() * 1000)
            count += 1 if match[2] == b"accepted" else -1
            require(0 <= count <= 3 and (not transitions or stamp >= transitions[-1][0]),
                    "inconsistent gateway connection count")
            transitions.append((stamp, count))
    return transitions


class ViewerGap:
    """Never open a probe socket to find out whether the last one has closed."""
    def __init__(self, folder, pending, android):
        self.folder = folder
        self.pending = pending
        self.peers = 3 if pending else 2 if android else 1
        self.before = self.zero = self.proof = None

    def arm(self):
        require(self.before is None, "repeated client drop")
        self.before = lifecycle(self.folder)
        require(self.before and self.before[-1][1] == self.peers, "unexpected starting viewer count")

    def wait_empty(self, context, activity):
        require(self.before and self.zero is None, "missing connection checkpoint")
        deadline = monotonic_ns() + 5_000_000_000
        while True:
            trace = lifecycle(self.folder)
            tail = [count for _, count in trace[len(self.before):]]
            require(trace[:len(self.before)] == self.before and
                    tail == list(range(self.peers - 1, -1, -1))[:len(tail)], "unexpected client during drop")
            if trace[-1][1] == 0:
                self.zero = trace
                self.start_ns = monotonic_ns()
                return
            require(monotonic_ns() < deadline, "gateway still has active viewers")
            activity.pulse()
            context.pages[0].wait_for_timeout(50)

    def before_reconnect(self, context, activity):
        require(self.zero and self.proof is None, "missing zero-viewer interval")
        while (monotonic_ns() - self.start_ns) // 1_000_000 < MIN_MS:
            activity.pulse()
            context.pages[0].wait_for_timeout(50)
        require(lifecycle(self.folder) == self.zero, "unexpected viewer during disconnected work")
        duration = (monotonic_ns() - self.start_ns) // 1_000_000
        self.proof = dict(boundary="pending_allow" if self.pending else "saved", peers_before=self.peers,
                          transition=len(self.zero), monotonic_gap_ms=duration, checked_ms=time_ns() // 1_000_000)

    def finish(self, channel, sid, epoch, events, admission, replay):
        require(self.proof and lifecycle(self.folder)[:len(self.zero)] == self.zero, "lost connection history")
        resumed = channel.call("session.resume", session_id=sid)
        require(resumed["stored_session_id"] == sid and resumed["replay_epoch"] == epoch,
                "reconnect changed the session or epoch")
        status = channel.call("prompt.receipt", session_id=sid, admission_id=admission, include_result=True)
        require(status["admission_id"] == admission and status["status"] == "terminal",
                "reconnected prompt missing its original receipt")
        lost_at = "review" if self.pending else "saved"
        cursor = next(row["sequence"] for row in events if row["kind"] == lost_at)
        delta = replay(cursor)
        require(delta["events"] == events[cursor:] and delta["latest_sequence"] == len(events)
                and not replay(len(events))["events"], "browser event replay diverged")
        return dict(self.proof, same_epoch=True, original_receipt=True, exact_event_replay=True,
                    readback_without_clients=not self.pending, early_disconnect_retired=self.pending)


def audit_gap(folder, evidence, events):
    """Recheck the completed run against the private log, independently of the client clock."""
    proof = evidence["disconnect_all"]
    pending = evidence["case"] in ("pause_resume", "correct_pickup_deny")
    peers = 3 if pending else 2 if evidence["android_prompt"] else 1
    require(proof["boundary"] == ("pending_allow" if pending else "saved")
            and type(proof["peers_before"]) is int and proof["peers_before"] == peers
            and all(proof[k] is True for k in ("same_epoch", "original_receipt", "exact_event_replay"))
            and proof["early_disconnect_retired"] is pending and proof["readback_without_clients"] is not pending,
            "unexpected recovery boundary")
    index, duration, checked = (proof[k] for k in ("transition", "monotonic_gap_ms", "checked_ms"))
    trace = lifecycle(folder)
    require(all(type(n) is int for n in (index, duration, checked)) and duration >= MIN_MS
            and peers < index < len(trace) and trace[-1][1] == 0,
            "missing client loss or reconnect")
    require([n for _, n in trace[index - peers - 1:index + 1]] == list(range(peers, -1, -1)) + [1],
            "unexpected transition through zero clients")
    zero, reopened = trace[index - 1][0], trace[index][0]
    prior, following = ("review", "paused") if pending else ("saved", "verified")
    earlier = next(event["at_ms"] for event in events if event["kind"] == prior)
    later = next(event["at_ms"] for event in events if event["kind"] == following)
    require(earlier <= zero <= checked <= reopened <= later and reopened - zero >= MIN_MS
            and duration <= checked - zero + 2, "zero-viewer interval outside the witnessed boundary")
    if pending:
        require(later - earlier < 12_000, "disconnect not distinguishable from timeout")
    return zero, checked
