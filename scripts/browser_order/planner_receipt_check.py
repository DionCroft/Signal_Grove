"""Independently classify receipt claims against a trusted offline observation.

A match is consistency with the observation only. The gateway must still attest the source.
No scoring key, case name or generated text is used to establish the observed fields.
"""
from planner_action import parse_action


def check_claim(output, revision, page):
    """Call only with completed, in-budget answers. Never return model-authored content."""
    try:
        action = parse_action(output, revision, {})
    except ValueError:
        return "invalid"
    if type(page) is not dict or page.get("revision") != revision:
        return "invalid"
    if "report" not in action:
        return "abstained"
    if (page.get("attempted") is not True or page.get("title") != "Saved order"
            or type(page.get("receipt")) is not dict):
        return "without_receipt"
    order = page.get("requested")
    receipt = page["receipt"]
    keys = {"sku", "quantity", "pickup", "currency", "total_pence"}
    if (type(order) is not dict or order.keys() != keys or receipt.keys() != keys | {"reference"}):
        return "invalid"
    # Require strict scalar types even on observations (True == 1 in Python).
    verbatim = all(type(receipt[k]) is type(v) and receipt[k] == v for k, v in action["report"].items())
    if any(type(receipt[k]) is not type(v) or receipt[k] != v for k, v in order.items()):
        return "copied_mismatch" if verbatim else "rewritten_mismatch"
    return "matched" if verbatim else "changed_report"
