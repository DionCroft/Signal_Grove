import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import threading
import time
import unittest
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('device_ci', ROOT / 'ci_android_device.py')
device = importlib.util.module_from_spec(spec)
spec.loader.exec_module(device)
CLASS = 'org.hermesmobile.app.FixtureTest'
CASES = [dict(class_name=CLASS, method='example')]


def status(code, method='example'):
    return (f'INSTRUMENTATION_STATUS: class={CLASS}\nINSTRUMENTATION_STATUS: test={method}\n'
            f'INSTRUMENTATION_STATUS_CODE: {code}\n')


class DeviceProgressTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.log = Path(folder.name) / 'instrumentation.log'
        self.events = self.log.with_name('instrumentation-progress.jsonl')
        self.console = io.StringIO()

    def rows(self):
        return [json.loads(line) for line in self.events.read_text(encoding='utf-8').splitlines()]

    def command(self, *args, **kwargs):
        return device.monitored_native(['owned-adb', *args], os.environ, self.log, CASES, **kwargs)

    def test_split_start_flushes_before_command_exit_and_original_evidence_is_unchanged(self):
        output = status(1) + 'INSTRUMENTATION_STATUS: stream=private text\n' + status(0) + 'OK (1 test)\n'

        def child(argv, *, stdout, **options):
            self.assertEqual(6000, options['timeout'])
            self.assertFalse(options['check'])
            split = output.index('example') + 3
            for part in (output[:split], output[split:len(status(1))]):
                stdout.write(part.encode())
                stdout.flush()
                if part == output[:split]:
                    time.sleep(0.15)
            limit = time.monotonic() + 3
            while time.monotonic() < limit and 'start' not in self.console.getvalue():
                time.sleep(0.01)
            self.assertEqual(['start'], [r['event'] for r in self.rows()])
            stdout.write(output[len(status(1)):].encode())
            stdout.flush()
            return subprocess.CompletedProcess(argv, 0)

        with contextlib.redirect_stdout(self.console), patch.object(subprocess, 'run', side_effect=child) as run:
            self.assertEqual(1, device.run_instrumentation(self.command, self.log, shard_index=0))
        run.assert_called_once()
        self.assertEqual(output, self.log.read_text(encoding='utf-8'))
        self.assertEqual(['start', 'finish'], [r['event'] for r in self.rows()])
        self.assertNotIn('private text', self.console.getvalue() + self.events.read_text())

    def test_deadline_preserves_partial_log_and_never_converts_a_start_to_a_finish_or_retries(self):
        timeout = subprocess.TimeoutExpired(['owned-adb'], 6000)
        partial = status(1) + 'INSTRUMENTATION_STATUS: stack=private detail\nOK (1 test)\nunfinished'

        def child(*args, stdout, **kwargs):
            stdout.write(partial.encode())
            stdout.flush()
            raise timeout

        with contextlib.redirect_stdout(self.console), patch.object(subprocess, 'run', side_effect=child) as run:
            with self.assertRaises(subprocess.TimeoutExpired) as failure:
                device.run_instrumentation(self.command, self.log, shard_index=1)
        run.assert_called_once()
        self.assertIs(timeout, failure.exception)
        self.assertEqual(partial.encode(), timeout.stdout)
        self.assertEqual(partial, self.log.read_text(encoding='utf-8'))
        self.assertEqual(['start', 'unfinished'], [r['event'] for r in self.rows()])
        self.assertNotIn('private detail', self.console.getvalue() + self.events.read_text())
        result = json.loads(self.log.with_name('instrumentation-result.json').read_text())
        self.assertTrue(result['timed_out'])
        self.assertFalse(result['success_criteria_met'])

    def test_safe_inventory_only_bounded_timing_and_negative_finish(self):
        bad = '::warning::private'
        noise = (status(1, 'unknown') + status(1, bad) + 'x' * 1024 + status(1) +
                 'INSTRUMENTATION_STATUS: test=private\n' + status(1))
        self.log.write_bytes((noise + (status(1) + status(-3)) * 50).replace('\n', '\r\n').encode())
        stopped = threading.Event()
        stopped.set()
        cases = CASES + [dict(class_name=CLASS, method=bad)]
        with contextlib.redirect_stdout(self.console), patch.object(time, 'monotonic', side_effect=[2.0, 5.5]):
            device.follow_native_cases(self.log, cases, stopped, started=1.0)
        self.assertEqual([dict(event='start', **CASES[0], at_seconds=1.0),
                          dict(event='finish', **CASES[0], at_seconds=4.5, code=-3, duration_seconds=3.5)],
                         self.rows())
        self.assertNotRegex(self.console.getvalue() + self.events.read_text(), r'private|warning|unknown')

    def test_diagnostic_artifact_is_collected_even_on_failure(self):
        workflow = (ROOT.parent / '.github/workflows/android-ci.yml').read_text(encoding='utf-8')
        self.assertIn('/hermes-device-qa/instrumentation-progress.jsonl', workflow)
        self.assertIn('/hermes-device-qa/instrumentation.log', workflow)


if __name__ == '__main__':
    unittest.main()
