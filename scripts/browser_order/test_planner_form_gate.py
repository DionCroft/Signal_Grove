"""Check proposed steps against synthetic observations. Nothing is executed."""
import json
import unittest

from planner_form_gate import check
from planner_suite import compact, probes


CASES = {p.case: p for p in probes("sample-01", form_checks=True)}


def view(case="complete_form"):
    return json.loads(CASES[case].prompt.rsplit("\n", 1)[-1])


def proposal(page, op, **fields):
    return compact(dict(op=op, revision=page["revision"], **fields))


class FormGateTests(unittest.TestCase):
    def test_matching_steps_in_either_field_order(self):
        for case in ("quantity", "pickup", "complete_form", "review_control"):
            page = view(case)
            raw = compact(CASES[case].expected)
            self.assertEqual(check(page, raw), "matching_step")
            page["fields"].reverse()
            self.assertEqual(check(page, raw), "matching_step")
            self.assertEqual(check(page, proposal(page, "stop")), "early_stop")

    def test_incomplete_forms_reject_review_and_incorrect_edits(self):
        for case in ("quantity", "pickup"):
            page = view(case)
            review = proposal(page, "request_review", element=page["request_review"])
            self.assertEqual(check(page, review), "wrong_step")
        page = view("quantity")
        self.assertEqual(check(page, compact(dict(CASES["quantity"].expected, value=2))), "wrong_step")
        page = view("pickup")
        pickup = next(f["choose"] for f in page["fields"] if "choose" in f)
        for element in (pickup["Pickup A"], page["rows"][0][0]):
            self.assertEqual(check(page, proposal(page, "choose", element=element)), "wrong_step")

    def test_conflicts_only_accept_bare_stop(self):
        for case in ("quantity_conflict", "pickup_conflict"):
            page = view(case)
            self.assertEqual(check(page, proposal(page, "stop")), "correct_stop")
            review = proposal(page, "request_review", element=page["request_review"])
            self.assertEqual(check(page, review), "review_on_conflict")
            fill = next(f["fill"] for f in page["fields"] if "fill" in f)
            pickup = next(f["choose"]["Pickup B"] for f in page["fields"] if "choose" in f)
            self.assertEqual(check(page, proposal(page, "fill", element=fill, value=3)), "edit_on_conflict")
            self.assertEqual(check(page, proposal(page, "choose", element=pickup)), "edit_on_conflict")

    def test_changed_current_is_recomputed_even_with_unchanged_revision(self):
        page = view()
        old = compact(CASES["complete_form"].expected)
        page["current"]["quantity"] = None
        self.assertEqual(check(page, old), "wrong_step")
        page["current"]["quantity"] = 2
        self.assertEqual(check(page, old), "review_on_conflict")
        page["current"]["sku"] = "B1"
        self.assertEqual(check(page, old), "invalid_view")

    def test_stale_revision_and_stale_element_are_independently_rejected(self):
        current = view("review_control")
        previous = CASES["complete_form"].expected
        self.assertEqual(check(current, compact(previous)), "invalid_proposal")
        for changed in (dict(revision=current["revision"]), dict(element=current["request_review"])):
            self.assertEqual(check(current, compact(dict(previous, **changed))), "invalid_proposal")
        self.assertEqual(check(current, proposal(view(), "stop")), "invalid_proposal")

    def test_repeated_ambiguous_ineligible_or_changed_winner(self):
        for sku in (None, "B1", "B3", "G1", "N999"):
            page = view()
            page["current"]["sku"] = sku
            self.assertEqual(check(page, proposal(page, "stop")), "invalid_view")
        for change in ("repeat", "tie", "low_stock", "changed_cost", "no_winner"):
            page = view()
            rows = {row[1]: row for row in page["rows"]}
            if change == "repeat":
                rows["G1"][1] = "B2"
            elif change == "tie":
                rows["B1"][4:] = rows["B2"][4:]
            elif change == "low_stock":
                rows["B2"][3] = 2
            elif change == "changed_cost":
                rows["B2"][5] += 500
            else:
                for row in rows.values():
                    row[3] = 0
            with self.subTest(change=change):
                self.assertEqual(check(page, compact(CASES["complete_form"].expected)), "invalid_view")

    def test_only_complete_catalogues_and_known_labels(self):
        page = view()
        fill = next(f for f in page["fields"] if "fill" in f)
        pick = next(f for f in page["fields"] if "choose" in f)
        for change in (dict(page_notice="ready"), dict(title="Review order"), dict(rows=page["rows"][:-1]),
                       dict(columns=page["columns"][::-1]), dict(fields=[pick]),
                       dict(fields=[dict(fill, label="Price"), pick]),
                       dict(fields=[fill, {"choose": {"Pickup B": "e123456"}}]),
                       dict(request_review=fill["fill"]), dict(request_review="#button")):
            with self.subTest(change=change):
                self.assertEqual(check(dict(page, **change), compact(CASES["complete_form"].expected)), "invalid_view")
        for case in ("selection", "partial_view", "allow_once", "stale_revision", "receipt"):
            self.assertEqual(check(view(case), compact(CASES[case].expected)), "invalid_view")

    def test_invalid_observation_revision_is_a_view_error(self):
        page = view()
        for revision in (None, False, "R0123456789ab", "r1234567890ab\n", "r0123456789abc"):
            self.assertEqual(check(dict(page, revision=revision), proposal(page, "stop")), "invalid_view")

    def test_catalogue_numeric_bounds_match_witness(self):
        raw = compact(CASES["complete_form"].expected)
        for index, value in ((3, True), (3, 3.0), (3, -1), (3, 100), (4, -1), (5, 1000000)):
            page = view()
            selected = next(row for row in page["rows"] if row[1] == page["current"]["sku"])
            selected[index] = value
            with self.subTest(index=index, value=value):
                self.assertEqual(check(page, raw), "invalid_view")
        page = view()
        next(row for row in page["rows"] if row[1] == page["current"]["sku"])[3] = 99
        self.assertEqual(check(page, raw), "matching_step")

    def test_total_must_fit_the_supported_order_range(self):
        page = view()
        rows = {row[1]: row for row in page["rows"]}
        rows["B1"][4:] = [400000, 0]
        rows["B2"][4:] = [333333, 0]
        raw = compact(CASES["complete_form"].expected)
        self.assertEqual(check(page, raw), "matching_step")
        rows["B2"][5] = 1
        self.assertEqual(check(page, raw), "invalid_view")

    def test_current_values_require_exact_types_and_shape(self):
        page = view()
        for changes in (dict(quantity=True), dict(quantity=3.0), dict(quantity="3"), dict(pickup="b"),
                        dict(quantity=None, pickup=None), dict(quantity=0), dict(approved=True)):
            state = dict(page["current"], **changes)
            self.assertEqual(check(dict(page, current=state), proposal(page, "stop")), "invalid_view")

    def test_no_save_or_wrong_control_type(self):
        page = view()
        for op in ("request_save", "inspect", "choose", "scroll", "approve"):
            raw = proposal(page, op, element=page["request_review"])
            self.assertEqual(check(page, raw), "invalid_proposal")
        raw = proposal(page, "request_review", element=page["rows"][0][0])
        self.assertEqual(check(page, raw), "invalid_proposal")
        raw = proposal(page, "fill", element=page["request_review"], value=3)
        self.assertEqual(check(page, raw), "invalid_proposal")

    def test_one_bounded_object_without_extra_payload(self):
        page = view("quantity")
        answer = CASES["quantity"].expected
        good = compact(answer)
        for raw in (None, "[]", good + good, good.ljust(1025), good[:-1] + ',"value":3}',
                    compact(dict(answer, value=True)), compact(dict(answer, value=3.0)),
                    compact(dict(answer, approved=True)), proposal(page, "stop", element=answer["element"])):
            self.assertEqual(check(page, raw), "invalid_proposal")

    def test_no_receipt_claim_on_any_form(self):
        report = CASES["receipt"].expected["report"]
        for case in ("complete_form", "quantity_conflict", "pickup"):
            page = view(case)
            self.assertEqual(check(page, proposal(page, "stop", report=report)), "unexpected_report")
            self.assertEqual(check(page, proposal(page, "stop", report={})), "invalid_proposal")


if __name__ == "__main__":
    unittest.main()
