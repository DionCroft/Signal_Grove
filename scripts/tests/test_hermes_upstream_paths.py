"""Exact-pin relocations must preserve drift signals and the removed catalog contract."""
import copy
import hashlib
import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('pin_checker', Path(__file__).resolve().parents[1] / 'check_hermes_contract.py')
c = importlib.util.module_from_spec(spec)
spec.loader.exec_module(c)
PINS = ('0d1146454c1f98757ec420f14ab480c29dc8367e', 'fa49b1d5b6d0339d12539b5d41043a5dc33df76d')
OTHER = 'a' * 40
CATALOG = 'hermes_cli/mcp_catalog.py'
MCP = 'hermes_cli/web_routers/mcp.py'
ROUTER = """@router.get('/api/mcp/catalog')
async def list_removed_catalog():
    return {'entries': [], 'diagnostics': []}
@router.post('/api/mcp/catalog/install')
async def install_removed_catalog_entry():
    raise HTTPException(status_code=410)
"""
TEXT = {
    MCP: ROUTER,
    'api.py': """_STATIC_FEATURE_FLAGS = {'enabled': True}
_MAX_NAME_LENGTH = 160
_MAX_PROMPT_LENGTH = 5000
_UPDATE_ALLOWED_FIELDS = {'enabled'}
def _http_route_table():
    return [('GET', '/v1/kept', handler)]
""",
    'cron.py': 'MIN_GRACE_MINUTES = 0\nMAX_GRACE_MINUTES = 24 * 60\n',
    'web.py': 'app = FastAPI()\n',
}


def tree(files):
    rows = []
    for path, text in files.items():
        data = text.encode()
        oid = hashlib.sha1(b'blob ' + str(len(data)).encode() + b'\0' + data).hexdigest()
        rows.append(dict(path=path, type='blob', mode='100644', size=len(data), sha=oid))
    return dict(sha='b' * 40, truncated=False, tree=rows)


def baseline(contract):
    return {'upstream': {'commit': OTHER, 'contract': contract}, 'mobile_used_routes': [],
            'mobile_used_static_flags': [], 'mobile_used_job_update_fields': []}


class UpstreamPathsTest(unittest.TestCase):
    def test_only_two_additional_trees_have_the_split_and_one_exact_absence(self):
        self.assertEqual(set(PINS), c.CATALOG_RETIREMENT_PINS)
        self.assertEqual('4b1c11e85376f05a66733235e6ad07dc9a1099a2d0d2bf9434600e1ffbd8f18c',
                         c.RETIRED_CATALOG_ROUTER_SHA256)
        original = c.SOURCES | c.EXTRA_SOURCES
        for ref in (OTHER, 'main', 'latest', PINS[0][:12]):
            self.assertEqual(original, c.contract_source_paths(ref))
            self.assertFalse(c.reviewed_source_absence('mcp_catalog', CATALOG, ref))
        for pin in PINS:
            paths = c.contract_source_paths(pin)
            self.assertEqual(c.PERSISTENCE_SOURCE_MOVES | {
                'plugin_settings': c.PLUGIN_SETTINGS_FIELDS_PATH, 'cron_format': c.CRON_FORMAT_PATH,
                'plugin_legacy': 'hermes_cli/left_core_migration/__init__.py',
                'mcp_oauth': 'tools/mcp/auth/flows.py',
                'hosted_room_legacy_import': 'persistence/sqlite/gateway/_hosted_rooms_legacy_import.py',
            }, {name: paths[name] for name in original if original[name] != paths[name]})
            self.assertEqual(17, len(c.SPLIT_DEPENDENCIES))
            self.assertEqual(c.PERSISTENCE_SOURCE_DEPENDENCIES | c.SPLIT_DEPENDENCIES,
                             {key: paths[key] for key in paths.keys() - original.keys()})
            self.assertEqual({'mcp_catalog': CATALOG}, {
                key: path for key, path in paths.items() if c.reviewed_source_absence(key, path, pin)
            })
            self.assertFalse(c.reviewed_source_absence('mcp', CATALOG, pin))
            self.assertFalse(c.reviewed_source_absence('mcp_catalog', MCP, pin))
            for name in ('mcp_catalog', 'mcp', *c.SPLIT_MODULES):
                with patch.dict(c.EXTRA_SOURCES, {name: 'unexpected.py'}), self.assertRaises(ValueError):
                    c.contract_source_paths(pin)

    def test_every_other_watched_file_is_mandatory_at_each_pin(self):
        for pin in PINS:
            required = set(c.contract_source_paths(pin).values()) - {CATALOG}
            self.assertIn(MCP, required)
            inventory = tree(dict.fromkeys(sorted(required), 'x = 1\n'))
            for index, row in enumerate(inventory['tree']):
                partial = inventory['tree'][:index] + inventory['tree'][index + 1:]
                with self.subTest(pin=pin, path=row['path']), patch.object(
                    c, 'github', return_value={**inventory, 'tree': partial}
                ):
                    with self.assertRaises(c.MissingSourcePaths) as failure:
                        c.source_identities(pin)
                    self.assertEqual((row['path'],), failure.exception.paths)

    def scope(self):
        return patch.multiple(c, SOURCES={'api': 'api.py'},
                              EXTRA_SOURCES={'mcp': MCP, 'mcp_catalog': CATALOG,
                                             'web_bootstrap': 'web.py', 'cron_time': 'cron.py'},
                              RETIRED_CATALOG_ROUTER_SHA256=hashlib.sha256(ROUTER.encode()).hexdigest())

    def fetch(self, path, commit):
        if path == CATALOG:
            raise c.GitHubReadError(404)
        return TEXT[path]

    def test_direct_and_cached_reports_preserve_the_removal_even_with_identical_route_names(self):
        for pin in PINS:
            with (self.subTest(pin=pin), self.scope(), tempfile.TemporaryDirectory() as cache,
                  patch.object(c, 'resolve', return_value=('main', pin)),
                  patch.object(c, 'github', return_value=tree(TEXT)),
                  patch.object(c, 'github_source', side_effect=self.fetch)):
                direct = c.snapshot('main')
                cold, warm = c.snapshot('main', Path(cache)), c.snapshot('main', Path(cache))
                self.assertEqual(len(TEXT), cold.pop('source_cache')['verified_downloads'])
                self.assertEqual(len(TEXT), warm.pop('source_cache')['verified_hits'])
                self.assertEqual(direct, cold)
                self.assertEqual(direct, warm)
                report = c.compare(baseline(direct['contract']), direct)
                self.assertTrue(report['mobile_review_required'])
                self.assertEqual({'module': CATALOG, 'list_behavior': 'empty', 'install_http_status': 410,
                                  'router_sha256': hashlib.sha256(ROUTER.encode()).hexdigest()},
                                 report['mobile_relevant_changes']['removed_mcp_catalog'])
                for key in ('removed_mcp_catalog', 'reviewed_source_absences'):
                    missing = copy.deepcopy(direct)
                    del missing[key]
                    with self.assertRaises(ValueError):
                        c.compare(baseline(direct['contract']), missing)

    def test_catalog_reappearance_read_error_or_changed_router_cannot_count_as_removal(self):
        def refuse(path, pin):
            if path == CATALOG:
                raise c.GitHubReadError(403)
            return TEXT[path]

        with self.scope(), patch.object(c, 'resolve', return_value=('main', PINS[0])):
            with patch.object(c, 'github_source', side_effect=refuse), self.assertRaises(c.SourceReadError):
                c.snapshot('main')
            with (patch.object(c, 'github_source', side_effect=self.fetch),
                  patch.dict(TEXT, {MCP: ROUTER.replace('410', '200')}),
                  self.assertRaisesRegex(ValueError, 'Unverified MCP catalog removal')):
                c.snapshot('main')
            appeared = {**TEXT, CATALOG: ''}
            with (tempfile.TemporaryDirectory() as cache, patch.object(c, 'github', return_value=tree(appeared)),
                  patch.object(c, 'github_source', side_effect=lambda path, pin: appeared[path]),
                  self.assertRaisesRegex(ValueError, 'Unverified MCP catalog removal')):
                c.snapshot('main', Path(cache))
            with patch.object(c, 'github_source', side_effect=self.fetch):
                snap = c.snapshot('main')
                for key in ('management_routes', 'handlers'):
                    broken = copy.deepcopy(snap)
                    broken['contract'][key].clear()
                    with self.assertRaises(ValueError):
                        c.compare(baseline(snap['contract']), broken)
                with self.assertRaises(ValueError):
                    c.compare(baseline(snap['contract']), {**snap, 'commit': OTHER})

    def test_split_helper_drift_alone_requires_review(self):
        before = dict(routes=[], static_features={}, job_constraints={}, job_update_fields=[],
                      source_hashes=dict.fromkeys(c.SPLIT_MODULES.keys() | c.SPLIT_DEPENDENCIES.keys(), 'a' * 64))
        for key in before['source_hashes']:
            after = copy.deepcopy(before)
            after['source_hashes'][key] = 'b' * 64
            report = c.compare(baseline(before), {'commit': OTHER, 'contract': after})
            self.assertTrue(report['mobile_review_required'])
            self.assertEqual([key], report['mobile_relevant_changes']['changed_split_sources'])
