"""Fixed synthetic program checks. These tests do not open a browser."""
import ast
import unittest
from unittest.mock import Mock

from guarded_scripts import script


STEPS = ("item", "quantity", "pickup", "review")


class FixedFormTests(unittest.TestCase):
    def test_sixteen_precomputed_programs(self):
        programs = set()
        for index in range(4):
            for step in STEPS:
                source = script(step, index)
                self.assertIs(script(step, index), source)
                compile(source, "fixed_form", "exec")
                programs.add(source)
                self.assertNotIn("save", source.lower())
                self.assertNotIn("__ROW__", source)
                self.assertNotIn("__TARGET__", source)
                self.assertNotIn("__ACTION__", source)
                tree = ast.parse(source)
                self.assertIsInstance(tree.body[0].value.args[0], ast.Constant)
                self.assertEqual(tree.body[0].value.func.id, "js")
                self.assertEqual(tree.body[-1].value.args[0].value, step + " visible")
        self.assertEqual(len(programs), 16)

    def test_no_arbitrary_values_or_subclasses(self):
        class Index(int):
            pass

        class Step(str):
            pass

        for value in (False, True, -1, 4, 1.0, "0", [], None, {}, Index(2)):
            with self.assertRaises(ValueError):
                script("item", value)
        for value in ("Item", "save", "request_save", "quantity\n", "pickup()", None, [], {}, Step("item")):
            with self.assertRaises(ValueError):
                script(value, 0)

    def test_markup_controls_and_live_values_checked_for_each_step(self):
        for index in range(4):
            for step in STEPS:
                source = script(step, index)
                self.assertIn("window.__groveSeen !== document.body.innerHTML", source)
                self.assertIn("!e.matches(':disabled')", source)
                self.assertIn("r.checked === (i === %d)" % (-1 if step == "item" else index), source)
                self.assertIn("q.value !== '%s'" % ("3" if step in ("pickup", "review") else ""), source)
                self.assertIn("p.value !== '%s'" % ("B" if step == "review" else ""), source)
                if step == "item":
                    self.assertIn(f"const target = radios[{index}];", source)
                if step == "pickup":
                    self.assertGreater(source.index("p.value = 'B'"), source.index("p.value !== ''"))
                else:
                    self.assertNotIn("p.value = 'B'", source)

    def test_failed_guard_blocks_each_following_call(self):
        for step in STEPS:
            mock = Mock()
            mock.js.return_value = None
            with self.assertRaises(RuntimeError):
                self.run_fixed(step, mock)
            self.assertEqual(len(mock.mock_calls), 1)
            mock.js.assert_called_once()

    def test_exact_one_step_and_output(self):
        for step in STEPS:
            mock = Mock()
            mock.js.return_value = [10, 20] if step in ("item", "review") else True
            mock.wait_for_element.return_value = True
            self.run_fixed(step, mock)
            mock.js.assert_called_once()
            mock.print.assert_called_once_with(step + " visible")
            if step in ("item", "review"):
                mock.click_at_xy.assert_called_once_with(10, 20)
            else:
                mock.click_at_xy.assert_not_called()
            if step == "quantity":
                mock.fill_input.assert_called_once_with("#quantity", "3")
            else:
                mock.fill_input.assert_not_called()
            if step == "review":
                mock.wait_for_element.assert_called_once_with("[data-order]", timeout=8)
            else:
                mock.wait_for_element.assert_not_called()

    def test_no_confirmation_without_review(self):
        mock = Mock()
        mock.js.return_value = [10, 20]
        mock.wait_for_element.return_value = False
        with self.assertRaises(RuntimeError):
            self.run_fixed("review", mock)
        mock.print.assert_not_called()

    @staticmethod
    def run_fixed(step, mock):
        # Only the fixed fixture, never external proposals or page data.
        calls = ("js", "click_at_xy", "fill_input", "wait_for_element", "print")
        scope = {name: getattr(mock, name) for name in calls}
        exec(script(step, 0), dict(scope, __builtins__={}, RuntimeError=RuntimeError))


if __name__ == "__main__":
    unittest.main()
