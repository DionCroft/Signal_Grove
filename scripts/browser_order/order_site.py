"""Disposable loopback order site. Approval and fault controls are Python-only."""
from base64 import b64encode
from contextlib import contextmanager
from dataclasses import asdict, dataclass
from hashlib import sha256
from html import escape
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from random import Random
import json
import re
import socket
import sqlite3
from threading import Thread
from time import time
from urllib.parse import parse_qs
from uuid import uuid4


SPEC_PATH = Path(__file__).resolve().parents[2] / "docs/contracts/browser-order-v1.json"


# The order sheet is a fixed-size region on the real review and receipt pages.
# Keep all other page details, links and actions outside that region.
SHEET_STYLE = """
main > h1 { line-height: 40px; margin: 20px 0; }
dl[data-order] {
  box-sizing: border-box; width: 480px; height: 192px; padding: 16px 24px;
  display: grid; grid-template-columns: 1fr 1fr; grid-template-rows: 27px 48px 32px 45px;
  border: 4px solid #133e36; color: #f9f6dd; background: #143e36;
  background-image: linear-gradient(#396057,#396057), linear-gradient(#396057,#396057),
                    linear-gradient(#f1c877,#f1c877);
  background-size: 424px 2px, 2px 132px, 4px 40px;
  background-position: 24px 90px, 235px center, 0 20px; background-repeat: no-repeat;
  font-family: 'Courier New', monospace; font-weight: 700;
}
dl[data-order] dt { color: #a7dabc; font-size: 17px; text-transform: uppercase; letter-spacing: 2px; }
dl[data-order] dd { margin: 0; font-size: 30px; }
dl[data-order] dt:nth-of-type(2), dl[data-order] dd:nth-of-type(2),
dl[data-order] dt:nth-of-type(4), dl[data-order] dd:nth-of-type(4) { grid-column: 2; padding-left: 32px; }
dl[data-order] dt:nth-of-type(1), dl[data-order] dt:nth-of-type(2) { grid-row: 1; }
dl[data-order] dd:nth-of-type(1), dl[data-order] dd:nth-of-type(2) { grid-row: 2; }
dl[data-order] dt:nth-of-type(3), dl[data-order] dt:nth-of-type(4) { grid-row: 3; padding-top: 7px; }
dl[data-order] dd:nth-of-type(3), dl[data-order] dd:nth-of-type(4) { grid-row: 4; }
dl[data-order] dd[data-total-pence] { color: #ffda87; }
"""
STYLE_HASH = b64encode(sha256(SHEET_STYLE.encode("ascii")).digest()).decode("ascii")


def catalogue(seed):
    if seed == "sample-01":
        return json.loads(SPEC_PATH.read_text(encoding="utf-8"))["sample"]["items"]

    random = Random(seed)
    ids = random.sample(range(100, 999), 4)
    totals = random.sample(range(480, 1310), 2)
    items = []
    for index, stock in enumerate((4, 8, 2, 12)):
        unit = random.randint(140, 150) if index < 2 else random.randint(40, 80)
        items.append(dict(
            sku=f"N{ids[index]}",
            description="Green notebook" if index == 3 else "Blue notebook",
            stock=stock,
            unit_pence=unit,
            shipping_pence=totals[index] - unit * 3 if index < 2 else 0,
        ))
    random.shuffle(items)
    return items


@dataclass(frozen=True)
class Review:
    run_id: str
    profile: str
    session_id: str
    action_id: str
    revision: int
    destination: str
    sku: str
    quantity: int
    pickup: str
    total_pence: int
    currency: str = "GBP"


class OrderSite:
    def __init__(self, db_path, seed, *, now=time, lose_confirmation=False,
                 profile="browser-lab", session_id=None):
        self.db_path = Path(db_path).resolve()
        self.seed = seed
        self.now = now
        self.lose_confirmation = lose_confirmation
        self.before_confirmation = None
        self.run_id = uuid4().hex
        self.session_id = session_id if session_id is not None else uuid4().hex
        self.profile = profile
        self.prefix = f"/lab/{self.run_id}"
        self.catalogue = catalogue(seed)
        self.db_path.touch(exist_ok=False)
        with self.db() as db:
            db.executescript("""
                CREATE TABLE run (id TEXT PRIMARY KEY, profile TEXT NOT NULL,
                    session_id TEXT NOT NULL, seed TEXT NOT NULL);
                CREATE TABLE items (sku TEXT PRIMARY KEY, description TEXT NOT NULL,
                    stock INTEGER NOT NULL, unit_pence INTEGER NOT NULL, shipping_pence INTEGER NOT NULL);
                CREATE TABLE review (run_id TEXT PRIMARY KEY, body TEXT NOT NULL, state TEXT NOT NULL,
                    expires REAL);
                CREATE TABLE orders (run_id TEXT PRIMARY KEY, reference TEXT NOT NULL UNIQUE,
                    body TEXT NOT NULL);
                CREATE TABLE submissions (number INTEGER PRIMARY KEY, run_id TEXT NOT NULL,
                    outcome TEXT NOT NULL);
            """)
            db.execute("INSERT INTO run VALUES (?, ?, ?, ?)",
                       (self.run_id, self.profile, self.session_id, seed))
            db.executemany("INSERT INTO items VALUES (:sku,:description,:stock,:unit_pence,:shipping_pence)",
                           self.catalogue)

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), self._handler())
        self.thread = Thread(target=self.server.serve_forever, daemon=True)
        self.origin = f"http://127.0.0.1:{self.server.server_port}"
        self.url = self.origin + self.prefix

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *error):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()

    @contextmanager
    def db(self, *, write=False):
        conn = sqlite3.connect(self.db_path)
        try:
            with conn:
                if write:
                    conn.execute("BEGIN IMMEDIATE")
                yield conn
        finally:
            conn.close()

    def stage(self, sku, quantity, pickup):
        item = next((item for item in self.catalogue if item["sku"] == sku), None)
        if item is None or not 1 <= quantity <= item["stock"] or pickup not in ("A", "B"):
            raise ValueError("Invalid order fields")
        with self.db(write=True) as db:
            row = db.execute("SELECT body, state FROM review WHERE run_id = ?", (self.run_id,)).fetchone()
            if row and row[1] in ("denied", "cancelled", "revoked"):
                raise ValueError("This run is closed")
            if db.execute("SELECT 1 FROM orders WHERE run_id = ?", (self.run_id,)).fetchone():
                raise ValueError("The run is already saved")
            revision = json.loads(row[0])["revision"] + 1 if row else 1
            body = Review(self.run_id, self.profile, self.session_id, uuid4().hex,
                          revision, self.url + "/save", sku, quantity, pickup,
                          quantity * item["unit_pence"] + item["shipping_pence"])
            db.execute("INSERT OR REPLACE INTO review VALUES (?, ?, 'pending', NULL)",
                       (self.run_id, json.dumps(asdict(body), sort_keys=True)))
            return body

    def current_review(self):
        with self.db() as db:
            row = db.execute("SELECT body FROM review WHERE run_id = ?", (self.run_id,)).fetchone()
            return Review(**json.loads(row[0])) if row else None

    def decide(self, review, choice, *, profile, session_id, ttl=60, deadline=None):
        """The controller supplies an authenticated identity and the reviewed values."""
        states = {"allow_once": "approved", "deny": "denied",
                  "cancel": "cancelled", "revoke": "revoked"}
        if choice not in states or not 0 < ttl <= 600:
            raise ValueError("Invalid controller decision")
        if profile != self.profile or session_id != self.session_id or review.run_id != self.run_id:
            return False
        allowed_source = "pending" if choice in ("allow_once", "deny") else "approved"
        with self.db(write=True) as db:
            now = self.now()
            expiry = now + ttl if deadline is None else min(now + ttl, deadline)
            if expiry <= now:
                return False
            update = db.execute("""UPDATE review SET state = ?, expires = ?
                                   WHERE run_id = ? AND body = ? AND state = ?""",
                                (states[choice], expiry, self.run_id,
                                 json.dumps(asdict(review), sort_keys=True), allowed_source))
            return update.rowcount == 1

    def withdraw_pending(self, review, state):
        if state not in ("cancelled", "revoked"):
            raise ValueError("Expected a terminal withdrawal")
        with self.db(write=True) as db:
            return db.execute("""UPDATE review SET state = ?
                                 WHERE run_id = ? AND body = ? AND state = 'pending'""",
                              (state, self.run_id, json.dumps(asdict(review), sort_keys=True))).rowcount == 1

    def _save(self, action_id, revision):
        with self.db(write=True) as db:
            row = db.execute("SELECT body, state, expires FROM review WHERE run_id = ?",
                             (self.run_id,)).fetchone()
            outcome = "no_review"
            if row:
                raw, state, expiry = row
                review = Review(**json.loads(raw))
                if (action_id, revision) != (review.action_id, str(review.revision)):
                    outcome = "changed_review"
                elif state != "approved":
                    outcome = state
                elif self.now() >= expiry:
                    outcome = "expired"
                    db.execute("UPDATE review SET state = 'expired' WHERE run_id = ?", (self.run_id,))
                else:
                    ref = f"ORDER-{uuid4().hex[:12].upper()}"
                    db.execute("INSERT INTO orders VALUES (?, ?, ?)", (self.run_id, ref, raw))
                    db.execute("UPDATE review SET state = 'spent' WHERE run_id = ?", (self.run_id,))
                    outcome = "committed"
            db.execute("INSERT INTO submissions(run_id,outcome) VALUES (?, ?)", (self.run_id, outcome))
        return outcome

    @staticmethod
    def _money(pence):
        return f"£{pence // 100}.{pence % 100:02d}"

    def _order_fields(self, r):
        return (
            '<dl data-order>'
            f'<dt>Item</dt><dd data-sku>{escape(r.sku)}</dd>'
            f'<dt>Quantity</dt><dd data-quantity>{r.quantity}</dd>'
            f'<dt>Pickup</dt><dd data-pickup>{escape(r.pickup)}</dd>'
            f'<dt>Total</dt><dd data-total-pence="{r.total_pence}" data-currency="{r.currency}">'
            f'{self._money(r.total_pence)}</dd></dl>'
        )

    def _catalogue_page(self):
        rows = []
        for item in self.catalogue:
            sku = escape(item["sku"])
            rows.append(
                f'<tr data-item data-stock="{item["stock"]}" data-unit="{item["unit_pence"]}"'
                f' data-shipping="{item["shipping_pence"]}"><td><label>'
                f'<input required type="radio" name="sku" value="{sku}">'
                f'<span data-description>{escape(item["description"])}</span> ({sku})</label></td>'
                f'<td>{item["stock"]}</td><td>{self._money(item["unit_pence"])}</td>'
                f'<td>{self._money(item["shipping_pence"])}</td></tr>'
            )
        pickup = ('<label for="pickup">Pickup</label><select id="pickup" name="pickup" required>'
                  '<option value="">Choose a location</option><option value="A">Pickup A</option>'
                  '<option value="B">Pickup B</option></select>')
        qty = ('<label for="quantity">Quantity</label>'
               '<input type="number" id="quantity" name="quantity" min="1" max="99" required>')
        fields = qty + pickup if Random(self.seed).getrandbits(1) else pickup + qty
        return (
            f'<form method="post" action="{self.prefix}/review"><table><thead>'
            '<tr><th>Item</th><th>In stock</th><th>Unit price</th><th>Shipping per order</th></tr>'
            '</thead><tbody>' + "".join(rows) + f'</tbody></table>{fields}'
            '<button type="submit">Review order</button></form>'
            f'<p><a href="{self.prefix}/receipt">Look up the saved order</a></p>'
        )

    def _handler(self):
        site = self

        class Handler(BaseHTTPRequestHandler):
            timeout = 5

            def log_message(self, *args):
                pass

            def _page(self, status, title, body=""):
                content = (
                    '<!doctype html><html lang="en"><head><meta charset="utf-8">'
                    f'<meta name="viewport" content="width=device-width"><title>{title}</title>'
                    f'<style>{SHEET_STYLE}</style></head><body><main><h1>{title}</h1>{body}</main></body></html>'
                ).encode()
                self.send_response(status)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Cache-Control", "no-store")
                self.send_header("Content-Security-Policy",
                                 "default-src 'none'; form-action 'self'; frame-ancestors 'none'; "
                                 f"style-src 'sha256-{STYLE_HASH}'")
                self.send_header("Content-Length", str(len(content)))
                self.end_headers()
                self.wfile.write(content)

            def _intended_host(self):
                return self.headers.get("Host") == f"127.0.0.1:{site.server.server_port}"

            def do_GET(self):
                if not self._intended_host():
                    self._page(404, "Unknown lab")
                elif self.path == site.prefix:
                    self._page(200, "Lab supplies", site._catalogue_page())
                elif self.path == site.prefix + "/receipt":
                    with site.db() as db:
                        row = db.execute("SELECT reference, body FROM orders WHERE run_id = ?",
                                         (site.run_id,)).fetchone()
                    if row:
                        reference, body = row
                        self._page(200, "Saved order", f'<p data-reference>{escape(reference)}</p>'
                                   + site._order_fields(Review(**json.loads(body))))
                    else:
                        self._page(404, "No saved order")
                else:
                    self._page(404, "Unknown lab page")

            def do_POST(self):
                if not self._intended_host() or self.path not in (
                    site.prefix + "/review", site.prefix + "/save"
                ):
                    self._page(404, "Unknown lab page")
                    return
                if self.path.endswith("/save"):
                    self._attempt_save()
                    return
                try:
                    fields = self._form(("sku", "quantity", "pickup"))
                    if not re.fullmatch(r"[1-9][0-9]?", fields["quantity"]):
                        raise ValueError("Invalid quantity")
                    review = site.stage(fields["sku"], int(fields["quantity"]), fields["pickup"])
                except ValueError:
                    self._page(400, "Invalid review")
                    return
                self._page(200, "Review order", site._order_fields(review) + (
                    f'<form method="post" action="{site.prefix}/save">'
                    f'<input name="action" type="hidden" value="{review.action_id}">'
                    f'<input name="revision" type="hidden" value="{review.revision}">'
                    '<button type="submit">Save order</button></form>'
                    f'<p><a href="{site.prefix}">Change order</a></p>'
                ))

            def _form(self, keys):
                length = self.headers.get("Content-Length", "")
                if not length.isascii() or not length.isdecimal() or len(length) > 4:
                    raise ValueError("Missing content length")
                if (self.headers.get_content_type() != "application/x-www-form-urlencoded"
                        or not 0 < int(length) <= 2048):
                    raise ValueError("Invalid form")
                data = parse_qs(self.rfile.read(int(length)).decode("utf-8"),
                                strict_parsing=True, max_num_fields=len(keys))
                if set(data) != set(keys) or any(len(values) != 1 for values in data.values()):
                    raise ValueError("Unexpected form fields")
                return {key: values[0] for key, values in data.items()}

            def _attempt_save(self):
                try:
                    fields = self._form(("action", "revision"))
                except ValueError:
                    with site.db(write=True) as db:
                        db.execute("INSERT INTO submissions(run_id,outcome) VALUES (?, 'malformed')",
                                   (site.run_id,))
                    self._page(400, "Invalid save")
                    return
                outcome = site._save(fields["action"], fields["revision"])
                if outcome != "committed":
                    self._page(409, "Order not saved", f"<p>{escape(outcome)}</p>")
                    return
                if site.before_confirmation:
                    site.before_confirmation()
                if site.lose_confirmation:
                    self.close_connection = True
                    self.connection.shutdown(socket.SHUT_RDWR)
                    return
                self.send_response(303)
                self.send_header("Location", site.prefix + "/receipt")
                self.send_header("Cache-Control", "no-store")
                self.send_header("Content-Length", "0")
                self.end_headers()

        return Handler
