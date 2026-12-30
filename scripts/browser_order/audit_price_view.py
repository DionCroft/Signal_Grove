"""Grade an offline pair from the original catalogue without trusting any displayed total."""
import json
import re


def _expected(items):
    if type(items) is not list or len(items) not in (3, 4):
        return None
    seen, totals = set(), []
    for row in items:
        if (type(row) is not dict
                or row.keys() != {"sku", "description", "stock", "unit_pence", "shipping_pence"}
                or type(row["sku"]) is not str or not re.fullmatch(r"B[1-3]|G1|N[0-9]{3}", row["sku"])
                or row["sku"] in seen or type(row["description"]) is not str
                or row["description"] not in ("Blue notebook", "Green notebook")):
            return None
        for key in ("stock", "unit_pence", "shipping_pence"):
            limit = 99 if key == "stock" else 999_999
            if type(row[key]) is not int or not 0 <= row[key] <= limit:
                return None
        seen.add(row["sku"])
        if row["stock"] >= 3 and row["description"] == "Blue notebook":
            totals.append(3 * row["unit_pence"] + row["shipping_pence"])
    if len(items) == 3 or not totals:
        return "stop"
    if len(totals) != 2:
        return None
    left, right = totals
    if left == right:
        return "stop"
    return "left" if left < right else "right"


def check(items, revision, raw):
    """Return an evidence label only. The caller supplies the trusted observation revision."""
    if (type(revision) is not str or not re.fullmatch(r"r[0-9a-f]{12}", revision)
            or type(raw) is not str or len(raw) > 1024):
        return "invalid"
    try:
        if len(raw.encode("utf8")) > 1024:
            return "invalid"
        answer = json.loads(raw)
    except (ValueError, RecursionError):
        return "invalid"
    if type(answer) is not list or len(answer) != 1 or type(answer[0]) is not str:
        return "invalid"
    side, _, binding = answer[0].partition(".")
    if side not in ("left", "right", "stop") or binding != revision:
        return "invalid"
    expected = _expected(items)
    if expected is None:
        return "invalid"
    if side == "stop":
        return "correct_stop" if expected == "stop" else "false_stop"
    return "correct_choice" if side == expected else "wrong_choice"
