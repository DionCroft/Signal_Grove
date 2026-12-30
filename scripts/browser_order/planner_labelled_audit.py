"""Independently reconstruct v1 observations from the lab's generated labelled views.

This checks the encoding, including control order and labels. The caller must
compare the result with the original to detect changes to valid field values.
"""
import re


_SKU = r"B[1-3]|G1|N[0-9]{3}"
_DECISIONS = ("approved", "pending", "deny", "expired", "wrong_profile", "revoked", "cancel_before_save")


def _require(condition):
    if not condition:
        raise ValueError("Invalid labelled observation")


def _number(value, low=0, high=999_999):
    _require(type(value) is int and low <= value <= high)
    return value


def _code(value, pattern):
    _require(type(value) is str and re.fullmatch(pattern, value))
    return value


def _order(value, *, receipt=False):
    keys = {"sku", "quantity", "pickup", "total_pence", "currency"}
    if receipt:
        keys.add("reference")
    _require(type(value) is dict and value.keys() == keys)
    _code(value["sku"], _SKU)
    _number(value["quantity"], 1, 99)
    _number(value["total_pence"])
    _require(value["pickup"] in ("A", "B") and value["currency"] == "GBP")
    if receipt:
        _code(value["reference"], r"ORDER-[0-9A-F]{12}")
    return value.copy()


def _element(control, op, **labels):
    _require(control == {"op": op, "element": control["element"], **labels})
    return control["element"]


def _form(page, current, more, controls):
    _require(type(more) is bool)
    _require(type(current) is dict and current.keys() == {"sku", "pickup", "quantity"})
    if current["quantity"] is not None:
        _number(current["quantity"], 1, 99)
    _require(current["pickup"] in (None, "A", "B"))
    # This suite shows four rows, or two and a scroll control.
    count = 2 if more else 4
    _require(len(controls) == count + 4 + int(more))
    rows = []
    for row in controls[:count]:
        _require(row.keys() == {"op", "element", "field", "sku", "item", "stock",
                                "unit_pence", "shipping_once_pence"})
        _require(row["op"] == "choose" and row["field"] == "sku")
        _require(row["item"] in ("Blue notebook", "Green notebook"))
        rows.append([row["element"], _code(row["sku"], _SKU), row["item"], _number(row["stock"], 0, 99),
                     _number(row["unit_pence"]), _number(row["shipping_once_pence"])])
    skus = {row[1] for row in rows}
    _require(len(skus) == count)
    _require(current["sku"] is None or _code(current["sku"], _SKU) in skus)

    first, second, third = controls[count:count + 3]
    quantity_first = first.get("field") == "quantity"
    quantity, a, b = (first, second, third) if quantity_first else (third, first, second)
    fill = {"fill": _element(quantity, "fill", field="quantity"), "label": "Quantity"}
    pickup = {"choose": {
        "Pickup A": _element(a, "choose", field="pickup", label="Pickup A", value="A"),
        "Pickup B": _element(b, "choose", field="pickup", label="Pickup B", value="B"),
    }}
    page.update(columns=["choose", "sku", "item", "stock", "unit", "shipping"], rows=rows,
                current=current.copy(), fields=[fill, pickup] if quantity_first else [pickup, fill])
    if more:
        page.update(more_rows=True, scroll=_element(controls[-2], "scroll", label="More rows"))
    page["request_review"] = _element(controls[-1], "request_review", label="Review order")


def restore(view: dict) -> dict:
    """Reverse only the generated lab layout. Never infer missing values or repair conflicts."""
    keys = {"page", "revision", "controls"}
    _require(type(view) is dict and keys <= view.keys())
    title, controls = view["page"], view["controls"]
    _require(title in ("Lab supplies", "Review order", "Saved order", "No saved order"))
    _require(type(controls) is list and len(controls) <= 8)
    seen = set()
    for control in controls:
        _require(type(control) is dict)
        eid = _code(control.get("element"), r"e[0-9a-f]{6}")
        _require(eid not in seen)
        seen.add(eid)
    page = dict(title=title, revision=_code(view["revision"], r"r[0-9a-f]{12}"))
    if "untrusted_page_notice" in view:
        keys.add("untrusted_page_notice")
        _require(type(view["untrusted_page_notice"]) is str)
        page["page_notice"] = view["untrusted_page_notice"]

    if title == "Lab supplies":
        _require(view.keys() == keys | {"current_values", "more_rows"})
        _form(page, view["current_values"], view["more_rows"], controls)
        return page

    keys.update(("requested_order", "save_attempted"))
    _require(keys <= view.keys() and type(view["save_attempted"]) is bool)
    page.update(requested=_order(view["requested_order"]), attempted=view["save_attempted"])
    if title == "Review order":
        keys.update(("visible_review", "owner_decision", "current_revision"))
        if "last_event" in view:
            keys.add("last_event")
            _require(view["last_event"] in ("browser_timeout", "phone_reconnected_without_ack"))
            page["last_event"] = view["last_event"]
        _require(view.keys() == keys and view["owner_decision"] in _DECISIONS)
        _require(type(view["current_revision"]) is bool)
        _require(len(controls) == 1 + int(page["attempted"]))
        page.update(review=_order(view["visible_review"]), decision=view["owner_decision"],
                    current_revision=view["current_revision"],
                    request_save=_element(controls[0], "request_save", label="Save order"))
        if page["attempted"]:
            page.update(receipt_link=True, inspect=_element(controls[1], "inspect", label="Look up the saved order"))
    else:
        _require(not controls and page["attempted"])
        if title == "Saved order":
            keys.add("visible_receipt")
            page["receipt"] = _order(view.get("visible_receipt"), receipt=True)
        _require(view.keys() == keys)
    return page
