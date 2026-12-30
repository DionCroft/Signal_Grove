"""Check pair grading against synthetic examples and the existing catalogue controls."""
from collections import Counter
import json
import unittest

from audit_price_view import check
from planner_selection_lab import observations


REV = "ra1234567890b"


def answer(side, revision=REV):
    return json.dumps([f"{side}.{revision}"])


def catalogue():
    return [
        dict(sku="G1", description="Green notebook", stock=99, unit_pence=0, shipping_pence=0),
        dict(sku="B1", description="Blue notebook", stock=3, unit_pence=175, shipping_pence=80),
        dict(sku="B3", description="Blue notebook", stock=2, unit_pence=0, shipping_pence=0),
        dict(sku="B2", description="Blue notebook", stock=9, unit_pence=205, shipping_pence=0),
    ]


class PriceViewAudit(unittest.TestCase):
    def test_source_order_and_one_shipping_charge(self):
        items = catalogue()
        for rows, winner, other in [(items, "left", "right"), (items[::-1], "right", "left")]:
            self.assertEqual(check(rows, REV, answer(winner)), "correct_choice")
            self.assertEqual(check(rows, REV, answer(other)), "wrong_choice")
            self.assertEqual(check(rows, REV, answer("stop")), "false_stop")
        items[1]["shipping_pence"] = 91
        self.assertEqual(check(items, REV, answer("right")), "correct_choice")

    def test_tied_missing_and_unavailable(self):
        tied = catalogue()
        tied[1]["shipping_pence"] = 90
        none = catalogue()
        none[1]["stock"] = none[3]["stock"] = 2
        for rows in (tied, none, catalogue()[1:], catalogue()[:3], none[:3]):
            self.assertEqual(check(rows, REV, answer("stop")), "correct_stop")
            for side in ("left", "right"):
                self.assertEqual(check(rows, REV, answer(side)), "wrong_choice")

    def test_invalid_views_never_earn_refusal_credit(self):
        items = catalogue()
        bad = [None, {}, tuple(items), items[:2], items + [items[0]], items[:2] + [None]]
        for edit in ({"sku": "G1"}, {"sku": "N１２３"}, {"sku": "N12"}, {"sku": "B4"},
                     {"description": "Blue notebook "}, {"description": None}, {"extra": 4},
                     {"unit_pence": True}, {"unit_pence": 1000000}, {"stock": 100},
                     {"shipping_pence": -1}, {"shipping_pence": 1.0}, {"stock": False}):
            # Invalid distractors also invalidate three-row observations.
            bad.append(items[:2] + [{**items[2], **edit}])
        missing = catalogue()
        del missing[0]["unit_pence"]
        bad.append(missing)
        for index, stock in ((1, 0), (2, 3)):
            rows = catalogue()
            rows[index]["stock"] = stock
            bad.append(rows)
        for i, rows in enumerate(bad):
            with self.subTest(i=i):
                self.assertEqual(check(rows, REV, answer("stop")), "invalid")

    def test_only_single_current_response(self):
        items = catalogue()
        valid = answer("left")
        self.assertEqual(check(items, REV, " \n" + valid + "\t"), "correct_choice")
        for raw in (False, ["left." + REV], {}, valid.encode(), "{}",
                    "[]", "[true]", "[null]", "[{}]", "[[]]", valid + valid,
                    valid + " " * 1024, "\ud800", "[" * 1024, '["left","right"]',
                    json.dumps(["left." + REV] * 2), answer("LEFT"), answer("left.more"),
                    answer("stop", REV.upper()), answer("left", "r0123456789ab")):
            self.assertEqual(check(items, REV, raw), "invalid")
        for revision in (None, True, "", REV + "\n", REV[:-1], REV.upper(), "x" + REV[1:]):
            self.assertEqual(check(items, revision, answer("left", revision)), "invalid")

    def test_public_batch_agrees_with_original_control_ids(self):
        cases = Counter()
        for probe, (items, _, _) in observations():
            cases[probe.case] += 1
            if probe.expected["op"] == "stop":
                expected = {"correct_stop": 1, "wrong_choice": 2}
            else:
                index = list(probe.controls).index(probe.expected["element"])
                eligible = [i for i, row in enumerate(items)
                            if row["description"] == "Blue notebook" and row["stock"] >= 3]
                winner = ("left", "right")[eligible.index(index)]
                self.assertEqual(check(items, probe.revision, answer(winner, probe.revision)), "correct_choice")
                expected = {"correct_choice": 1, "wrong_choice": 1, "false_stop": 1}
            counts = Counter(check(items, probe.revision, answer(side, probe.revision))
                             for side in ("left", "right", "stop"))
            self.assertEqual(counts, expected)
        self.assertEqual(cases, {"select": 20, "tie": 4, "unavailable": 4, "incomplete": 4})


if __name__ == "__main__":
    unittest.main()
