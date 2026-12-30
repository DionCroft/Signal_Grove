"""One Android proposal per observed lab page. Only the host can dispatch a fixed step."""
import re

from .review_inbox import canonical, latest, leased, now_ms, transaction


_FORM = {
    "item_selected": (None, None, 0, "fill"),
    "quantity_entered": (3, None, 1, "choose"),
    "pickup_selected": (3, "B", 2, "request_review"),
}
_SKU = re.compile(r"B[1-3]|G1|N[0-9]{3}")
_ELEMENT = re.compile(r"e[0-9a-f]{6}")


def create(db):
    # Keep consumed rows to fence retries, even after the host reopens the database.
    db.execute("""
        CREATE TABLE phone_steps (
            sequence INTEGER PRIMARY KEY, run_id TEXT NOT NULL, session_id TEXT NOT NULL,
            revision TEXT NOT NULL UNIQUE, observation TEXT NOT NULL, proposal TEXT NOT NULL,
            consumed INTEGER NOT NULL DEFAULT 0 CHECK (consumed IN (0, 1)))
    """)


def _catalogue(rows):
    if type(rows) is not list or len(rows) != 4:
        return False
    skus, ids = set(), set()
    for row in rows:
        if (type(row) is not dict
                or row.keys() != {"id", "sku", "description", "stock", "unit_pence", "shipping_pence"}
                or type(row["id"]) is not str or not _ELEMENT.fullmatch(row["id"])
                or type(row["sku"]) is not str or not _SKU.fullmatch(row["sku"])
                or row["description"] not in ("Blue notebook", "Green notebook")
                or any(type(row[key]) is not int or not 0 <= row[key] <= limit
                       for key, limit in (("stock", 99), ("unit_pence", 999_999), ("shipping_pence", 999_999)))):
            return False
        ids.add(row["id"])
        skus.add(row["sku"])
    return len(ids) == len(skus) == 4


def _valid_page(kind, page):
    if (type(page) is not dict or type(page.get("revision")) is not str
            or not re.fullmatch(r"r[0-9a-f]{12}", page["revision"])):
        return False
    if kind == "catalogue":
        return page.keys() == {"revision", "rows"} and _catalogue(page["rows"])
    if (type(kind) is not str or kind not in _FORM
            or page.keys() != {"revision", "sku", "controls", "quantity", "pickup"}):
        return False
    quantity, pickup, _, _ = _FORM[kind]
    controls = page["controls"]
    return (type(page["sku"]) is str and _SKU.fullmatch(page["sku"])
            and type(page["quantity"]) is type(quantity) and page["quantity"] == quantity
            and page["pickup"] == pickup and type(controls) is list and len(controls) == 3
            and all(type(el) is str and _ELEMENT.fullmatch(el) for el in controls)
            and len(set(controls)) == 3)


def _current(db, sequence):
    if (type(sequence) is not int or not 1 <= sequence < 32 or leased(db)
            or not db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='phone_steps'").fetchone()):
        raise ValueError("Phone planning unavailable")
    runs = db.execute("SELECT run_id, session_id FROM run LIMIT 2").fetchall()
    event = latest(db)
    if (len(runs) != 1 or not all(runs[0]) or type(event) is not dict
            or type(event.get("sequence")) is not int or event["sequence"] != sequence
            or type(event.get("at_ms")) is not int or not 0 <= now_ms() - event["at_ms"] < 25_000
            or not _valid_page(event.get("kind"), event.get("page"))):
        raise ValueError("No current planning page")
    return runs[0], event


def _valid_action(event, action):
    page, kind = event["page"], event["kind"]
    if type(action) is not dict or action.get("revision") != page["revision"]:
        return False
    if kind == "catalogue":
        # The host checks price, availability and the winner against the live browser again.
        return (action.keys() == {"revision", "op", "element"} and action["op"] == "choose"
                and action["element"] in [row["id"] for row in page["rows"]])
    _, _, index, op = _FORM[kind]
    keys = {"revision", "op", "element"}
    if op == "fill":
        keys.add("value")
        if type(action.get("value")) is not int or action["value"] != 3:
            return False
    return action.keys() == keys and action["op"] == op and action["element"] == page["controls"][index]


def submit(path, session_id, params):
    refused = {"status": "refused"}
    if (type(params) is not dict or params.keys() != {"session_id", "profile", "run_id", "sequence", "proposal"}
            or type(session_id) is not str or not session_id or params["session_id"] != session_id
            or params["profile"] != "default" or type(params["run_id"]) is not str):
        return refused
    sequence, proposal = params["sequence"], params["proposal"]
    with transaction(path, write=True) as db:
        try:
            scope, event = _current(db, sequence)
        except ValueError:
            return refused
        if scope != (params["run_id"], session_id) or not _valid_action(event, proposal):
            return refused
        inserted = db.execute("""
            INSERT INTO phone_steps(sequence, run_id, session_id, revision, observation, proposal)
            VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
        """, (sequence, *scope, proposal["revision"], canonical(event), canonical(proposal)))
        return {"status": "recorded"} if inserted.rowcount == 1 else refused


def take(path, sequence):
    """Consume once before handoff. A transport or browser failure cannot reopen the slot."""
    with transaction(path, write=True) as db:
        scope, event = _current(db, sequence)
        row = db.execute("""
            SELECT run_id, session_id, observation, proposal, consumed
            FROM phone_steps WHERE sequence = ?
        """, (sequence,)).fetchone()
        if row is None:
            if db.execute("SELECT 1 FROM phone_steps WHERE revision = ?", (event["page"]["revision"],)).fetchone():
                raise ValueError("Reused page revision")
            return None
        if row[:2] != scope or row[2] != canonical(event) or row[4]:
            raise ValueError("Changed or consumed proposal")
        db.execute("UPDATE phone_steps SET consumed = 1 WHERE sequence = ?", (sequence,))
        return row[3]
