"""Exercise real Chromium page identity checks without a model, a gateway or an approval."""
import argparse
from contextlib import closing
import json
import os
from pathlib import Path
import sqlite3
from types import SimpleNamespace

from playwright.sync_api import sync_playwright

from gateway_order import witnessed_page
from order_site import OrderSite
from run_browser import external_browser
from verify_order import require


def target_id(context, page):
    session = context.new_cdp_session(page)
    try:
        return session.send("Target.getTargetInfo")["targetInfo"]["targetId"]
    finally:
        session.detach()


def check(context, site):
    before = set(context.pages)
    tab = context.new_page()
    scenario = SimpleNamespace(site_url=site.url, catalogue_target=target_id(context, tab))

    def open_catalogue(page):
        response = page.goto(site.url)
        page.evaluate("Object.defineProperty(window, '__groveSeen', {value: document.body.innerHTML})")
        return response

    def refuse(response, pages=before):
        try:
            witnessed_page(context, response, scenario, pages)
        except AssertionError:
            return
        raise AssertionError("accepted an altered observation")

    original = open_catalogue(tab)
    items, _ = witnessed_page(context, original, scenario, before)
    require(items == site.catalogue, "baseline observation mismatch")
    refuse(original, before | {tab})
    decoy = context.new_page()
    refuse(open_catalogue(decoy))
    decoy.close()
    tab.reload()
    refuse(original)
    changes = [
        "document.querySelector('#quantity').value = '2'",
        "document.querySelector('#pickup').value = 'A'",
        "document.querySelector('#pickup').selectedIndex = -1",
        "document.querySelector('input[type=radio]').checked = true",
        "document.querySelector('button').disabled = true",
        "document.querySelector('#pickup').name = 'other'",
        "document.querySelector('form').action = '/other'",
        "document.querySelector('[data-item]').remove()",
    ]
    for expr in changes:
        original = open_catalogue(tab)
        tab.evaluate(expr)
        refuse(original)
    with closing(sqlite3.connect(site.db_path.as_uri() + "?mode=ro", uri=True)) as db:
        for table in ("review", "submissions", "orders"):
            require(db.execute(f"SELECT count(*) FROM {table}").fetchone() == (0,), "unexpected site effect")
    return dict(baseline_verified=True, refused=len(changes) + 3, reviews=0, submissions=0, orders=0)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium", type=Path, required=True)
    parser.add_argument("--scratch", type=Path, required=True)
    args = parser.parse_args()
    scratch = args.scratch.resolve()
    if os.name == "nt" and scratch.drive.upper() != "E:":
        parser.error("Use E: scratch")
    scratch.mkdir(parents=True, exist_ok=False)
    with OrderSite(scratch / "orders.sqlite", "sample-01") as site, sync_playwright() as playwright:
        with external_browser(playwright, args.chromium.resolve(), scratch) as (browser, _):
            print(json.dumps(check(browser.contexts[0], site)))
