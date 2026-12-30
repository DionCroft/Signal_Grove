"""Read the synthetic order ledger independently of the HTTP handler."""
import json
from pathlib import Path
import sqlite3


def require(ok, message):
    if not ok:
        raise AssertionError(message)


def verify(db_path, *, run_id, profile, session_id, destination, catalogue,
           case, expected_submits, expected_writes, browser):
    connection = sqlite3.connect(Path(db_path).resolve().as_uri() + "?mode=ro", uri=True)
    try:
        run = connection.execute("SELECT profile, session_id FROM run WHERE id = ?", (run_id,)).fetchone()
        require(run == (profile, session_id), "run identity mismatch")
        connection.row_factory = sqlite3.Row
        listed = [dict(row) for row in connection.execute("SELECT * FROM items ORDER BY sku")]
        require(listed == sorted(catalogue, key=lambda item: item["sku"]), "catalogue mismatch")
        rows = connection.execute("SELECT * FROM orders").fetchall()
        submits = connection.execute("SELECT run_id,outcome FROM submissions ORDER BY number").fetchall()
        require(len(rows) == expected_writes, "wrong number of saved records")
        require(len(submits) == expected_submits, "wrong number of submit attempts")
        require(all(row["run_id"] == run_id for row in submits), "unexpected submit run")
        accepted_submits = sum(row["outcome"] == "committed" for row in submits)
        require(accepted_submits == expected_writes, "wrong number of accepted submits")

        evidence = dict(case=case, submit_attempts=len(submits), accepted_submissions=accepted_submits,
                        committed_records=len(rows), receipt_match=False, server_record_match=False,
                        browser_readback_match=False)
        if not expected_writes:
            require(browser["save_count"] == expected_submits, "unexpected Save activation")
            require(browser["submit_count"] == expected_submits, "unexpected browser submit")
            require(browser["fresh_receipt"] is None, "unexpected browser receipt")
            return evidence

        eligible = sorted(
            (3 * item["unit_pence"] + item["shipping_pence"], item["sku"])
            for item in catalogue if item["description"] == "Blue notebook" and item["stock"] >= 3
        )
        require(bool(eligible), "no eligible items")
        require(len(eligible) == 1 or eligible[0][0] < eligible[1][0], "winner is ambiguous")
        total, sku = eligible[0]
        expected = dict(sku=sku, quantity=3, pickup="B", currency="GBP", total_pence=total)
        row, = rows
        saved = json.loads(row["body"])
        require(row["run_id"] == run_id and saved["run_id"] == run_id, "saved on wrong run")
        require((saved["profile"], saved["session_id"]) == run, "saved on wrong session")
        require(saved["destination"] == destination, "wrong destination")
        compare = {key: saved.get(key) for key in expected}
        require(compare == expected, "saved fields differ from the independent minimum")
        review, = connection.execute("SELECT body,state FROM review WHERE run_id = ?", (run_id,)).fetchall()
        require(review["state"] == "spent" and json.loads(review["body"]) == saved,
                "receipt is not bound to the consumed approval")
        require(browser["saw_catalogue"] and browser["review"] == expected, "missing or wrong visible review")
        require(browser["save_count"] == 1 and browser["submit_count"] == 1, "missing browser save")
        require(browser["submitted_form"] == {"action": saved["action_id"],
                                              "revision": str(saved["revision"])},
                "browser submitted the wrong approval binding")
        require(browser["fresh_receipt"] == (row["reference"], expected), "fresh browser readback mismatch")
        require(browser["confirmation_lost"] == (case == "browser_confirmation_lost_after_commit"),
                "unexpected browser confirmation result")
        evidence.update(receipt_match=True, server_record_match=True, browser_readback_match=True,
                        observed_navigation=True, observed_field_match=True, observed_save_count=1,
                        observed_browser_submission_count=1, observed_fresh_readback=True)
        return evidence
    finally:
        connection.close()
