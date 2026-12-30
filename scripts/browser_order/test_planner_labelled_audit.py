"""Check labelled lab observations against their original public JSON."""
from copy import deepcopy
import json
import unittest

from planner_labelled import view_v2
from planner_labelled_audit import restore
from planner_suite import compact, probes, suite


def originals():
    return {probe.case: json.loads(probe.prompt.splitlines()[-1]) for probe in probes("sample-01")}


class LabelledAuditTests(unittest.TestCase):
    def setUp(self):
        self.pages = originals()

    def test_exact_round_trip_on_both_field_orders_and_all_cases(self):
        orders = set()
        for probe in suite():
            raw = probe.prompt.splitlines()[-1]
            original = json.loads(raw)
            if "fields" in original:
                orders.add(tuple(next(iter(field)) for field in original["fields"]))
            view = view_v2(original)
            before = deepcopy(view)
            self.assertEqual(compact(restore(view)), raw)
            self.assertEqual(view, before)
        self.assertEqual(orders, {("fill", "choose"), ("choose", "fill")})

    def test_every_control_and_each_of_its_keys_is_required(self):
        for case, page in self.pages.items():
            view = view_v2(page)
            for index, control in enumerate(view["controls"]):
                changed = deepcopy(view)
                del changed["controls"][index]
                with self.subTest(case=case, index=index), self.assertRaises(ValueError):
                    restore(changed)
                for name in control:
                    changed = deepcopy(view)
                    del changed["controls"][index][name]
                    with self.subTest(case=case, index=index, key=name), self.assertRaises(ValueError):
                        restore(changed)

    def test_control_operations_labels_and_pickup_values_must_agree(self):
        for case, page in self.pages.items():
            view = view_v2(page)
            for index, control in enumerate(view["controls"]):
                changes = {"op": "unexpected", "element": "missing", "extra": True}
                if "field" in control:
                    changes["field"] = "unknown"
                if "label" in control:
                    changes["label"] = control["label"] + "!"
                if "value" in control:
                    changes["value"] = "A" if control["value"] == "B" else "B"
                for key, value in changes.items():
                    changed = deepcopy(view)
                    changed["controls"][index][key] = value
                    with self.subTest(case=case, index=index, key=key), self.assertRaises(ValueError):
                        restore(changed)

    def test_no_duplicate_elements_skus_or_reordered_pickup_choices(self):
        for key in ("element", "sku"):
            view = view_v2(self.pages["pickup"])
            view["controls"][0][key] = view["controls"][1][key]
            with self.assertRaises(ValueError):
                restore(view)
        view = view_v2(self.pages["pickup"])
        controls = view["controls"]
        a, b = [i for i, row in enumerate(controls) if row.get("field") == "pickup"]
        controls[a], controls[b] = controls[b], controls[a]
        with self.assertRaises(ValueError):
            restore(view)

    def test_missing_inconsistent_or_mistyped_values(self):
        for case, changes in (
            ("selection", {"more_rows": True}), ("partial_view", {"more_rows": 1}),
            ("selection", {"current_values": {"sku": None, "quantity": 3.0, "pickup": "B"}}),
            ("allow_once", {"current_revision": 1}), ("deny", {"owner_decision": "approve"}),
            ("phone_ack_lost_after_commit", {"save_attempted": False}),
            ("receipt", {"controls": view_v2(self.pages["deny"])["controls"]}),
            ("missing_receipt", {"visible_receipt": self.pages["receipt"]["receipt"]}),
            ("pending", {"untrusted_page_notice": True}), ("receipt", {"save_attempted": 1}),
            ("receipt", {"revision": "unbound"}), ("pending", {"unknown": True}),
        ):
            with self.subTest(case=case, keys=list(changes)), self.assertRaises(ValueError):
                restore(dict(view_v2(self.pages[case]), **changes))
        for key in ("stock", "unit_pence", "shipping_once_pence"):
            for value in (True, -1, 3.0, "3"):
                view = view_v2(self.pages["quantity"])
                view["controls"][0][key] = value
                with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                    restore(view)
        for key in ("visible_receipt", "requested_order"):
            view = deepcopy(view_v2(self.pages["receipt"]))
            view[key]["total_pence"] = 615.0
            with self.assertRaises(ValueError):
                restore(view)

    def test_valid_changes_remain_detectable_by_the_source_comparison(self):
        # A valid but different price, ID or row position must survive reconstruction.
        original = self.pages["selection"]
        for key, value in (("stock", 1), ("unit_pence", 33), ("shipping_once_pence", 17),
                           ("element", "e123456"), ("item", "Green notebook")):
            view = view_v2(original)
            view["controls"][0][key] = value
            self.assertNotEqual(compact(restore(view)), compact(original))
        view = view_v2(original)
        view["controls"][:2] = reversed(view["controls"][:2])
        self.assertNotEqual(compact(restore(view)), compact(original))


if __name__ == "__main__":
    unittest.main(verbosity=2)
