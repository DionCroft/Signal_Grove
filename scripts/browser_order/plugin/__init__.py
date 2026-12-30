"""Authenticated front end for the disposable order timeline and decision inbox."""
from contextlib import closing
import json
import os
from pathlib import Path
import sqlite3
import time

from .preview import read_preview
from .review_inbox import control, current_review, latest, now_ms, submit, transaction


def register(ctx):
    configured = os.environ.get("SIGNAL_GROVE_BROWSER_LAB_DB")
    if not configured:
        return
    database = Path(configured).resolve(strict=True)
    home = Path(os.environ["HERMES_HOME"]).resolve(strict=True)
    if home.name != "hermes-home" or database != home.parent / "browser-activity.sqlite":
        raise ValueError("Expected a disposable browser activity database")

    leased = os.environ.get("SIGNAL_GROVE_BROWSER_LAB_LEASE") == "1"

    receipt_card = os.environ.get("SIGNAL_GROVE_BROWSER_LAB_RECEIPT") == "1"
    phone_steps = os.environ.get("SIGNAL_GROVE_BROWSER_LAB_PHONE_STEPS") == "1"
    if phone_steps and (leased or not receipt_card):
        raise ValueError("Invalid phone planning configuration")

    def timeline(params, *, session_id):
        if (set(params) != {"session_id", "profile", "run_id", "after"}
                or not session_id or params["profile"] != "default"
                or type(params["after"]) is not int or not 0 <= params["after"] <= 32
                or (params["run_id"] is not None and not isinstance(params["run_id"], str))):
            raise ValueError("Invalid browser timeline request")

        with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)) as connection:
            # One read transaction so the pulse and returned events share the same view.
            connection.execute("BEGIN")
            run = connection.execute(
                "SELECT run_id, heartbeat_ms FROM run WHERE session_id = ?", (session_id,)
            ).fetchone()
            if run is None:
                return {"version": 1, "session_id": session_id, "run": None}
            run_id, heartbeat_ms = run
            after = params["after"] if params["run_id"] == run_id else 0
            latest, = connection.execute("SELECT count(*) FROM event").fetchone()
            if after > latest:
                raise ValueError("Invalid browser timeline cursor")
            events = [json.loads(body) for body, in connection.execute(
                "SELECT body FROM event WHERE sequence > ? ORDER BY sequence", (after,)
            )]
        return {"version": 1, "session_id": session_id, "run": {
            "run_id": run_id, "profile": "default", "server_ms": time.time_ns() // 1_000_000,
            "heartbeat_ms": heartbeat_ms, "latest_sequence": latest, "events": events,
            **({"controller_lease": 1} if leased else {}),
            **({"verified_receipt": 1} if receipt_card else {}),
            **({"phone_steps": 1} if phone_steps else {}),
        }}

    def review(params, *, session_id):
        if (type(params) is not dict or set(params) - {"preview"} != {"session_id", "profile", "run_id", "revision"}
                or type(params.get("preview", False)) is not bool
                or not session_id or params["session_id"] != session_id or params["profile"] != "default"
                or type(params["run_id"]) is not str or not params["run_id"]
                or type(params["revision"]) is not int or params["revision"] < 1):
            raise ValueError("Invalid lab review request")
        with transaction(database) as connection:
            row = connection.execute("""
                SELECT review.body, review.expires_ms, review.choice
                  FROM review JOIN run USING (run_id)
                 WHERE run.session_id = ? AND run.run_id = ? AND review.revision = ?
            """, (session_id, params["run_id"], params["revision"])).fetchone()
            now = now_ms()
            offer = json.loads(row[0]) if row and row[2] is None and row[1] > now else None
            event = latest(connection)
            if not (offer and current_review(event, offer)
                    and offer.get("session_id") == session_id
                    and offer.get("profile") == params["profile"]
                    and offer.get("run_id") == params["run_id"]
                    and offer["revision"] == params["revision"]
                    and offer.get("expires_ms") == row[1]):
                offer = None
            response = {"version": 1, "server_ms": now, "review": offer}
            if params.get("preview"):
                response["preview"] = None
                if offer:
                    response["preview"] = read_preview(offer, event["sequence"])
                    response["server_ms"] = now_ms()
                    if response["server_ms"] >= row[1]:
                        response.update(review=None, preview=None)
            return response

    def decide(params, *, session_id):
        return submit(database, session_id, params)

    def change_step(params, *, session_id, **kwargs):
        return control(database, session_id, params)

    if phone_steps:
        from .phone_steps import submit as propose_step

        def propose(params, *, session_id):
            return propose_step(database, session_id, params)

        ctx.register_rpc("propose", propose)
    ctx.register_rpc("timeline", timeline)
    ctx.register_rpc("review", review)
    if leased:
        from .controller_lease import ControllerLease
        writer = ControllerLease(database)
        ctx.register_rpc("lease", writer.request)
        ctx.register_rpc("control", writer.control)
        ctx.register_rpc("decide", writer.decide)
    else:
        ctx.register_rpc("control", change_step)
        ctx.register_rpc("decide", decide)
