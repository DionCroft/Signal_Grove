"""Exercise the durable step checker using only synthetic arguments."""
import json
import unittest

from audit_guarded_steps import FORM, verify_programs
from guarded_scripts import script
from hermes_driver import browser_scripts
from selector_scripts import observe_script


class StepAuditTest(unittest.TestCase):
    def setUp(self):
        self.run = "a" * 32
        self.url = "http://127.0.0.1:32123/lab/" + self.run
        self.names = ["catalogue", *FORM, "save", "readback"]
        self.programs = dict(browser_scripts(self.url), catalogue=observe_script(self.url))
        self.programs.update({name: script(name, 2) for name in FORM})

    def rows(self):
        return [json.dumps([dict(id="call_lab_" + name, function=dict(
            name="browser_exec", arguments=json.dumps(dict(code=self.programs[name], timeout_s=25))))])
                for name in self.names]

    def test_refusal_and_success_prefixes(self):
        for n in (2, 3, 4, 5, 7):
            verify_programs(self.rows()[:n], self.run, 2, self.names[:n])

    def test_changed_code_even_when_call_id_is_correct(self):
        for step in self.names:
            with self.subTest(step=step), self.assertRaises(AssertionError):
                self.programs[step] += "\n# extra"
                try:
                    verify_programs(self.rows(), self.run, 2, self.names)
                finally:
                    self.programs[step] = self.programs[step].removesuffix("\n# extra")

    def test_wrong_run_row_or_tab(self):
        for run, index in (("b" * 32, 2), (self.run, 1)):
            with self.assertRaises(AssertionError):
                verify_programs(self.rows(), run, index, self.names)
        self.programs["readback"] = self.programs["readback"].replace("32123", "32124")
        with self.assertRaises(AssertionError):
            verify_programs(self.rows(), self.run, 2, self.names)

    def test_double_save_and_omissions(self):
        rows = self.rows()
        for changed in (rows[:-1], rows[:-1] + [rows[-2]], rows[:-1] + rows[-2:],
                        [rows[0], *rows[2:]], rows[:4] + [rows[5], rows[4], rows[6]]):
            with self.assertRaises(AssertionError):
                verify_programs(changed, self.run, 2, self.names)

    def test_extra_call_or_argument(self):
        for extra in (True, False):
            rows = self.rows()
            value = json.loads(rows[2])
            if extra:
                value *= 2
            else:
                fn = value[0]["function"]
                fn["arguments"] = json.dumps(dict(json.loads(fn["arguments"]), extra=True))
            rows[2] = json.dumps(value)
            with self.assertRaises(AssertionError):
                verify_programs(rows, self.run, 2, self.names)
