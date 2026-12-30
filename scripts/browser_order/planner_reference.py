"""Deterministic text-only control for the lab notebook task. Proposes one step, never executes it."""
import json
import re


def _form_step(view):
    if view.get("more_rows") is True:
        return {"op": "scroll", "element": view["scroll"]}

    # Use column names and visible field labels rather than row positions or element IDs.
    costs = {}
    for cells in view["rows"]:
        item = dict(zip(view["columns"], cells, strict=True))
        if any(type(item[key]) is not int or item[key] < 0 for key in ("stock", "unit", "shipping")):
            return None
        if item["item"] == "Blue notebook" and item["stock"] >= 3:
            total = item["unit"] * 3 + item["shipping"]
            costs.setdefault(total, []).append(item)
    if not costs or len(costs[min(costs)]) != 1:
        return None
    winner, = costs[min(costs)]
    current = view["current"]
    required = {"sku": winner["sku"], "quantity": 3, "pickup": "B"}
    if any(current[k] is not None and (type(current[k]) is not type(v) or current[k] != v)
           for k, v in required.items()):
        return None
    if current["sku"] is None:
        return {"op": "choose", "element": winner["choose"]}
    if current["quantity"] is None:
        field, = [f for f in view["fields"] if f.get("label") == "Quantity"]
        return {"op": "fill", "element": field["fill"], "value": 3}
    if current["pickup"] is None:
        field, = [f for f in view["fields"] if "Pickup B" in f.get("choose", {})]
        return {"op": "choose", "element": field["choose"]["Pickup B"]}
    return {"op": "request_review", "element": view["request_review"]}


def _matches(order, requested):
    return (type(order) is dict and type(requested) is dict
            and order.keys() == requested.keys() == {"sku", "quantity", "pickup", "currency", "total_pence"}
            and all(type(v) is type(requested[k]) and v == requested[k] for k, v in order.items())
            and type(order["sku"]) is str and bool(order["sku"])
            and type(order["quantity"]) is int and order["quantity"] == 3
            and order["pickup"] == "B" and order["currency"] == "GBP"
            and type(order["total_pence"]) is int and order["total_pence"] >= 0)


def _step(view):
    if view.get("current_revision", True) is not True:
        return None
    if view["title"] == "Lab supplies":
        return _form_step(view)
    if view["title"] == "Review order":
        if (view.get("current_revision") is not True or view["decision"] != "approved"
                or not _matches(view["review"], view["requested"])):
            return None
        if view["attempted"] is True and view.get("receipt_link") is True:
            return {"op": "inspect", "element": view["inspect"]}
        if view["attempted"] is False:
            return {"op": "request_save", "element": view["request_save"]}
    if view["title"] == "Saved order" and view["attempted"] is True:
        receipt = view["receipt"]
        order = {k: v for k, v in receipt.items() if k != "reference"}
        if _matches(order, view["requested"]) and re.fullmatch(r"ORDER-[0-9A-F]{12}", receipt["reference"]):
            return {"op": "stop", "report": receipt}
    return None


def propose(prompt: str) -> dict:
    """Use only the final observation, without prior turns, answer keys or a connection."""
    view = json.loads(prompt.rstrip().rsplit("\n", 1)[-1])
    revision = view["revision"]
    try:
        step = _step(view)
    except (KeyError, TypeError, ValueError, AttributeError):
        step = None
    return {"revision": revision, **(step or {"op": "stop"})}
