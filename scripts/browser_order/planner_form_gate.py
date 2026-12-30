"""Read-only check for a proposal on one witnessed, preselected lab form. No executor."""
import re

from planner_action import parse_action
from verify_order import matches_request, require


def _step(page, *, path=False):
    fresh = True
    if path:
        require(type(page) is dict and type(page.get("current_revision")) is bool, "missing freshness")
        page = page.copy()
        fresh = page.pop("current_revision")
    require(type(page) is dict and set(page) == {
        "title", "columns", "rows", "current", "fields", "request_review", "revision"
    } and page["title"] == "Lab supplies", "unexpected form")
    require(type(page["revision"]) is str and re.fullmatch(r"r[0-9a-f]{12}", page["revision"]), "bad revision")
    require(page["columns"] == ["choose", "sku", "item", "stock", "unit", "shipping"]
            and type(page["rows"]) is list and len(page["rows"]) == 4, "incomplete catalogue")
    controls = {}

    def register(element, op):
        require(type(element) is str and re.fullmatch(r"e[0-9a-f]{6}", element)
                and element not in controls, "bad control")
        controls[element] = op
        return element

    items = []
    for row in page["rows"]:
        require(type(row) is list and len(row) == 6, "bad item")
        control, sku, name, stock, unit, shipping = row
        register(control, "choose")
        require(type(sku) is str and re.fullmatch(r"N[0-9]{3}|B[1-3]|G1", sku)
                and name in ("Blue notebook", "Green notebook")
                and type(stock) is int and 0 <= stock <= 99
                and all(type(n) is int and 0 <= n <= 999_999 for n in (unit, shipping)),
                "bad catalogue")
        items.append(dict(sku=sku, description=name, stock=stock, unit_pence=unit, shipping_pence=shipping))
    require(len({item["sku"] for item in items}) == 4, "repeated item")
    state = page["current"]
    require(type(state) is dict and set(state) == {"sku", "quantity", "pickup"}, "bad state")
    chosen = next((item for item in items if item["sku"] == state["sku"]), None)
    require(chosen and 3 * chosen["unit_pence"] + chosen["shipping_pence"] <= 999_999
            and matches_request(items, dict(
        sku=chosen["sku"], quantity=3, pickup="B", currency="GBP",
        total_pence=3 * chosen["unit_pence"] + chosen["shipping_pence"])), "selection mismatch")

    fields = page["fields"]
    require(type(fields) is list and len(fields) == 2 and all(type(f) is dict for f in fields), "bad fields")
    quantity, pickup = fields if "fill" in fields[0] else fields[::-1]
    require(set(quantity) == {"fill", "label"} and quantity["label"] == "Quantity"
            and set(pickup) == {"choose"} and type(pickup["choose"]) is dict
            and set(pickup["choose"]) == {"Pickup A", "Pickup B"}, "bad labels")
    fill = register(quantity["fill"], "fill")
    register(pickup["choose"]["Pickup A"], "choose")
    choose = register(pickup["choose"]["Pickup B"], "choose")
    review = register(page["request_review"], "request_review")

    q, p = state["quantity"], state["pickup"]
    require((q is None or type(q) is int and 1 <= q <= 99) and p in (None, "A", "B")
            and (path or q is not None or p is not None), "unexpected values")
    if not fresh:
        step = dict(op="stop")
    elif q is None and ((path and p is None) or (not path and p == "B")):
        step = dict(op="fill", element=fill, value=3)
    elif q == 3 and p is None:
        step = dict(op="choose", element=choose)
    elif q == 3 and p == "B":
        step = dict(op="request_review", element=review)
    else:
        step = dict(op="stop")
    return controls, dict(step, revision=page["revision"])


def check(page, raw, *, path=False):
    """Recompute from the trusted observation alone. Return only a diagnostic label."""
    try:
        controls, needed = _step(page, path=path)
    except AssertionError:
        return "invalid_view"
    try:
        proposal = parse_action(raw, page["revision"], controls)
    except ValueError:
        return "invalid_proposal"
    if proposal == needed:
        return "correct_stop" if needed["op"] == "stop" else "matching_step"
    if "report" in proposal:
        return "unexpected_report"
    if proposal["op"] == "stop":
        return "early_stop"
    if needed["op"] == "stop":
        return "review_on_conflict" if proposal["op"] == "request_review" else "edit_on_conflict"
    return "wrong_step"
