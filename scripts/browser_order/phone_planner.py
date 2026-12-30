"""Bridge one authenticated Android calculator to the disposable, guarded form controller."""
import json
from time import monotonic, sleep

from plugin.phone_steps import take
from plugin.review_inbox import canonical, transaction
from verify_order import require


STAGES = ("catalogue", "item_selected", "quantity_entered", "pickup_selected")
PHONE_CASES = ("allow_once", "browser_confirmation_lost_after_commit", "phone_ack_lost_after_commit",
               "deny", "cancel_before_save", "pause_resume", "correct_pickup_deny", "correct_pickup_allow",
               "observed_pickup_change", "observed_revision_change", "observed_quantity_change", "stop_during_save", "expired", "wrong_profile", "revoked")


class PhonePlanner:
    """Read proposals, never programs. Only the existing independent gates authorize dispatch."""
    shadow = False
    steps = True

    def __init__(self, activity):
        self.activity = activity
        self.position = 0
        self.wait_ms = []

    def _exchange(self, stage, page, gateway_sequence):
        require(self.position < len(STAGES) and STAGES[self.position] == stage,
                "unexpected phone planning transition")
        previous = self.activity.boundary()
        require(previous["kind"] == (STAGES[self.position - 1] if self.position else "gateway_started")
                and previous["sequence"] == self.position + 2
                and type(gateway_sequence) is int and gateway_sequence > previous.get("gateway_sequence", 0),
                "planning observation does not follow the expected tool")
        started = monotonic()
        self.activity.record(stage, page=page, gateway_sequence=gateway_sequence)
        while monotonic() - started < 25:
            proposal = take(self.activity.path, previous["sequence"] + 1)
            if proposal is not None:
                elapsed = monotonic() - started
                require(elapsed < 25, "phone planning deadline passed")
                self.position += 1
                self.wait_ms.append(int(elapsed * 1000))
                return proposal
            sleep(0.08)
        raise TimeoutError("No fresh phone proposal")

    def catalogue(self, probe, gateway_sequence):
        # The public page includes no prompt, answer key, tab handle or save grant.
        page = json.loads(probe.prompt.splitlines()[-1])
        return self._exchange("catalogue", page, gateway_sequence)

    def form_page(self, offer, sku, stage, gateway_sequence):
        page = dict(revision=offer.revision, controls=list(offer.elements), sku=sku,
                    quantity=offer.quantity, pickup=offer.pickup)
        return self._exchange(stage, page, gateway_sequence)

    def evidence(self, timeline):
        with transaction(self.activity.path) as db:
            rows = db.execute("""
                SELECT sequence, observation, consumed FROM phone_steps ORDER BY sequence
            """).fetchall()
        events = timeline["events"][2:6]
        require(self.position == 4 and len(self.wait_ms) == 4 and timeline["phone_steps"] == 1
                and [row["kind"] for row in events] == list(STAGES)
                and rows == [(i, canonical(event), 1) for i, event in enumerate(events, 3)],
                "phone proposals and authenticated observations disagree")
        return dict(source="android_review_calculator", proposals=len(rows),
                    verified_steps=["item", "quantity", "pickup", "review"],
                    proposal_wait_ms=self.wait_ms.copy(), remote_inference=False)
