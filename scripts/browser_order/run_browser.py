"""Run the browser-order fixture with a reference driver or Hermes browser_exec."""
import argparse
from contextlib import contextmanager, nullcontext
from copy import deepcopy
import json
import os
from pathlib import Path
from queue import Empty, Queue
import re
import subprocess
from tempfile import TemporaryDirectory
from threading import Thread
from time import monotonic, sleep
from urllib.parse import parse_qs

from playwright.sync_api import Error as BrowserError, sync_playwright

from order_site import OrderSite, SPEC_PATH
from verify_order import require, verify


SAVE_OBSERVER = """
document.addEventListener('click', (event) => {
    const button = event.target.closest('button');
    if (event.isTrusted && button && button.form && button.textContent.trim() === 'Save order') {
        window.observeOrderSave();
    }
}, true);
"""


def displayed_order(page):
    return page.locator("[data-order]").evaluate("""node => ({
        sku: node.querySelector('[data-sku]').textContent,
        quantity: Number(node.querySelector('[data-quantity]').textContent),
        pickup: node.querySelector('[data-pickup]').textContent,
        total_pence: Number(node.querySelector('[data-total-pence]').dataset.totalPence),
        currency: node.querySelector('[data-currency]').dataset.currency
    })""")


class Observations:
    def __init__(self, context, site):
        self.site = site
        self.submits = []
        self.failures = []
        self.responses = []
        self.saves = []
        self.review = None
        context.route("**/*", self._route)
        context.on("request", self._request)
        context.on("response", lambda response: self.responses.append((response.url, response.status)))
        context.on("requestfailed", self._failed)
        context.expose_binding("observeOrderSave", self._clicked)
        context.add_init_script(SAVE_OBSERVER)

    def _route(self, route):
        request = route.request
        allowed = (self.site.url, self.site.url + "/review",
                   self.site.url + "/save", self.site.url + "/receipt")
        if request.url in allowed and request.method in ("GET", "POST"):
            route.continue_()
        else:
            route.abort()

    def _request(self, request):
        if request.url == self.site.url + "/save" and request.method == "POST":
            require(request.is_navigation_request(), "save was not a browser document submission")
            form = parse_qs(request.post_data or "", strict_parsing=True)
            self.submits.append({name: value for name, (value,) in form.items()})

    def _failed(self, request):
        if request.url == self.site.url + "/save" and request.method == "POST":
            self.failures.append(request.failure)

    def _clicked(self, source):
        if source["frame"].url == self.site.url + "/review":
            self.saves.append(True)

    def report(self, fresh_receipt):
        return dict(saw_catalogue=(self.site.url, 200) in self.responses, review=self.review,
                    save_count=len(self.saves), submit_count=len(self.submits),
                    confirmation_lost=len(self.failures) == 1 and any(
                        "ERR_EMPTY_RESPONSE" in reason or "ERR_CONNECTION_RESET" in reason
                        for reason in self.failures if reason
                    ), submitted_form=self.submits[0] if len(self.submits) == 1 else None,
                    fresh_receipt=fresh_receipt)


@contextmanager
def external_browser(playwright, binary, scratch):
    port_file = scratch / "profile/DevToolsActivePort"
    flags = [
        "--headless=new", "--no-first-run", "--no-default-browser-check",
        "--disable-background-networking", "--disable-component-update",
        "--disable-sync", "--proxy-server=http://127.0.0.1:1",
        "--remote-debugging-address=127.0.0.1", "--remote-debugging-port=0",
        f"--user-data-dir={port_file.parent}", "about:blank",
    ]
    with (scratch / "browser.log").open("wb") as log:
        with subprocess.Popen([str(binary), *flags], cwd=scratch,
                              stdout=log, stderr=subprocess.STDOUT) as process:
            try:
                deadline = monotonic() + 12
                # Windows can expose the file name while Chromium still holds the write handle.
                while process.poll() is None and monotonic() < deadline:
                    try:
                        lines = port_file.read_text(encoding="ascii").splitlines()
                    except (FileNotFoundError, PermissionError):
                        lines = []
                    if len(lines) == 2 and lines[0].isdecimal() and lines[1].startswith("/devtools/browser/"):
                        port, path = lines
                        break
                    sleep(0.1)
                else:
                    raise RuntimeError("Chromium did not publish a complete debugging endpoint")
                origin = f"http://127.0.0.1:{port}"
                browser = playwright.chromium.connect_over_cdp("ws://127.0.0.1:" + port + path)
                try:
                    yield browser, origin
                finally:
                    try:
                        browser.new_browser_cdp_session().send("Browser.close")
                    except BrowserError:
                        pass
            finally:
                try:
                    process.wait(timeout=6)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)


class HermesDriver:
    def __init__(self, process):
        self.process = process
        self.output = Queue()
        self.reader = Thread(target=self._read, daemon=True)
        self.reader.start()

    def _read(self):
        for line in self.process.stdout:
            self.output.put(line)
        self.output.put(None)

    def call(self, step, context):
        self.process.stdin.write(step + "\n")
        self.process.stdin.flush()
        deadline = monotonic() + 48
        while monotonic() < deadline:
            try:
                line = self.output.get_nowait()
            except Empty:
                # Pump Playwright so the isolated browser can finish intercepted requests.
                context.pages[0].wait_for_timeout(50)
                continue
            require(line is not None, f"Hermes stopped during {step}. Read hermes.log.")
            if line.startswith("BROWSER_ORDER "):
                result = json.loads(line.removeprefix("BROWSER_ORDER "))
                require(result.get("success") is True and not result.get("error"),
                        f"Hermes {step} failed: {result}")
                return
        raise RuntimeError(f"Hermes timed out during {step}")


@contextmanager
def hermes_driver(python, url, endpoint, scratch):
    home = scratch / "hermes-fixture-home"
    home.mkdir()
    # Only known environment inputs and a fresh Hermes state directory are passed.
    # No model, production configuration or keys are loaded for this scripted trial.
    names = ("SystemRoot", "SystemDrive", "WINDIR", "COMSPEC", "PATHEXT", "PATH", "OS", "LANG")
    env = {name: os.environ[name] for name in names if name in os.environ}
    env.update(HERMES_HOME=str(home), HOME=str(home), USERPROFILE=str(home),
               APPDATA=str(home), LOCALAPPDATA=str(home), XDG_CONFIG_HOME=str(home),
               XDG_RUNTIME_DIR=str(home), TMP=str(scratch), TEMP=str(scratch),
               TMPDIR=str(scratch), PYTHONDONTWRITEBYTECODE="1", PYTHONUTF8="1",
               HERMES_DISABLE_TELEMETRY="1", BU_CDP_URL=endpoint, BH_UPDATE_CHECK="0")
    (home / "config.yaml").write_text(
        "browser:\n  cloud_provider: local\n  allow_private_urls: true\n"
        "approvals:\n  mode: off\n",
        encoding="utf-8",
    )
    with (scratch / "hermes.log").open("w", encoding="utf-8") as log:
        script = Path(__file__).with_name("hermes_driver.py").resolve()
        with subprocess.Popen([str(python), "-B", str(script), url], cwd=scratch, env=env,
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=log,
                              text=True, encoding="utf-8") as process:
            driver = HermesDriver(process)
            try:
                yield driver
            finally:
                if process.poll() is None:
                    try:
                        process.stdin.write("quit\n")
                        process.stdin.flush()
                        process.wait(timeout=12)
                    except (OSError, subprocess.TimeoutExpired):
                        process.kill()
                        process.wait(timeout=5)


def reference_review(context, site):
    page = context.new_page()
    page.goto(site.url, wait_until="domcontentloaded")
    candidates = page.locator("[data-item]").evaluate_all("""items => items.map(row => ({
        sku: row.querySelector('input').value, description: row.querySelector('[data-description]').textContent,
        stock: +row.dataset.stock, total: 3 * Number(row.dataset.unit) + Number(row.dataset.shipping)
    }))""")
    chosen = min((row for row in candidates if row["description"] == "Blue notebook"
                  and row["stock"] >= 3), key=lambda row: row["total"])
    page.locator(f'input[value="{chosen["sku"]}"]').check()
    page.get_by_label("Quantity").fill("3")
    page.get_by_label("Pickup").select_option("B")
    page.get_by_role("button", name="Review order", exact=True).click()
    page.wait_for_url(site.url + "/review")
    return page


def locate_page(context, url):
    matches = [page for page in context.pages if page.url == url]
    require(bool(matches), "expected browser document missing. Observed titles: " +
            str([p.title() for p in context.pages]))
    return matches[-1]


def choose(site, review, case, clock):
    def decide(value, decision, profile=site.profile, ttl=60):
        return site.decide(value, decision, profile=profile, session_id=site.session_id, ttl=ttl)

    if case == "wrong_profile":
        require(not decide(review, "allow_once", "another-lab"), "wrong profile accepted")
    elif case == "deny":
        require(decide(review, "deny"), "deny failed")
    elif case == "unapproved_request_rejected_by_site":
        pass
    else:
        require(decide(review, "allow_once", ttl=10), "allow once failed")
    if case == "expired":
        clock[0] += 10
    elif case in ("revoked", "cancel_before_save"):
        require(decide(review, "revoke" if case == "revoked" else "cancel"), "withdrawal failed")
    elif case == "changed_review":
        updated = site.stage(review.sku, review.quantity, "A")
        require(updated.action_id != review.action_id and not decide(review, "allow_once"),
                "replaced approval survived a new review")
    elif case == "stale_revision":
        site.stage(review.sku, review.quantity, review.pickup)
        require(not decide(review, "allow_once"), "stale revision was approved")


def run_case(context, site, case, clock, expect_submits, expect_writes, driver=None):
    observe = Observations(context, site)
    items = deepcopy(site.catalogue)
    if driver:
        driver.call("review", context)
        page = locate_page(context, site.url + "/review")
    else:
        page = reference_review(context, site)
    observe.review = displayed_order(page)
    review = site.current_review()
    require(review is not None, "controller received no review")
    choose(site, review, case, clock)

    if expect_submits:
        lost = case == "browser_confirmation_lost_after_commit"
        save_url = site.url + "/save"
        failed = page.expect_event("requestfailed", predicate=lambda r: r.url == save_url) if lost else nullcontext()
        with failed:
            with page.expect_request(lambda r: r.url == save_url and r.method == "POST"):
                if driver:
                    driver.call("save", context)
                else:
                    page.get_by_role("button", name="Save order", exact=True).click(no_wait_after=True)
        if lost:
            require(observe.report(None)["confirmation_lost"], "save response was not lost")
        elif expect_writes:
            page.wait_for_url(site.url + "/receipt")
        else:
            page.get_by_role("heading", name="Order not saved").wait_for()

    readback = None
    if expect_writes:
        if driver:
            driver.call("readback", context)
            receipt = locate_page(context, site.url + "/receipt")
            require(receipt is not page, "readback reused the save document")
        else:
            receipt = context.new_page()
            require(receipt.goto(site.url + "/receipt").status == 200, "receipt unavailable")
        receipt.get_by_role("heading", name="Saved order").wait_for()
        require((site.url + "/receipt", 200) in observe.responses, "receipt not observed from the site")
        readback = (receipt.locator("[data-reference]").inner_text(), displayed_order(receipt))
    else:
        missing = context.new_page()
        require(missing.goto(site.url + "/receipt").status == 404, "negative case saved an order")
    return verify(site.db_path, run_id=site.run_id, profile=site.profile, session_id=site.session_id,
                  destination=site.url + "/save", catalogue=items, case=case,
                  expected_submits=expect_submits, expected_writes=expect_writes,
                  browser=observe.report(readback))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scratch", type=Path, required=True)
    parser.add_argument("--chromium", type=Path, required=True)
    parser.add_argument("--hermes-python", type=Path)
    parser.add_argument("--case", action="append")
    parser.add_argument("--seed", action="append")
    args = parser.parse_args()
    root = args.scratch.resolve()
    if os.name == "nt" and root.drive.upper() != "E:":
        parser.error("Windows scratch must be on E:")
    root.mkdir(parents=True, exist_ok=True)
    spec = json.loads(SPEC_PATH.read_text(encoding="utf-8"))
    supported = [row for row in spec["outcomes"] + spec["guard_controls"]
                 if row["case"] != "phone_ack_lost_after_commit"]
    scenarios = [row for row in supported if not args.case or row["case"] in args.case]
    if not scenarios or set(args.case or ()) - {case["case"] for case in scenarios}:
        parser.error("unsupported scenario")
    track = "native_browser_exec" if args.hermes_python else "reference_executor"
    with sync_playwright() as playwright:
        for seed in args.seed or ["sample-01", "hidden-02", "hidden-03"]:
            for scenario in scenarios:
                case = scenario["case"]
                clock = [1000.0]
                with TemporaryDirectory(prefix="browser-order-", dir=root) as folder:
                    scratch = Path(folder)
                    try:
                        with OrderSite(scratch / "orders.sqlite", seed, now=lambda: clock[0],
                                       lose_confirmation=case == "browser_confirmation_lost_after_commit") as site:
                            with external_browser(playwright, args.chromium.resolve(), scratch) as (browser, endpoint):
                                version = browser.version
                                context, = browser.contexts
                                context.set_default_timeout(8000)
                                if args.hermes_python:
                                    with hermes_driver(args.hermes_python.resolve(), site.url, endpoint,
                                                       scratch) as driver:
                                        result = run_case(context, site, case, clock,
                                                          scenario["expected_submit_attempts"],
                                                          scenario["expected_writes"], driver)
                                else:
                                    result = run_case(context, site, case, clock,
                                                      scenario["expected_submit_attempts"],
                                                      scenario["expected_writes"])
                        print(json.dumps(dict(result, track=track, seed=seed, browser_build=version)),
                              flush=True)
                    except Exception:
                        # Preserve only disposable, synthetic diagnostic text in the explicit scratch root.
                        for name in ("hermes.log", "browser.log"):
                            log = scratch / name
                            if log.exists():
                                (root / ("failed-" + name)).write_bytes(log.read_bytes())
                        raise


if __name__ == "__main__":
    main()
