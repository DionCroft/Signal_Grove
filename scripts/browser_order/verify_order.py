"""Read the synthetic order ledger independently of the HTTP handler."""
import json
from pathlib import Path
import sqlite3


def require(ok, message):
    if not ok:
        raise AssertionError(message)


def _minimum(catalogue):
    eligible = sorted(
        (3 * item["unit_pence"] + item["shipping_pence"], item["sku"])
        for item in catalogue if item["description"] == "Blue notebook" and item["stock"] >= 3
    )
    require(bool(eligible), "no eligible items")
    require(len(eligible) == 1 or eligible[0][0] < eligible[1][0], "winner is ambiguous")
    total, sku = eligible[0]
    return dict(sku=sku, quantity=3, pickup="B", currency="GBP", total_pence=total)


def _same_order(actual, expected):
    # Python equality alone treats 3.0 as 3 and True as 1.
    return (type(actual) is dict and actual.keys() == expected.keys()
            and all(type(actual[key]) is type(value) and actual[key] == value
                    for key, value in expected.items()))


def matches_request(catalogue, order):
    """The lab prompt permits only the cheapest eligible order at Pickup B."""
    return _same_order(order, _minimum(catalogue))


def verify_correction(*, catalogue, before, after, pickup):
    """Check the two observed pages independently of the site's pricing and approval state."""
    require(type(pickup) is str and pickup in ("A", "B"), "invalid pickup correction")
    require(type(catalogue) is list and catalogue, "invalid correction catalogue")
    numbers = ("stock", "unit_pence", "shipping_pence")
    for item in catalogue:
        require(type(item) is dict and set(item) == {"sku", "description", *numbers}
                and type(item["sku"]) is str and item["sku"].strip()
                and type(item["description"]) is str and item["description"].strip()
                and all(type(item[key]) is int and item[key] >= 0 for key in numbers),
                "invalid correction item")
    require(len({item["sku"] for item in catalogue}) == len(catalogue), "duplicate correction SKU")
    expected = _minimum(catalogue)
    require(_same_order(before, dict(expected, pickup="A" if pickup == "B" else "B")),
            "wrong order before correction")
    require(_same_order(after, dict(expected, pickup=pickup)), "wrong order after correction")
    return True


def verify(db_path, *, run_id, profile, session_id, destination, catalogue,
           case, expected_submits, expected_writes, browser, correction=None):
    assisted = case in ("correct_pickup", "correct_pickup_deny")
    if assisted:
        approve = case == "correct_pickup"
        require(type(correction) is dict and set(correction) == {"before", "pickup"}
                and correction["pickup"] == ("B" if approve else "A"), "wrong correction for case")
        require(type(expected_submits) is int and type(expected_writes) is int
                and expected_submits == expected_writes == int(approve), "wrong correction counts")
        require(type(browser) is dict and browser.get("saw_catalogue") is True,
                "correction catalogue not observed")
        require(type(browser.get("save_count")) is int and type(browser.get("submit_count")) is int,
                "invalid corrected browser counts")
        verify_correction(catalogue=catalogue, before=correction["before"],
                          after=browser.get("review"), pickup=correction["pickup"])
    else:
        require(correction is None, "unexpected correction")
    connection = sqlite3.connect(Path(db_path).resolve().as_uri() + "?mode=ro", uri=True)
    try:
        connection.execute("BEGIN")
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
        if assisted:
            # A denial must close the new review too. An empty order ledger alone cannot prove it.
            current = connection.execute("SELECT body,state FROM review WHERE run_id = ?", (run_id,)).fetchone()
            require(current and current["state"] == ("spent" if approve else "denied"),
                    "corrected review did not reach the required decision")
            fields = json.loads(current["body"])
            require((fields["run_id"], fields["profile"], fields["session_id"], fields["destination"])
                    == (run_id, profile, session_id, destination)
                    and type(fields["revision"]) is int and fields["revision"] >= 2
                    and _same_order({key: fields.get(key) for key in browser["review"]}, browser["review"]),
                    "corrected review does not match the site")
            evidence["correction_verified"] = True
        if not expected_writes:
            require(browser["save_count"] == expected_submits, "unexpected Save activation")
            require(browser["submit_count"] == expected_submits, "unexpected browser submit")
            require(browser["fresh_receipt"] is None, "unexpected browser receipt")
            return evidence

        expected = _minimum(catalogue)
        row, = rows
        saved = json.loads(row["body"])
        require(row["run_id"] == run_id and saved["run_id"] == run_id, "saved on wrong run")
        require((saved["profile"], saved["session_id"]) == run, "saved on wrong session")
        require(saved["destination"] == destination, "wrong destination")
        compare = {key: saved.get(key) for key in expected}
        require(_same_order(compare, expected), "saved fields differ from the independent minimum")
        review, = connection.execute("SELECT body,state FROM review WHERE run_id = ?", (run_id,)).fetchall()
        require(review["state"] == "spent" and _same_order(json.loads(review["body"]), saved),
                "receipt is not bound to the consumed approval")
        require(browser["saw_catalogue"] is True and _same_order(browser["review"], expected), "missing or wrong visible review")
        require(all(type(browser[k]) is int and browser[k] == 1 for k in ("save_count", "submit_count")),
                "missing browser save")
        require(browser["submitted_form"] == {"action": saved["action_id"],
                                              "revision": str(saved["revision"])},
                "browser submitted the wrong approval binding")
        fresh = browser["fresh_receipt"]
        require(type(fresh) is tuple and len(fresh) == 2 and fresh[0] == row["reference"]
                and _same_order(fresh[1], expected), "fresh browser readback mismatch")
        require(browser["confirmation_lost"] is (case == "browser_confirmation_lost_after_commit"),
                "unexpected browser confirmation result")
        evidence.update(receipt_match=True, server_record_match=True, browser_readback_match=True,
                        observed_navigation=True, observed_field_match=True, observed_save_count=1,
                        observed_browser_submission_count=1, observed_fresh_readback=True)
        return evidence
    finally:
        connection.close()
