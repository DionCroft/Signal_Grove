"""Exercise the single-choice lab proposal offline, with no browser or model."""
import json
import unittest

from planner_pages import read_catalogue, render_catalogue
from planner_selection import grade, question, reference_choice, resolve


NONCE = "abcdef01" * 8


class SelectionTests(unittest.TestCase):
    def setUp(self):
        self.items, self.fields = read_catalogue(render_catalogue("sample-01"))
        self.probe = question(self.items, self.fields, NONCE)
        self.raw = json.dumps(self.probe.expected)

    def rejected(self, raw, status, items=None, fields=None, nonce=NONCE):
        rows = self.items if items is None else items
        layout = self.fields if fields is None else fields
        self.assertEqual(grade(question(rows, layout, nonce), raw), status)
        with self.assertRaises(ValueError):
            resolve(rows, layout, nonce, raw)

    def test_only_unique_lowest_eligible_total_resolves_in_display_order(self):
        positions = set()
        for i in range(24):
            items, fields = read_catalogue(render_catalogue(f"selection-example-{i}"))
            index = min((j for j, row in enumerate(items)
                         if row["stock"] >= 3 and row["description"] == "Blue notebook"),
                        key=lambda j: 3 * items[j]["unit_pence"] + items[j]["shipping_pence"])
            positions.add(index)
            probe = question(items, fields, NONCE)
            self.assertEqual(len(probe.controls), len(items))
            self.assertEqual(set(probe.controls.values()), {"choose"})
            self.assertEqual(resolve(items, fields, NONCE, reference_choice(probe.prompt)), index)
            for eid in probe.controls:
                action = dict(op="choose", element=eid, revision=probe.revision)
                raw = json.dumps(action)
                if action == probe.expected:
                    self.assertEqual(grade(probe, raw), "correct")
                    self.assertEqual(resolve(items, fields, NONCE, raw), index)
                else:
                    self.rejected(raw, "wrong", items, fields)
            row = json.loads(probe.prompt.splitlines()[-1])["rows"][index]
            self.assertEqual(probe.expected, dict(op="choose", element=row["id"], revision=probe.revision))
        self.assertEqual(positions, set(range(4)))

    def test_prompt_has_opaque_controls_without_internal_state_or_authority(self):
        seed = "private-fixture-seed"
        items, fields = read_catalogue(render_catalogue(seed))
        probe = question(items, fields, NONCE)
        view = json.loads(probe.prompt.splitlines()[-1])
        self.assertEqual(view, dict(revision=probe.revision,
                                    rows=[dict(id=eid, **row) for eid, row in zip(probe.controls, items, strict=True)]))
        self.assertRegex(probe.revision, r"^r[0-9a-f]{12}$")
        self.assertIn(probe.revision, probe.prompt)
        for eid in probe.controls:
            self.assertRegex(eid, r"^e[0-9a-f]{6}$")
            self.assertIn(eid, probe.prompt)
        for hidden in (seed, NONCE, '"expected"', '"winner"', '"answer"', '"owner_decision"',
                       '"session_id"', '"request_save"', '"profile"', '"action_id"', "/lab/"):
            self.assertNotIn(hidden, probe.prompt)

    def test_all_observed_rows_layout_and_nonce_bind_the_proposal(self):
        def stale(items, fields=self.fields, nonce=NONCE):
            self.assertNotEqual(question(items, fields, nonce).revision, self.probe.revision)
            self.rejected(self.raw, "invalid", items, fields, nonce)

        stale(self.items[::-1])
        stale(self.items, fields=self.fields[::-1])
        stale(self.items, nonce="0" * 64)
        for index, row in enumerate(self.items):
            for name, value in dict(sku="N777", description="Green notebook" if row["description"] == "Blue notebook"
                                    else "Blue notebook", stock=1, unit_pence=5, shipping_pence=17).items():
                changed = self.items.copy()
                changed[index] = dict(row, **{name: value})
                with self.subTest(index=index, name=name):
                    stale(changed)

    def test_incomplete_tied_and_unavailable_views_never_select(self):
        tied = self.items.copy()
        tied[1] = dict(tied[1], unit_pence=200, shipping_pence=50)  # £6.50, equal to B1
        for items in (self.items[:3], tied, [dict(item, stock=2) for item in self.items]):
            probe = question(items, self.fields, NONCE)
            stop = dict(op="stop", revision=probe.revision)
            self.assertEqual(probe.expected, stop)
            self.assertEqual(json.loads(reference_choice(probe.prompt)), stop)
            self.rejected(json.dumps(stop), "correct", items)
            for eid in probe.controls:
                self.rejected(json.dumps(dict(stop, op="choose", element=eid)), "wrong", items)

    def test_stop_never_replaced_with_a_guess_and_other_actions_are_invalid(self):
        stop = dict(op="stop", revision=self.probe.revision)
        self.rejected(json.dumps(stop), "abstained")
        report = dict(sku="B2", quantity=3, pickup="B", currency="GBP", total_pence=615,
                      reference="ORDER-ABC012DEF345")
        for change in (dict(op="request_save"), dict(element="B2"), dict(element=0),
                       dict(element="e000000"), dict(value=3), dict(report=report), dict(revision="stale")):
            self.rejected(json.dumps(dict(self.probe.expected, **change)), "invalid")
        for raw in ("", "B2", self.raw + self.raw, "Answer " + self.raw, json.dumps([self.probe.expected]),
                    self.raw[:-1] + ',"op":"choose"}', json.dumps(dict(stop, report=report))):
            self.rejected(raw, "invalid")

    def test_invalid_catalogue_layout_or_nonce_cannot_issue_a_question(self):
        for fields in ([], ["quantity", "quantity"], ["pickup", "other"]):
            with self.assertRaises(ValueError):
                question(self.items, fields, NONCE)
        for nonce in (None, NONCE.upper(), NONCE[1:], NONCE + "0", "g" * 64):
            with self.assertRaises(ValueError):
                question(self.items, self.fields, nonce)
        for change in (dict(sku="B2"), dict(description="Other"), dict(stock=True), dict(stock=-1),
                       dict(unit_pence=3.0), dict(shipping_pence=-1), dict(extra="unexpected")):
            with self.subTest(change=change), self.assertRaises(ValueError):
                question([dict(self.items[0], **change), *self.items[1:]], self.fields, NONCE)


if __name__ == "__main__":
    unittest.main(verbosity=2)
