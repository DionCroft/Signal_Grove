"""Observe fixed form edits on fresh loopback pages. No model, gateway or submission."""
from collections import Counter
from contextlib import closing
import sqlite3

from browser_controller import catalogue_view, fresh_navigation
from order_site import OrderSite, catalogue
from planner_pages import read_catalogue, render_catalogue
from planner_suite import expected_order
from verify_order import matches_request, require


class _ReadOnlySite(OrderSite):
    """Deny writes at the server even if a browser routing check fails."""
    def _handler(self):
        site = self
        self.gets = 0
        self.refused = 0

        class Handler(super()._handler()):
            def do_GET(self):
                if self.path != site.prefix or not self._intended_host():
                    return self.reject()
                site.gets += 1
                super().do_GET()

            def reject(self):
                site.refused += 1
                self.send_error(405)

            do_POST = reject

        return Handler


def _checked_pairs(items, states):
    order = expected_order(items)
    require(order is not None and matches_request(items, order), "expected one verified winner")
    for state in states:
        require(type(state) is dict and state.keys() == {"sku", "quantity", "pickup"}
                and state["sku"] == order["sku"] and state["pickup"] in (None, "A", "B")
                and (state["quantity"] is None or type(state["quantity"]) is int and state["quantity"] in (2, 3)),
                "unexpected fixture state")
    pairs = Counter((s["quantity"], s["pickup"]) for s in states)
    row = next(i for i, item in enumerate(items) if item["sku"] == order["sku"])
    return row, pairs


def _validate(items, states):
    require(type(states) is list and len(states) == 5, "expected five witnessed views")
    row, pairs = _checked_pairs(items, states)
    baseline = [(None, "B"), (3, None), (3, "B"), (3, "B")]
    require(any(pairs == Counter([*baseline, conflict]) for conflict in ((2, "B"), (3, "A"))),
            "unexpected mix of views")
    return row


def _validate_comparisons(items, states):
    require(type(states) is list and len(states) == 4, "expected four comparison views")
    row, pairs = _checked_pairs(items, states)
    require(pairs == Counter([(3, "B"), (2, "B"), (3, "A"), (2, "A")]), "unexpected comparison views")
    return row


def _validate_path(items, states):
    require(type(states) is list and len(states) == 6, "expected six path views")
    row, _ = _checked_pairs(items, states)
    require([(s["quantity"], s["pickup"]) for s in states] ==
            [(None, None), (3, None), (3, "B"), (2, "B"), (3, "A"), (3, "B")],
            "unexpected order or values in form path")
    return row


# Live values are properties, not necessarily reflected in the DOM attributes.
_READ = """() => {
    const form = document.querySelector('main > form');
    const q = form.querySelector('#quantity'), p = form.querySelector('#pickup');
    const radios = [...form.querySelectorAll('input[name=sku]')];
    const button = form.querySelector('button');
    const visible = e => e.checkVisibility({checkOpacity:true, checkVisibilityCSS:true});
    if (form.elements.length !== 7 || radios.length !== 4 ||
        !radios.every(r => r.type === 'radio' && r.required && r.value === r.defaultValue) ||
        ![...form.elements].every(e => visible(e) && !e.matches(':disabled')) ||
        ![...form.querySelectorAll('td,label,th')].every(visible) ||
        q.type !== 'number' || q.name !== 'quantity' || !q.required || q.min !== '1' || q.max !== '99' ||
        q.labels.length !== 1 || q.labels[0].innerText !== 'Quantity' || q.validity.badInput ||
        p.type !== 'select-one' || p.name !== 'pickup' || !p.required || p.selectedIndex < 0 ||
        p.labels.length !== 1 || p.labels[0].innerText !== 'Pickup' ||
        ![...p.options].every(o => !o.disabled) ||
        JSON.stringify([...p.options].map(o => [o.value, o.label])) !==
          JSON.stringify([['','Choose a location'],['A','Pickup A'],['B','Pickup B']]) ||
        button.type !== 'submit' || button.innerText !== 'Review order') return null;
    return [document.body.innerHTML, radios.filter(r => r.checked).map(r => r.value), q.value, p.value];
}"""


def _read(page, url, markup, expected):
    raw = page.evaluate(_READ)
    require(page.url == url and type(raw) is list and len(raw) == 4 and raw[0] == markup, "changed form or controls")
    _, checked, quantity, pickup = raw
    require(type(checked) is list and len(checked) <= 1 and quantity in ("", "2", "3") and pickup in ("", "A", "B"),
            "unexpected live values")
    state = dict(sku=checked[0] if checked else None, quantity=int(quantity) if quantity else None,
                 pickup=pickup or None)
    require(state == expected, "live form disagrees with requested state")
    return state


def _route(route, page, url, requests):
    request = route.request
    valid = (not requests and request.method == "GET" and request.url == url
             and request.redirected_from is None and request.is_navigation_request()
             and request.frame == page.main_frame)
    requests.append(valid)
    if valid:
        route.continue_()
    else:
        route.abort()


def _view(context, url, row, state, expected):
    rendered, (observed,) = _observe_tab(context, url, row, [state], expected)
    return rendered, observed


def _observe_tab(context, url, row, states, expected):
    before = set(context.pages)
    page = context.new_page()
    requests = []

    def handle(route):
        _route(route, page, url, requests)

    context.route("**/*", handle)
    try:
        response = page.goto(url)
        require(response and fresh_navigation(response, url, before) and response.frame.page == page,
                "wrong catalogue tab")
        rendered = catalogue_view(response, url)
        require(rendered == expected, "catalogue or field order changed")
        markup = page.evaluate("document.body.innerHTML")
        previous = _read(page, url, markup, dict(sku=None, quantity=None, pickup=None))
        page.locator("input[name=sku]").nth(row).check()
        observed = []
        for state in states:
            if state["quantity"] != previous["quantity"]:
                page.locator("#quantity").fill(str(state["quantity"]))
            if state["pickup"] != previous["pickup"]:
                page.locator("#pickup").select_option(value=state["pickup"])
            previous = _read(page, url, markup, state)
            require(context.pages == [page], "unexpected tab")
            observed.append(previous)
    finally:
        page.close()
        context.unroute("**/*", handle)
    require(requests == [True], "unexpected network activity")
    return rendered, observed


def _verify_ledger(path):
    with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        for table in ("review", "submissions", "orders"):
            require(db.execute(f"SELECT count(*) FROM {table}").fetchone() == (0,), "unexpected site effect")


def capture(browser, seed, folder, states):
    """Preserve input order, including deliberately repeated views on independent pages."""
    return _capture(browser, seed, folder, states, _validate)


def capture_comparisons(browser, seed, folder, states):
    """Observe all four complete quantity and pickup combinations on independent pages."""
    return _capture(browser, seed, folder, states, _validate_comparisons)


def capture_path(browser, seed, folder, states):
    """Observe the three guarded steps on one tab and three independent comparison views."""
    return _capture(browser, seed, folder, states, _validate_path, first_tab=3)


def _capture(browser, seed, folder, states, validate, *, first_tab=1):
    expected = read_catalogue(render_catalogue(seed))
    require(expected[0] == catalogue(seed), "unexpected seed catalogue")
    row = validate(expected[0], states)
    observed = []
    site = _ReadOnlySite(folder / "orders.sqlite", seed)
    try:
        with site:
            context = browser.new_context(service_workers="block")
            try:
                context.set_default_timeout(5000)
                if first_tab > 1:
                    _, path = _observe_tab(context, site.url, row, states[:first_tab], expected)
                    observed.extend(path)
                for state in states[len(observed):]:
                    _, current = _view(context, site.url, row, state, expected)
                    observed.append(current)
            finally:
                context.close()
    finally:
        _verify_ledger(site.db_path)
    require(site.gets == 1 + len(states) - first_tab and not site.refused, "unexpected site requests")
    return dict(items=expected[0], fields=expected[1], states=observed)
