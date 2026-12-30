"""Optional in-memory still of the lab's witnessed order sheet. Never capture the whole page."""
import re

from playwright.sync_api import Error as BrowserError

from order_site import SHEET_STYLE


def _reference(order):
    # Only fixed markup and four narrowly typed values can enter the comparison page.
    # Do not reuse markup, computed styles, text, images or links from the observed DOM.
    if (type(order) is not dict or set(order) != {"sku", "quantity", "pickup", "currency", "total_pence"}
            or type(order["sku"]) is not str or not re.fullmatch("[A-Z][0-9]{1,3}", order["sku"])
            or type(order["quantity"]) is not int or not 1 <= order["quantity"] <= 99
            or order["pickup"] not in ("A", "B") or order["currency"] != "GBP"
            or type(order["total_pence"]) is not int or not 0 <= order["total_pence"] <= 1_000_000):
        return None
    pounds, pence = divmod(order["total_pence"], 100)
    return (
        '<!doctype html><html lang="en"><head><meta charset="utf-8">'
        f'<style>{SHEET_STYLE}</style></head><body><main><h1>Review order</h1>'
        '<dl data-order>'
        f'<dt>Item</dt><dd>{order["sku"]}</dd>'
        f'<dt>Quantity</dt><dd>{order["quantity"]}</dd>'
        f'<dt>Pickup</dt><dd>{order["pickup"]}</dd>'
        f'<dt>Total</dt><dd data-total-pence>£{pounds}.{pence:02d}</dd>'
        '</dl></main></body></html>'
    )


def _sheet(page):
    region = page.locator("main > dl[data-order]")
    if region.count() != 1:
        return None
    box = region.bounding_box(timeout=1500)
    if (not box or (box["width"], box["height"]) != (480, 192)
            or any(box[k] != int(box[k]) for k in ("x", "y"))):
        return None
    return region.screenshot(type="png", scale="css", timeout=2000)


def capture_review(page, site, expected, order):
    """Return only the actual browser crop, and only on a byte-for-byte match."""
    template = _reference(order)
    if template is None or any(getattr(expected, key) != value for key, value in order.items()):
        return None
    try:
        if page.url != site.url + "/review" or expected != site.current_review():
            return None
        actual = _sheet(page)
        if (not actual or len(actual) > 24_576 or int.from_bytes(actual[16:20], "big") != 480
                or int.from_bytes(actual[20:24], "big") != 192):
            return None
        # An overlay, pseudo-element, changed font, sibling or corrupted crop cannot
        # be made safe by checking the visible text alone. Compare the final raster.
        clean = page.context.browser.new_context(service_workers="block", offline=True)
        try:
            reference = clean.new_page()
            reference.set_content(template, timeout=2000)
            if actual != _sheet(reference):
                return None
        finally:
            clean.close()
        if page.url == site.url + "/review" and expected == site.current_review():
            return actual
    except BrowserError:
        # Typed review is independent of preview support.
        return None
    return None
