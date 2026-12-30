"""Single-use offers for the disposable order form. Approval is a separate protocol."""
from dataclasses import dataclass
from secrets import token_hex
from time import monotonic

from planner_action import parse_action
from verify_order import matches_request


_STATES = ((None, None), (3, None), (3, "B"))
_OPERATIONS = ("fill", "choose", "request_review")
_STEPS = ("quantity", "pickup", "review")


@dataclass(frozen=True)
class FormOffer:
    revision: str
    elements: tuple[str, str, str]
    quantity: int | None
    pickup: str | None

    def packet(self):
        fields = (self.revision, *self.elements, str(self.quantity or "-"), self.pickup or "-")
        return (" ".join(fields) + "\n").encode("ascii")


class FormGate:
    """One per witnessed catalogue and run. Any failure consumes the outstanding offer."""
    def __init__(self, items, index):
        if type(index) is not int or not 0 <= index < 4 or len(items) != 4:
            raise ValueError("invalid_row")
        item = items[index]
        total = item["unit_pence"] * 3 + item["shipping_pence"]
        if not matches_request(items, dict(sku=item["sku"], quantity=3, pickup="B",
                                           total_pence=total, currency="GBP")):
            raise ValueError("unverified_winner")
        self._sku = item["sku"]
        self._next = 0
        self._pending = None
        self._deadline = None

    def expected(self):
        if self._next >= len(_STATES):
            raise ValueError("form_closed")
        quantity, pickup = _STATES[self._next]
        return dict(sku=self._sku, quantity=quantity, pickup=pickup)

    def _matches(self, state):
        expected = self.expected()
        return (type(state) is dict and state.keys() == expected.keys()
                and all(type(state[k]) is type(v) and state[k] == v for k, v in expected.items()))

    def issue(self, state):
        if self._pending is not None or not self._matches(state):
            self._pending = None
            self._next = len(_STATES)
            raise ValueError("form_state_refused")
        controls = tuple("e" + token_hex(3) for _ in _OPERATIONS)
        if len(set(controls)) != len(controls):
            self._next = len(_STATES)
            raise ValueError("ambiguous_controls")
        self._pending = FormOffer("r" + token_hex(6), controls, state["quantity"], state["pickup"])
        self._deadline = monotonic() + 30
        return self._pending

    def accept(self, offer, raw, live):
        pending, self._pending = self._pending, None
        position = self._next
        try:
            if (pending is None or offer is not pending or monotonic() >= self._deadline
                    or not self._matches(live)):
                raise ValueError
            expected = dict(revision=offer.revision, op=_OPERATIONS[position], element=offer.elements[position])
            if position == 0:
                expected["value"] = 3
            if parse_action(raw, offer.revision, dict(zip(offer.elements, _OPERATIONS))) != expected:
                raise ValueError
        except ValueError:
            self._next = len(_STATES)
            raise ValueError("form_proposal_refused") from None
        self._next += 1
        # Only this constant may be used for dispatch. Never interpolate proposal data.
        return _STEPS[position]
