"""Verify the two 2026-12-15 open drift projections offline. Never accept compatibility."""
import argparse
import hashlib
import json
from pathlib import Path
import sys


BASELINE = 'f0d94882e89ab8d4098b5bb2f166adfb9ee0a0ab'
# SHA of upstream, SHA256(current.contract), SHA256(all other evidence except cache counters).
PINS = {
    'stable': (
        '0d1146454c1f98757ec420f14ab480c29dc8367e',
        '262083392519f6feb2452c5910a73e6c46904dd32be6cc8fb18b07e985cee05b',
        'eaa72d0043fab9d9677f59e07bd26ad75884460685c8cda85e597f540d97f819',
    ),
    'main': (
        'fa49b1d5b6d0339d12539b5d41043a5dc33df76d',
        '1eee9fbbae11db62de0bd2e4aa8fbfe2eb17f2a10556276dfec9b1220f850806',
        '5593bff2997379acdd9c6dea6eb183fbdc32fa465e1b89117697c5400acf710e',
    ),
}


def digest(value):
    canonical = json.dumps(value, sort_keys=True, separators=(',', ':'), allow_nan=False)
    return hashlib.sha256(canonical.encode('utf-8')).hexdigest()


def unique_object(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError('Duplicate report field')
    return obj


def verify(role, path):
    pin, contract_sha, report_sha = PINS[role]
    if not path.is_file() or path.stat().st_size > 4 * 1024 * 1024:
        raise ValueError('Expected a bounded report file')
    report = json.loads(path.read_text(encoding='utf-8'), object_pairs_hook=unique_object)
    current = report['current']
    if (report['baseline_commit'] != BASELINE or report['mobile_review_required'] is not True
            or any(current[key] != pin for key in ('requested_ref', 'resolved_ref', 'commit'))):
        raise ValueError('Wrong baseline, pin or review status')
    # The workflow uses a verified public-source cache. Only the hit/download split can vary.
    counts = current.pop('source_cache')
    if (not isinstance(counts, dict) or set(counts) != {'verified_hits', 'verified_downloads'}
            or any(type(n) is not int or n < 0 for n in counts.values())
            or sum(counts.values()) != 265):
        raise ValueError('Incomplete source inspection')
    if digest(current.pop('contract')) != contract_sha:
        raise ValueError('Contract changed')
    if digest(report) != report_sha:
        raise ValueError('Findings or evidence changed')
    return {'commit': pin, 'open_changed_handlers': len(report['mobile_relevant_changes']['changed_used_handlers'])}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--stable', required=True, type=Path)
    parser.add_argument('--main', required=True, type=Path)
    args = parser.parse_args(argv)
    result = {'compatibility_accepted': False, 'mobile_review_required': True}
    for role in ('stable', 'main'):
        try:
            result[role] = verify(role, getattr(args, role))
        except (OSError, ValueError, TypeError, KeyError, RecursionError):
            print(f'{role} evidence missing, malformed or changed. Compatibility review remains open.', file=sys.stderr)
            return 3
    print(json.dumps({'evidence': 'exact_open_drift', **result}, sort_keys=True))
    return 0


if __name__ == '__main__':
    sys.exit(main())
