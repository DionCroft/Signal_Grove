"""Synthetic regression cases for the archived browser demo, without a gateway or connected phone."""
import json
import sqlite3
import unittest

from audit_demo import PROMPT, decision, transcript


ORDER = dict(PROMPT["sample"]["expected"], currency="GBP", session_id="session", run_id="run",
             revision=1, destination="http://127.0.0.1:1234/lab/run/save", profile="default")


class Decisions(unittest.TestCase):
    def setUp(self):
        self.events = [dict(kind="review", revision=1, at_ms=100, order=dict(PROMPT["sample"]["expected"], currency="GBP")),
                       dict(kind="saving", at_ms=120), dict(kind="verified", at_ms=150)]
        self.offer = dict(run_id="run", session_id="session", revision=1, profile="default",
                          destination=ORDER["destination"], expires_ms=200, operation="save_order",
                          order=self.events[0]["order"])

    def check(self, case="allow_once", state="spent", terminal="verified", **changes):
        row = dict(run_id="run", revision=1, received_ms=110, choice="allow_once", expires_ms=200,
                   body=json.dumps(self.offer))
        return decision(case, terminal, state, [dict(row, **changes)], self.events, ORDER)

    def test_valid_allow_once(self):
        self.assertEqual(self.check(), "approved")

    def test_wrong_time_choice_or_revision(self):
        for changes in (dict(received_ms=99), dict(received_ms=121), dict(received_ms=200),
                        dict(received_ms=None), dict(choice="deny"), dict(revision=2)):
            with self.subTest(changes=changes), self.assertRaises(AssertionError):
                self.check(**changes)
        self.events[1]["at_ms"] = 200
        with self.assertRaises(AssertionError):
            self.check()

    def test_wrong_context_or_changed_order(self):
        for changes in (dict(profile="guest"), dict(session_id="other"), dict(revision=True),
                        dict(destination="other"), dict(order=dict(self.offer["order"], pickup="A"))):
            with self.subTest(fields=list(changes)), self.assertRaises(AssertionError):
                self.check(body=json.dumps(dict(self.offer, **changes)))

    def test_distinguish_denied_events(self):
        self.events[1:] = [dict(kind="denied", at_ms=150)]
        self.assertEqual(self.check("deny", "denied", "denied", choice="deny"), "explicit_deny")
        self.assertEqual(self.check("revoked", "revoked", "denied"), "revoked")
        no_vote = dict(choice=None, received_ms=None)
        self.assertEqual(self.check("wrong_profile", "pending", "denied", **no_vote), "wrong_profile")
        with self.assertRaises(AssertionError):
            self.check("deny", "denied", "denied", **no_vote)
        with self.assertRaises(AssertionError):
            self.check("expired", "pending", "denied", **no_vote)
        self.events[-1]["at_ms"] = 200
        self.assertEqual(self.check("expired", "pending", "denied", **no_vote), "expired")

    def test_replaced_and_cancelled_offers_must_be_retired(self):
        for terminal in ("cancelled", "review_changed"):
            self.assertEqual(decision("", terminal, "cancelled", [], [], ORDER), terminal)
            with self.assertRaises(AssertionError):
                self.check("", "cancelled", terminal)


class Transcript(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.db.row_factory = sqlite3.Row
        self.db.executescript("""
            CREATE TABLE session_admissions(target_session_id, lineage_json, status, outcome,
                                           payload_json, admission_id, request_id);
            CREATE TABLE messages(id INTEGER PRIMARY KEY, session_id DEFAULT 'session', active DEFAULT 1,
                                  role, content, tool_calls, tool_call_id, tool_name, finish_reason,
                                  platform_message_id, display_metadata);
        """)
        self.db.execute("INSERT INTO session_admissions VALUES ('session', ?, 'terminal', 'completed', ?, 'a', 'r')",
                        (json.dumps(["session"]), json.dumps({"text": PROMPT["prompt"]})))
        self.db.execute("INSERT INTO messages(role,content,platform_message_id,display_metadata) "
                        "VALUES ('user',?,'a',?)", (PROMPT["prompt"], json.dumps(dict(submission_id="r"))))
        base = ORDER["destination"].removesuffix("/save")
        self.exchange("review", f"new_tab: {'A'*32} {base}\nreview visible\n")
        self.exchange("save", "save clicked\n")
        self.exchange("readback", f"new_tab: {'B'*32} {base}/receipt\norder_receipt: ORDER-123456789ABC 615\n")
        self.db.execute("INSERT INTO messages(role,content,finish_reason) "
                        "VALUES ('assistant','Saved ORDER-123456789ABC. Total £6.15.','stop')")
        self.evidence = dict(receipt_match=True, server_record_match=True, browser_readback_match=True,
                             observed_fresh_readback=True, committed_records=1, submit_attempts=1,
                             accepted_submissions=1, observed_save_count=1, observed_browser_submission_count=1)
        self.db.commit()

    def exchange(self, step, output):
        uid = "call_lab_" + step
        call = dict(type="function", id=uid, call_id=uid, function=dict(name="browser_exec"))
        data = json.dumps(dict(success=True, exit_code=0, output=output))
        reply = f'<untrusted_tool_result source="browser_exec">\nlab\n\n{data}\n</untrusted_tool_result>'
        self.db.execute("INSERT INTO messages(role,tool_calls,finish_reason) VALUES ('assistant',?,'tool_calls')",
                        (json.dumps([call]),))
        self.db.execute("INSERT INTO messages(role,content,tool_call_id,tool_name) VALUES ('tool',?,?,'browser_exec')",
                        (reply, uid))

    def check(self, terminal="verified"):
        return transcript(self.db, "session", "deny" if terminal == "denied" else "phone_ack_lost_after_commit",
                          ORDER, "ORDER-123456789ABC", self.evidence, terminal)

    def test_matching_receipt(self):
        self.assertEqual(self.check(), ("a", 3))
        self.evidence["observed_fresh_readback"] = False
        with self.assertRaises(AssertionError):
            self.check()

    def test_admission_and_message_mismatches(self):
        for sql in ("INSERT INTO session_admissions SELECT * FROM session_admissions",
                    "UPDATE session_admissions SET status='running'",
                    "UPDATE session_admissions SET payload_json='{}'",
                    "UPDATE messages SET session_id='other' WHERE id=2",
                    "UPDATE messages SET platform_message_id='other' WHERE id=1",
                    "UPDATE messages SET display_metadata='{}' WHERE id=1",
                    "UPDATE messages SET content='other' WHERE id=8",
                    "INSERT INTO messages(role,content) VALUES ('user','second')",
                    "INSERT INTO messages(role,finish_reason) VALUES ('assistant','stop')"):
            with self.subTest(sql=sql), self.assertRaises((AssertionError, ValueError, KeyError)):
                self.db.execute(sql)
                self.check()
            self.db.rollback()

    def test_wrong_browser_result_or_tab(self):
        for before, after in (("B" * 32, "A" * 32), ("615", "650"), ("123456789ABC", "123456789ABD"),
                              ("/receipt", "/save"), ('"exit_code": 0', '"exit_code": false'),
                              ('"success": true', '"success": false')):
            with self.subTest(before=before), self.assertRaises(AssertionError):
                self.db.execute("UPDATE messages SET content=replace(content,?,?) WHERE id=7", (before, after))
                self.check()
            self.db.rollback()

    def test_no_extra_tool_on_denial(self):
        self.db.execute("UPDATE messages SET content='Synthetic browser order denied.' WHERE id=8")
        with self.assertRaises(AssertionError):
            self.check("denied")
        self.db.execute("DELETE FROM messages WHERE id BETWEEN 4 AND 7")
        self.assertEqual(self.check("denied"), ("a", 1))


if __name__ == "__main__":
    unittest.main()
