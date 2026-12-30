"""Cross-check two independently authenticated lab connections against one synthetic run."""
from time import monotonic

from gateway_wire import Channel, signed_socket
from plugin.controller_lease import DURATION_NS
from verify_order import require


PREFIX = "plugin.signal-grove-browser-lab."
CASES = {"pause_resume": "disconnect", "correct_pickup": "release", "correct_pickup_deny": "timeout",
         "cancel_before_save": "release", "stop_during_save": "release"}


class Peer:
    def __init__(self, stack, origin, authorization, site):
        self.channel = Channel(stack.enter_context(signed_socket(origin, authorization)))
        self.scope = dict(session_id=site.session_id, profile=site.profile, run_id=site.run_id)
        self.generation = None

    def call(self, method, **params):
        if method in (PREFIX + "decide", PREFIX + "control"):
            params["generation"] = self.generation
        return self.channel.call(method, **params)

    def events(self):
        return self.call(PREFIX + "timeline", **self.scope, after=0)["run"]["events"]

    def lease(self, op="status", **params):
        args = dict(self.scope, operation=op)
        if op != "status":
            args["generation"] = self.generation
        return self.call(PREFIX + "lease", **args, **params)

    def acquire(self, sequence):
        status = self.lease()
        require(status["status"] == "available", "controller was unavailable")
        self.generation = status["generation"]
        result = self.lease("acquire", sequence=sequence)
        require(result["status"] == "held" and result["generation"] > self.generation, "claim refused")
        self.generation = result["generation"]

    def decide(self, offer, choice="allow_once"):
        return self.call(PREFIX + "decide", session_id=self.scope["session_id"], profile=self.scope["profile"],
                         review=offer, choice=choice)["status"]

    def finish(self, offer, choice):
        if choice == "allow_once":
            require(self.lease("seal", sequence=self.events()[-1]["sequence"],
                               review_id=offer["id"])["status"] == "sealed", "handoff refused")
        require(self.lease()["status"] == "closed", "decision did not close the controller")
        for reply in ("allow_once", "deny"):
            require(self.decide(offer, reply) == "changed", "closed controller remained writable")


def handover(stack, origin, authorization, context, activity, site, offer, case, *, drop_all=None):
    mode = "disconnect" if drop_all else CASES[case]
    first = Peer(stack, origin, authorization, site)
    second = Peer(stack, origin, authorization, site)
    before = first.events()
    require(before == second.events() and before[-1]["kind"] == "review", "viewer progress differed")
    sequence = before[-1]["sequence"]
    first.acquire(sequence)
    # The epoch is public. Knowing it confers no rights on another connection.
    second.generation = first.generation
    require(second.lease("acquire", sequence=sequence)["status"] == "busy", "double claim")
    require(second.lease("release", sequence=sequence)["status"] == "changed", "viewer revoked writer")
    for action in ("allow_once", "deny"):
        require(second.decide(offer, action) == "changed", "viewer made a decision")
    require(second.call(PREFIX + "control", **second.scope, command="pause", sequence=sequence)["status"]
            == "changed", "viewer paused the browser")
    require(first.events() == before and activity.decision(offer) is None, "observer mutated the run")
    require(first.decide(offer) == "recorded", "missing first decision")
    require(second.lease("seal", sequence=sequence, review_id=offer["id"])["status"] == "changed",
            "viewer released pending Allow")
    require(activity.decision(offer)[0] == "allow_once", "pending decision changed")
    start = monotonic()
    if mode == "release":
        require(first.lease("release", sequence=sequence)["status"] == "released", "release failed")
    elif drop_all:
        # The admission, current writer and competing viewer all leave. Only a
        # newly attached connection can discover that the saved Allow is stale.
        second = drop_all(first, second)
    elif mode == "disconnect":
        first.channel.ws.close()
    limit = (DURATION_NS / 1e9 + 4) if mode == "timeout" else 4
    while second.lease()["status"] == "busy":
        require(monotonic() - start < limit, "lease did not yield")
        activity.pulse()
        context.pages[0].wait_for_timeout(80)
    if mode == "timeout":
        require(monotonic() - start >= DURATION_NS / 1e9 - 2, "unexpected early transfer")
    paused = second.events()
    require(paused[:-1] == before and paused[-1]["kind"] == "paused"
            and activity.decision(offer) is None, "old Allow survived transfer")
    cursor = paused[-1]["sequence"]
    second.acquire(cursor)
    require(second.generation > first.generation, "reused writer epoch")
    if mode == "disconnect":
        first = Peer(stack, origin, authorization, site)
    first.generation = second.generation
    require(first.events() == paused and first.lease()["status"] == "busy", "former writer recovered control")
    require(first.call(PREFIX + "control", **first.scope, command="resume", sequence=cursor)["status"]
            == "changed", "former writer resumed the browser")
    return second, first


def handover_to_android(stack, origin, authorization, activity, site, offer, observe, signal, case):
    """Keep Android read-only until release or expiry retires the pending Allow."""
    former = Peer(stack, origin, authorization, site)
    before = former.events()
    require(before[-1]["kind"] == "review", "missing first review")
    sequence = before[-1]["sequence"]
    start = monotonic()
    former.acquire(sequence)
    require(former.decide(offer) == "recorded", "missing pending decision")
    observe("browser_lease_busy")
    require(former.lease()["status"] == "held" and former.events() == before
            and activity.decision(offer)[0] == "allow_once", "viewer changed the first review")
    if CASES[case] == "release":
        require(former.lease("release", sequence=sequence)["status"] == "released", "release failed")
    else:
        # No operation by the holder. The phone's status poll must discover expiry.
        require(CASES[case] == "timeout", "unsupported Android handoff")
    observe("browser_lease_claimed")
    if CASES[case] == "timeout":
        require(monotonic() - start >= DURATION_NS / 1e9, "phone acquired before expiry")
    paused = former.events()
    require(paused[:-1] == before and paused[-1]["kind"] == "paused"
            and activity.decision(offer) is None, "old Allow survived release")
    state = former.lease()
    require(state["status"] == "busy" and state["generation"] > former.generation,
            "Android did not take exclusive control")
    former.generation = state["generation"]
    require(former.call(PREFIX + "control", **former.scope, command="resume",
                        sequence=paused[-1]["sequence"])["status"] == "changed"
            and former.events() == paused, "former controller resumed the Android run")
    signal("claimed")
    return former


def confirm_android_replay(former, offer, events, case):
    require(former.events() == events and former.lease()["status"] == "closed"
            and former.decide(offer) == "changed", "former controller reopened the result")
    return dict(transfer=CASES[case], android_explicit_claim=True, busy_viewer_read_only=True,
                prior_allow_retired=True, former_writer_refused=True, same_timeline=True,
                fresh_review_required=True, sealed=events[-1]["kind"] == "verified",
                viewer_stop_refused=case == "stop_during_save")


def refuse_viewer_stop(viewer, expected):
    event = viewer.events()[-1]
    require(event["kind"] == expected, "unexpected Stop boundary")
    refused = viewer.call(PREFIX + "control", **viewer.scope, sequence=event["sequence"], command="stop")
    require(refused["status"] == "changed" and viewer.events()[-1] == event,
            "a viewer stopped the current controller")


def confirm_replay(peer, viewer, offer, events, case, *, dropped_all=False):
    require(peer.events() == viewer.events() == events, "reconnected viewer missed the result")
    require(viewer.lease()["status"] == "closed" and viewer.decide(offer) == "changed",
            "closed decision reopened")
    return dict(transfer="disconnect" if dropped_all else CASES[case], concurrent_claim_refused=True,
                viewer_writes_refused=True,
                prior_allow_retired=True, former_writer_refused=True, fresh_review_required=True,
                same_timeline=True, sealed=case != "correct_pickup_deny",
                viewer_stop_refused=case in ("cancel_before_save", "stop_during_save"))
