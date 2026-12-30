"""Read only the disposable fixture's two exact HTML fragments.

All returned fields come from text nodes. Round-trip the typed values through
the site renderer to reject conflicting metadata, extra controls or hidden
content. This is deliberately limited to the lab's markup.
"""
from html.parser import HTMLParser
import re
from types import SimpleNamespace

from order_site import OrderSite, catalogue


_SKU = r"(?:B[1-3]|G1|N[0-9]{3})"
_MAX_PENCE = 999_999
_PICKUP = ["Pickup", "Choose a location", "Pickup A", "Pickup B"]


class _Text(HTMLParser):
    def __init__(self):
        super().__init__()
        self.values = []

    def handle_data(self, data):
        self.values.append(data)


def _text(html):
    if type(html) is not str or not 1 <= len(html) <= 4096 or "<!" in html:
        raise ValueError("Expected a bounded lab fragment")
    parser = _Text()
    parser.feed(html)
    parser.close()
    return parser.values


def _price(label):
    match = re.fullmatch(r"£(0|[1-9][0-9]{0,4})\.([0-9]{2})", label)
    if not match:
        raise ValueError("Expected a GBP amount with two decimal places")
    pence = 100 * int(match[1]) + int(match[2])
    if pence > _MAX_PENCE:
        raise ValueError("Amount outside the lab range")
    return pence


def _catalogue(items, seed, prefix):
    view = SimpleNamespace(catalogue=items, seed=seed, prefix=prefix, _money=OrderSite._money)
    return OrderSite._catalogue_page(view)


def render_catalogue(seed: str) -> str:
    if type(seed) is not str:
        raise ValueError("Expected a string seed")
    return _catalogue(catalogue(seed), seed, "/lab/" + "0" * 32)


def read_catalogue(html: str) -> tuple[list[dict], list[str]]:
    text = _text(html)
    if (len(text) != 31 or text[:4] != ["Item", "In stock", "Unit price", "Shipping per order"]
            or text[-2:] != ["Review order", "Look up the saved order"]):
        raise ValueError("Unexpected catalogue labels or number of rows")
    if text[-7:-2] == ["Quantity", *_PICKUP]:
        fields = ["quantity", "pickup"]
    elif text[-7:-2] == [*_PICKUP, "Quantity"]:
        fields = ["pickup", "quantity"]
    else:
        raise ValueError("Unexpected catalogue fields or pickup choices")

    items = []
    for offset in range(4, 24, 5):
        description, label, stock, unit, shipping = text[offset:offset + 5]
        sku = re.fullmatch(r" \((" + _SKU + r")\)", label)
        if (not sku or description not in ("Blue notebook", "Green notebook")
                or not re.fullmatch(r"0|[1-9][0-9]?", stock)):
            raise ValueError("Invalid catalogue row")
        items.append(dict(sku=sku[1], description=description, stock=int(stock),
                          unit_pence=_price(unit), shipping_pence=_price(shipping)))
    if len({item["sku"] for item in items}) != len(items):
        raise ValueError("Ambiguous item identifier")

    # The prefix and form layout are structural only. Fixed seeds 0 and 1
    # exercise the two layouts without needing the seed that supplied the page.
    prefix = re.match(r'<form method="post" action="(/lab/[a-f0-9]{32})/review">', html)
    if not prefix or not any(html == _catalogue(items, layout, prefix[1]) for layout in (0, 1)):
        raise ValueError("Catalogue markup disagrees with its visible fields")
    return items, fields


def render_order(order: dict) -> str:
    if (type(order) is not dict or set(order) != {"sku", "quantity", "pickup", "currency", "total_pence"}
            or type(order["sku"]) is not str or not re.fullmatch(_SKU, order["sku"])
            or type(order["quantity"]) is not int or not 1 <= order["quantity"] <= 99
            or type(order["pickup"]) is not str or order["pickup"] not in ("A", "B")
            or type(order["currency"]) is not str or order["currency"] != "GBP"
            or type(order["total_pence"]) is not int or not 0 <= order["total_pence"] <= _MAX_PENCE):
        raise ValueError("Invalid lab order")
    return OrderSite._order_fields(SimpleNamespace(_money=OrderSite._money), SimpleNamespace(**order))


def read_order(html: str) -> dict:
    text = _text(html)
    if (len(text) != 8 or text[::2] != ["Item", "Quantity", "Pickup", "Total"]
            or not re.fullmatch(r"[1-9][0-9]?", text[3])):
        raise ValueError("Unexpected order labels or quantity")
    order = dict(sku=text[1], quantity=int(text[3]), pickup=text[5], total_pence=_price(text[7]), currency="GBP")
    if html != render_order(order):
        raise ValueError("Order markup disagrees with its visible fields")
    return order
