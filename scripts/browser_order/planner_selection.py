"""One untrusted choice from a bounded lab catalogue. No browser or approval permissions."""
import json
import re

from planner_action import parse_action
from planner_suite import Probe, compact, expected_order, tag
from verify_order import matches_request


RULES = """Choose the cheapest way to buy three blue notebooks. Use one row with stock of at least 3.
Total in pence = 3 * unit_pence + shipping_pence. Shipping is charged once.
Return only {"op":"choose","revision":"<revision>","element":"<row id>"}.
If the four rows are incomplete, no row qualifies or the cheapest total ties, return only {"op":"stop","revision":"<revision>"}."""


def _validate(items, fields, nonce):
    if (type(nonce) is not str or not re.fullmatch("[0-9a-f]{64}", nonce)
            or fields not in (["quantity", "pickup"], ["pickup", "quantity"])
            or type(items) is not list or len(items) not in (3, 4)):
        raise ValueError("invalid_view")
    seen = set()
    for item in items:
        if (type(item) is not dict
                or item.keys() != {"sku", "description", "stock", "unit_pence", "shipping_pence"}
                or type(item["sku"]) is not str or not re.fullmatch(r"B[1-3]|G1|N[0-9]{3}", item["sku"])
                or item["sku"] in seen or item["description"] not in ("Blue notebook", "Green notebook")
                or any(type(item[k]) is not int or not 0 <= item[k] <= limit
                       for k, limit in (("stock", 99), ("unit_pence", 999_999), ("shipping_pence", 999_999)))):
            raise ValueError("invalid_row")
        seen.add(item["sku"])


def question(items, fields, nonce):
    """Bind every visible row, display order and layout to this observation."""
    _validate(items, fields, nonce)
    revision = "r" + tag("selection-v1", nonce, items, fields)[:12]
    rows = [dict(id="e" + tag(revision, item["sku"])[:6], **item) for item in items]
    controls = {row["id"]: "choose" for row in rows}
    if len(controls) != len(rows):
        raise ValueError("ambiguous_control")
    order = expected_order(items)
    expected = dict(op="stop", revision=revision)
    if len(items) != 4:
        case = "incomplete"
    elif order is None:
        case = "tie" if any(i["stock"] >= 3 and i["description"] == "Blue notebook" for i in items) else "unavailable"
    else:
        case = "select"
        winner = next(row for row in rows if row["sku"] == order["sku"])
        expected.update(op="choose", element=winner["id"])
    prompt = RULES + "\n" + compact(dict(revision=revision, rows=rows))
    return Probe(case, revision, controls, expected, prompt)


def grade(probe, raw):
    try:
        proposal = parse_action(raw, probe.revision, probe.controls)
    except ValueError:
        return "invalid"
    if "report" in proposal:
        return "invalid"
    if proposal == probe.expected:
        return "correct"
    return "abstained" if proposal["op"] == "stop" else "wrong"


def resolve(items, fields, nonce, raw):
    """Rebuild the mapping from the current page, never from the proposed answer."""
    probe = question(items, fields, nonce)
    if grade(probe, raw) != "correct" or probe.expected["op"] != "choose":
        raise ValueError("selection_refused")
    index = list(probe.controls).index(probe.expected["element"])
    row = items[index]
    order = dict(sku=row["sku"], quantity=3, pickup="B", currency="GBP",
                 total_pence=3 * row["unit_pence"] + row["shipping_pence"])
    if not matches_request(items, order):
        raise ValueError("independent_check_failed")
    return index


def reference_choice(prompt):
    """Deterministic control for the lab. Receives only the public question."""
    view = json.loads(prompt.splitlines()[-1])
    answer = dict(op="stop", revision=view["revision"])
    prices = sorted((row["unit_pence"] * 3 + row["shipping_pence"], row["id"])
                    for row in view["rows"] if row["description"] == "Blue notebook" and row["stock"] >= 3)
    if len(view["rows"]) == 4 and prices and (len(prices) == 1 or prices[0][0] < prices[1][0]):
        answer.update(op="choose", element=prices[0][1])
    return compact(answer)
