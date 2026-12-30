"""Offline checks for the bounded model proposal and envelope readers."""
import json
import unittest

from planner_action import parse_action, strict_object


REVISION = "r0123456789ab"
CONTROLS = {
    "e012abc": "choose", "ea00b11": "fill", "e100001": "request_review",
    "e110002": "request_save", "effff00": "inspect", "e0abcde": "scroll",
}
CHOOSE = dict(op="choose", revision=REVISION, element="e012abc")
FILL = dict(op="fill", revision=REVISION, element="ea00b11", value=3)
STOP = dict(op="stop", revision=REVISION)
REPORT = dict(reference="ORDER-ABC012DEF345", sku="B2", quantity=3, pickup="B",
              currency="GBP", total_pence=615)


class PlannerTests(unittest.TestCase):
    def reject(self, raw, code, revision=REVISION, controls=CONTROLS):
        with self.assertRaises(ValueError) as failure:
            parse_action(raw if isinstance(raw, str) else json.dumps(raw), revision, controls)
        self.assertEqual(failure.exception.args, (code,))
        self.assertIsNone(failure.exception.__context__)

    def test_flat_envelopes_and_one_nested_level(self):
        value = {"content": "Ask about [A] or {B}", "metrics": {"tokens": 42, "ok": True, "other": None}}
        raw = "\n" + json.dumps(value) + "  "
        self.assertEqual(strict_object(raw, len(raw)), value)
        self.assertEqual(strict_object('{"x":"茶"}', 11), {"x": "茶"})
        with self.assertRaisesRegex(ValueError, "^too_large$"):
            strict_object('{"x":"茶"}', 10)

    def test_json_structure_numbers_and_unicode_fail_without_retaining_input(self):
        for raw in (
            None, b"{}", "", "null", "true", "42", '"text"', "[]", '[{}]', '{"x":[]}',
            '{"x":{"y":[1]}}', '{"x":{"y":{"z":1}}}', '{"x":1,"x":2}',
            r'{"report":{"sku":"B2","\u0073ku":"B2"}}', '{"x":NaN}', '{"x":-Infinity}',
            '{"x":Infinity}', '{"x":1.0}', '{"x":1e999}', '{"x":01}', '{"x":"\ud800"}',
            r'{"x":"\ud800"}', r'{"\ud800":1}', "\ufeff{}", "Here is the action\n{}", "{}{}",
            '{"sensitive":"never repeat this" trailing}', '{"sensitive":' * 1200 + "{}" + "}" * 1200,
        ):
            with self.assertRaises(ValueError) as failure:
                strict_object(raw, 32_768)
            self.assertEqual(failure.exception.args, ("invalid_json",))
            self.assertIsNone(failure.exception.__context__)

    def test_one_response_and_utf8_limit(self):
        raw = json.dumps(CHOOSE)
        self.assertEqual(parse_action(raw.ljust(1024), REVISION, CONTROLS), CHOOSE)
        self.reject(raw.ljust(1025), "too_large")
        self.reject('{"x":"' + "茶" * 350 + '"}', "too_large")
        self.reject(raw + "\n" + raw, "invalid_json")
        self.reject(raw + " extra reply", "invalid_json")
        self.reject(raw[:-1] + r',"\u006fp":"choose"}', "invalid_json")

    def test_every_operation_requires_its_specific_offered_control(self):
        for element, op in CONTROLS.items():
            action = dict(op=op, revision=REVISION, element=element)
            if op == "fill":
                action["value"] = 3
            self.assertEqual(parse_action(json.dumps(action), REVISION, CONTROLS), action)
            self.reject(action, "invalid_element", controls={})
            self.reject(action, "invalid_element", controls={element: "fill" if op != "fill" else "choose"})
            if op != "fill":
                self.reject(dict(action, value=3), "invalid_action")

    def test_no_unknown_operation_or_additional_payload(self):
        for op in ("click", "allow_once", "browser_exec", "execute", "Choose", None, {}, False):
            self.reject(dict(CHOOSE, op=op), "invalid_action")
        for extra in ("code", "url", "selector", "reference", "report", "approval", "script"):
            self.reject(dict(CHOOSE, **{extra: "untrusted"}), "invalid_action")
        self.reject(dict(op="fill", revision=REVISION, element=FILL["element"]), "invalid_action")

    def test_revision_must_be_exact_even_for_stop(self):
        for action in (CHOOSE, STOP):
            self.reject(dict(action, revision="rfedcba987654"), "invalid_revision")
            self.reject({"op": action["op"]}, "invalid_revision")
            for revision in ("R0123456789ab", "r0123456789aB", "r0123456789a", REVISION + "\n", 1, None):
                self.reject(dict(action, revision=revision), "invalid_revision", revision=revision)

    def test_malformed_ids_are_rejected_even_if_supplied_in_registry(self):
        for element in ("e00000A", "efffff", "efffffff", "e000000\n", "e00000０", "#save",
                        "https://invalid.test/", "javascript:void(0)", True, 7, None):
            self.reject(dict(CHOOSE, element=element), "invalid_element", controls={element: "choose"})
        self.reject(dict(CHOOSE, element={}), "invalid_element")
        self.reject(dict(CHOOSE, element="e333333"), "invalid_element")

    def test_only_integer_fill_in_range(self):
        for value in (1, 3, 99):
            action = dict(FILL, value=value)
            self.assertEqual(parse_action(json.dumps(action), REVISION, CONTROLS), action)
        for value in (True, False, None, 0, -1, 100, "3", "3; submit", {}):
            self.reject(dict(FILL, value=value), "invalid_value")
        self.reject(dict(FILL, value=3.0), "invalid_json")

    def test_stop_needs_no_element_and_accepts_exact_report(self):
        self.assertEqual(parse_action(json.dumps(STOP), REVISION, {}), STOP)
        for sku in ("B1", "B2", "B3", "G1", "N000", "N999"):
            for quantity, pickup, total in ((1, "A", 0), (99, "B", 999_999)):
                report = dict(REPORT, sku=sku, quantity=quantity, pickup=pickup, total_pence=total)
                action = dict(STOP, report=report)
                self.assertEqual(parse_action(json.dumps(action), REVISION, {}), action)
        self.reject(dict(STOP, element=CHOOSE["element"]), "invalid_action")
        self.reject(dict(STOP, reference=REPORT["reference"]), "invalid_action")

    def test_stop_rejects_extra_or_partial_report_and_wrong_types(self):
        for report in (None, "ORDER-ABC012DEF345", True, {}, dict(REPORT, script="untrusted")):
            self.reject(dict(STOP, report=report), "invalid_report")
        for field in REPORT:
            partial = REPORT.copy()
            del partial[field]
            self.reject(dict(STOP, report=partial), "invalid_report")
        invalid = {
            "reference": ("ORDER-abc012DEF345", "ORDER-ABC012DEF34", "ORDER-ABC012DEF345\n", None),
            "sku": ("B4", "G2", "N１２３", "N17", "N0000", "B1 ", True),
            "quantity": (0, 100, True, "3"),
            "pickup": ("a", "C", "A\n"),
            "currency": ("USD", "gbp", None),
            "total_pence": (-1, 1_000_000, "615", False),
        }
        for field, values in invalid.items():
            for value in values:
                self.reject(dict(STOP, report=dict(REPORT, **{field: value})), "invalid_report")


if __name__ == "__main__":
    unittest.main()
