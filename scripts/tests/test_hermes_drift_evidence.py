"""Small synthetic reports exercise the offline verifier without storing upstream artifacts."""
from contextlib import redirect_stderr, redirect_stdout
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


spec = importlib.util.spec_from_file_location(
    'evidence', Path(__file__).resolve().parents[1] / 'verify_hermes_drift_evidence.py')
evidence = importlib.util.module_from_spec(spec)
spec.loader.exec_module(evidence)


def fixture(role):
    pin = evidence.PINS[role][0]
    current = dict(commit=pin, requested_ref=pin, resolved_ref=pin)
    report = dict(current=current, baseline_commit=evidence.BASELINE, mobile_review_required=True,
                  mobile_relevant_changes={'changed_used_handlers': {'receipt': {'after': role}},
                                           'removed_mcp_catalog': {'install_http_status': 410}},
                  changed_source_modules=['canonical_controls'])
    findings = evidence.digest(report)
    current['contract'] = {'routes': ['GET /read'], 'handlers': {'receipt': role}}
    current['source_cache'] = dict(verified_hits=265, verified_downloads=0)
    return report, (pin, evidence.digest(current['contract']), findings)


class DriftEvidenceTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.files = {name: Path(folder.name) / (name + '.json') for name in ('stable', 'main')}
        self.reports, self.pins = {}, {}
        for role in self.files:
            self.reports[role], self.pins[role] = fixture(role)

    def verify(self, expected=3, raw_main=None, synthetic=True):
        for role, path in self.files.items():
            text = raw_main if raw_main is not None and role == 'main' else json.dumps(self.reports[role])
            path.write_text(text, encoding='utf-8')
        out, err = io.StringIO(), io.StringIO()
        pins = self.pins if synthetic else evidence.PINS
        with patch.object(evidence, 'PINS', pins), redirect_stdout(out), redirect_stderr(err):
            status = evidence.main(['--stable', str(self.files['stable']), '--main', str(self.files['main'])])
        self.assertEqual(expected, status)
        if expected == 0:
            result = json.loads(out.getvalue())
            self.assertEqual('exact_open_drift', result['evidence'])
            self.assertIs(True, result['mobile_review_required'])
            self.assertIs(False, result['compatibility_accepted'])
            self.assertEqual('', err.getvalue())
        else:
            self.assertEqual('', out.getvalue())
            self.assertIn('review remains open', err.getvalue())

    def test_only_matching_evidence_with_open_review_and_valid_cache_mix(self):
        self.verify(synthetic=False)
        self.verify(0)
        self.reports['main']['current']['source_cache'].update(verified_hits=122, verified_downloads=143)
        self.verify(0)

    def test_duplicate_pin_and_wrong_baseline(self):
        self.reports['main'] = self.reports['stable']
        self.verify()
        self.reports['main'], _ = fixture('main')
        self.reports['stable']['baseline_commit'] = 'a' * 40
        self.verify()

    def test_omission_same_count_substitutions_and_false_acceptance(self):
        for change in (
            lambda r: r.update(mobile_review_required=False),
            lambda r: r.update(mobile_review_required=1),
            lambda r: r.update(compatibility_accepted=True),
            lambda r: r['current'].update(requested_ref='main'),
            lambda r: r['current']['contract']['handlers'].update(receipt='other'),
            lambda r: r['mobile_relevant_changes']['changed_used_handlers']['receipt'].update(after='other'),
            lambda r: r['mobile_relevant_changes'].pop('removed_mcp_catalog'),
            lambda r: r.update(changed_source_modules=['other']),
            lambda r: r['current'].pop('source_cache'),
            lambda r: r['current']['source_cache'].update(verified_hits=264),
            lambda r: r['current']['source_cache'].update(verified_hits=264, verified_downloads=True),
            lambda r: r['current']['source_cache'].update(verified_hits=266, verified_downloads=-1),
        ):
            with self.subTest(line=change.__code__.co_firstlineno):
                self.reports['main'], _ = fixture('main')
                change(self.reports['main'])
                self.verify()

    def test_truncation_and_duplicate_keys(self):
        self.verify(raw_main='{')
        # A permissive last-value-wins decoder would accept this altered report.
        self.verify(raw_main='{"mobile_review_required":false,' + json.dumps(self.reports['main'])[1:])
