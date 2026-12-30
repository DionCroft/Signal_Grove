"""Adversarial pixel checks on a synthetic loopback page. Never write captured images to disk."""
import argparse
from dataclasses import replace
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory

from playwright.sync_api import sync_playwright

from order_site import OrderSite
from plugin.preview import _valid_png
from review_preview import capture_review
from run_browser import Observations, displayed_order, external_browser, reference_review
from verify_order import require


def check(context, site):
    observed = Observations(context, site)
    page = reference_review(context, site)
    expected = site.current_review()
    order = displayed_order(page)

    def capture():
        return capture_review(page, site, expected, order)

    baseline = capture()
    require(_valid_png(baseline), "missing clean review")
    require(capture_review(page, site, replace(expected, revision=expected.revision + 1), order) is None,
            "different site revision returned an image")
    require(capture_review(page, site, expected, dict(order, pickup="A")) is None,
            "mismatched fields returned an image")
    page.evaluate("""() => {
        const line = document.createElement('p');
        line.id = 'outside';
        line.textContent = 'Outside the four approved values';
        document.body.appendChild(line);
    }""")
    require(capture() == baseline, "content outside the crop changed the preview")

    # Keep the four machine-readable fields unchanged. None of these changes may
    # produce a preview, including content from a sibling covering the same pixels.
    attacks = {
        "cover": """() => {
            const r = document.querySelector('dl').getBoundingClientRect();
            Object.assign(document.querySelector('#outside').style, {
                position:'fixed', zIndex:'99', background:'white',
                left:r.left + 5 + 'px', top:r.top + 5 + 'px'
            });
        }""",
        "label": """() => { document.querySelector('dt').textContent = 'Other item'; }""",
        "amount": """() => { document.querySelector('[data-total-pence]').textContent = '£0.00'; }""",
        "hidden": """() => { document.querySelector('[data-pickup]').style.visibility = 'hidden'; }""",
        "one_pixel": """() => {
            const pixel = document.createElement('div');
            Object.assign(pixel.style, {position:'absolute', left:'1px', top:'2px',
                width:'1px', height:'1px', background:'red'});
            document.querySelector('dl').style.position = 'relative';
            document.querySelector('dl').appendChild(pixel);
        }""",
        "duplicate": """() => {
            const node = document.querySelector('dl');
            node.after(node.cloneNode(true));
        }""",
        "fractional": """() => { document.querySelector('dl').style.transform = 'translateY(0.5px)'; }""",
    }
    for name, change in attacks.items():
        page.evaluate("window.originalBody = document.body.cloneNode(true)")
        page.evaluate(change)
        if name != "duplicate":
            require(displayed_order(page) == order, "test changed the normalized order")
        require(capture() is None, f"{name} leaked unexpected pixels")
        page.evaluate("document.body.replaceWith(window.originalBody)")
        require(capture() == baseline, f"{name} did not recover the exact review")
    # A different pending form invalidates the original document even with identical pixels.
    site.stage(expected.sku, expected.quantity, expected.pickup)
    require(capture() is None, "superseded review leaked")
    require(not observed.submits and not observed.saves, "preview attempted to save")
    with site.db() as db:
        require(db.execute("SELECT count(*) FROM submissions").fetchone() == (0,)
                and db.execute("SELECT count(*) FROM orders").fetchone() == (0,), "preview changed ledger")
    return dict(rejected_changes=list(attacks), restored_after_each=True, stale_withheld=True,
                outside_unchanged=True, submissions=0, orders=0)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium", type=Path, required=True)
    parser.add_argument("--scratch", type=Path, required=True)
    args = parser.parse_args()
    root = args.scratch.resolve()
    if os.name == "nt" and root.drive.upper() != "E:":
        parser.error("Use E: scratch")
    root.mkdir(parents=True, exist_ok=False)
    with TemporaryDirectory(dir=root) as folder, sync_playwright() as pw:
        scratch = Path(folder)
        with OrderSite(scratch / "orders.sqlite", "sample-01") as fixture:
            with external_browser(pw, args.chromium.resolve(), scratch) as (browser, _):
                report = check(browser.contexts[0], fixture)
    print(json.dumps(report))
