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
POOL_PINS = ('d8778557d325ba4ad5c7da02ec9717c7e7b72e66', 'cf3dc27398a3c817d745e10785bc3a8bbff9fe3b',
             'c4cdf6b0daeb7633e4b3145ebe3cba37b2d43aec')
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
    def test_earlier_trees_keep_the_original_split_and_one_exact_absence(self):
        self.assertEqual(set(PINS + POOL_PINS), c.CATALOG_RETIREMENT_PINS)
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

    def test_credential_pool_moves_only_for_reviewed_commits(self):
        self.assertEqual(set(POOL_PINS), set(c.POOL_SPLIT_PINS))
        old = c.contract_source_paths(PINS[0])
        expected = {f'credential_pool_{part}': f'agent/credential_pool/{part}.py'
                    for part in ('entries', 'logins', 'pool', 'providers', 'seeding')}
        for pin in POOL_PINS:
            self.assertEqual(old | expected | {'credential_pool': 'agent/credential_pool/__init__.py'},
                             c.contract_source_paths(pin))
            self.assertTrue(c.reviewed_source_absence('mcp_catalog', CATALOG, pin))
            self.assertEqual('agent/credential_pool.py', c.contract_source_paths(pin[:12])['credential_pool'])
            for name in ('credential_pool', *expected):
                with patch.dict(c.EXTRA_SOURCES, {name: 'unexpected.py'}), self.assertRaises(ValueError):
                    c.contract_source_paths(pin)

    def test_reviewed_bootstrap_identifies_explicit_schema_move_and_checks_both_digests(self):
        default = 'class _HermesApp(FastAPI): pass\napp = _HermesApp()\n'
        moved = default.replace('_HermesApp()', '_HermesApp(openapi_url="/api/openapi.json")')
        for pin, source, route in zip(POOL_PINS, (default, moved, moved), ('/openapi.json', '/api/openapi.json', '/api/openapi.json'), strict=True):
            digest = hashlib.sha256(source.encode()).hexdigest()
            router = hashlib.sha256(ROUTER.encode()).hexdigest()
            with (self.subTest(pin=pin), self.scope(), patch.dict(TEXT, {'web.py':source}),
                  patch.object(c, 'resolve', return_value=('reviewed', pin)),
                  patch.object(c, 'github_source', side_effect=self.fetch),
                  patch.dict(c.POOL_SPLIT_PINS, {pin: (router, digest)})):
                snap = c.snapshot(pin)
                self.assertEqual([f'GET {route}'], [r for r in snap['contract']['management_routes'] if 'openapi' in r])
                self.assertTrue(c.compare(baseline(snap['contract']), snap)['mobile_review_required'])
                with patch.dict(TEXT, {'web.py':source+'# changed'}), self.assertRaisesRegex(ValueError, 'constructor'):
                    c.snapshot(pin)
                with patch.dict(TEXT, {MCP:ROUTER + '# changed'}), self.assertRaisesRegex(ValueError, 'removal'):
                    c.snapshot(pin)
                with patch.object(c, 'resolve', return_value=('unreviewed', PINS[0])), self.assertRaisesRegex(ValueError, 'OpenAPI'):
                    c.snapshot(PINS[0])

    def test_pool_source_change_alone_requires_review(self):
        before = dict(routes=[], static_features={}, job_constraints={}, job_update_fields=[],
                      source_hashes=dict.fromkeys({'credential_pool'} | c.POOL_SPLIT_DEPENDENCIES.keys(), 'a' * 64))
        for key in before['source_hashes']:
            after = copy.deepcopy(before)
            after['source_hashes'][key] = 'b' * 64
            report = c.compare(baseline(before), {'commit': OTHER, 'contract': after})
            self.assertTrue(report['mobile_review_required'])
            self.assertEqual([key], report['mobile_relevant_changes']['changed_pool_sources'])

    def management_fixture(self, pin):
        stable = pin == POOL_PINS[0]
        fields = {'credential_pool:PooledCredential.' + name: hashlib.sha256(name.encode()).hexdigest()
                  for name in c.POOL_FIELD_NAMES}
        upstream = dict(routes=[], static_features={}, job_constraints={}, job_update_fields=[],
                        request_fields=fields, source_hashes={}, management_routes=['GET /openapi.json'])
        current = copy.deepcopy(upstream)
        current['request_fields'] = {key.replace('credential_pool:', 'credential_pool_entries:'): value
                                     for key, value in fields.items()}
        current['request_fields']['kanban_api:CommentBody.author'] = (
            '61bc67e4543e86e3be840cd4f0f7071011ef2f1a9178a2de9ed0a1ae3a9007b2')
        current['handlers'] = {
            'mcp:list_removed_catalog': '1' * 64, 'mcp:install_removed_catalog_entry': '2' * 64,
            'credential_pool:import:PooledCredential': '3e6bbf03dda48471d027b3847ce0ead70dced143d3ee49471c56501bc2cea3b2',
            'kanban_api:add_comment': '12baf50ff9ac6eba662d7f17bc1a0f0f10afdbffafea85d5a986653e81e0030b',
            'kanban_api:_dashboard_author': '49d00f38b0f7f323852f3e4afa82c53bb1ba9d85a41c4e39005133b83505da92',
        }
        current['management_routes'] = [
            'GET /openapi.json' if stable else 'GET /api/openapi.json',
            'POST /api/mcp/servers/{name:path}/auth', 'POST /api/mcp/servers',
            'GET /api/mcp/catalog', 'POST /api/mcp/catalog/install',
            *[route if stable else route.replace('{name}', '{name:path}') for route in (
                'POST /api/mcp/servers/{name}/test', 'PUT /api/mcp/servers/{name}/enabled',
                'PUT /api/mcp/servers/{name}/tools', 'DELETE /api/mcp/servers/{name}')],
        ]
        current['source_hashes'] = dict(
            mcp=c.POOL_SPLIT_PINS[pin][0], web_bootstrap=c.POOL_SPLIT_PINS[pin][1],
            mcp_catalog=hashlib.sha256(b'').hexdigest(),
            credential_pool='6a6d82d43f6d2ea935562b777c35df3503d6db8519b3a14bd97458b90c19f0e8',
            credential_pool_entries=c.POOL_ENTRIES_DIGESTS[pin],
            kanban_api=('3e478dc886c2cff0dd72fd7ed288339c3488d1d1123670be7d07e2ff23f0485d' if stable else
                        '1b596f7571c3ee8d6db2bcc70064bcc196290375a36c64fd474ff77bb291a83f'),
            models=('7e46530032474d6bce5b5d843d465c7f1f66f05503c376af9cedf99d7c13e57a' if stable else
                    '844ac4c69b7c1a41425da918f8ae4dc7f2af857174f290b19cbc9e317f244af7'))
        return upstream, current

    def test_path_classification_does_not_suppress_any_open_reviews(self):
        for pin in POOL_PINS:
            before, after = self.management_fixture(pin)
            original = baseline(before)
            original.update(mobile_used_request_fields=sorted(before['request_fields']),
                            mobile_used_management_routes=['GET /openapi.json'])
            missing = [{'source': 'mcp_catalog', 'path': CATALOG, 'commit': pin}]
            snapshot = dict(commit=pin, contract=after, reviewed_source_absences=missing,
                            removed_mcp_catalog=c.removed_catalog_evidence(after, missing, pin))
            result = c.compare(original, snapshot)
            self.assertTrue(result['mobile_review_required'])
            changes = result['mobile_relevant_changes']
            self.assertEqual(10, len(changes['changed_used_request_fields']))
            self.assertEqual([] if pin == POOL_PINS[0] else ['GET /openapi.json'],
                             changes['removed_used_management_routes'])
            info = result['inspected_management_delta']
            self.assertEqual(10, len(info['same_field_fingerprints_at_new_location']))
            self.assertEqual(1 if pin == POOL_PINS[0] else 5, len(info['mcp_path_converters']))
            self.assertEqual(410, changes['removed_mcp_catalog']['install_http_status'])
            after['request_fields']['credential_pool_entries:PooledCredential.label'] = '9' * 64
            changed = c.compare(original, snapshot)
            self.assertTrue(changed['mobile_review_required'])
            self.assertNotIn('credential_pool:PooledCredential.label',
                             changed['inspected_management_delta']['same_field_fingerprints_at_new_location'])

    def test_unknown_sources_handlers_or_route_spelling_do_not_earn_a_schema_classification(self):
        for pin in POOL_PINS:
            old, new = self.management_fixture(pin)
            for group in ('source_hashes', 'handlers', 'request_fields'):
                for key in new[group]:
                    if key.startswith('mcp:') or key == 'mcp_catalog':
                        continue  # checked by removed_catalog_evidence
                    edited = copy.deepcopy(new)
                    del edited[group][key]
                    with self.subTest(group=group, key=key), self.assertRaises(ValueError):
                        c.inspected_management_delta(old, edited, pin)
            for route in new['management_routes']:
                if '/catalog' in route:
                    continue
                edited = copy.deepcopy(new)
                edited['management_routes'].remove(route)
                with self.subTest(route=route), self.assertRaises(ValueError):
                    c.inspected_management_delta(old, edited, pin)
            for extra in ('GET /api/openapi.json' if pin == POOL_PINS[0] else 'GET /openapi.json',
                          'POST /api/mcp/servers/{name}/auth'):
                edited = copy.deepcopy(new)
                edited['management_routes'].append(extra)
                with self.assertRaises(ValueError):
                    c.inspected_management_delta(old, edited, pin)
            new['request_fields']['models:MCPCatalogInstall.name'] = 'b' * 64
            with self.assertRaises(ValueError):
                c.inspected_management_delta(old, new, pin)

    def test_every_other_watched_file_is_mandatory_at_each_pin(self):
        for pin in PINS + POOL_PINS:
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
