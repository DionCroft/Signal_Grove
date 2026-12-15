"""Isolated synthetic Hermes 0.23.6 Webapp checks for the optional exact reconnect overlay."""
from hashlib import sha256
import json
from pathlib import Path

import pytest

from gateway import session_exact_reconnect as exact
from hermes_0236_approval_outcome_fixture import _held
from hermes_0236_private_idle_fixture import _socket, _ticket


def test_exact_sources():
    import gateway.session_authority
    import gateway.session_controls
    import tui_gateway.contracts.canonical_sessions
    native = Path(__file__).parent
    manifest = json.loads((native / 'hermes-0.23.6-exact-reconnect.preimages.json').read_bytes())
    for module in (exact, gateway.session_authority, gateway.session_controls, tui_gateway.contracts.canonical_sessions):
        key = module.__name__.replace('.', '/') + '.py'
        assert sha256(Path(module.__file__).read_bytes()).hexdigest() == manifest[key]['candidate_sha256']
    assert Path(exact.__file__).read_bytes() == (native / 'session_exact_reconnect.py').read_bytes()


def _cursor(t):
    epoch, seq = t.live.event_stream.watermark()
    return dict(session_id=t.sid, replay_epoch=epoch, last_sequence=seq)


def _params(t, cursor):
    return dict(**cursor, authority_epoch=t.authority.epoch, instance_id=t.authority.instance_id)


def _refused(response):
    assert response['error'] == dict(code=4001, message='exact_reconnect_refused',
                                     data=dict(reason='exact_reconnect_refused', attached=False))


@pytest.mark.asyncio
async def test_disabled_then_ticketed_rejoin_with_a_tail_and_one_original_completion(tmp_path, monkeypatch):
    async with _held(tmp_path, monkeypatch) as t:
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            cursor = _cursor(t)
            params = _params(t, cursor)
            assert exact.CAPABILITY not in (await rpc('runtime.describe'))['result']['capabilities']
            assert 'error' in await rpc(exact.PROBE, **params)
            assert 'result' in await rpc('session.events.since', **cursor)
            _refused(await rpc(exact.METHOD, **params))
            assert not t.live.subscribers
            assert exact.install(t.authority)
            assert exact.CAPABILITY in (await rpc('runtime.describe'))['result']['capabilities']
            t.authority.publish_execution(t.sid, t.generation, 'message.delta', {'text': 'prefix'})
            assert 'result' in await rpc('session.events.since', **cursor)
            _refused(await rpc(exact.METHOD, **params))  # even after opt-in this ordinary read is no proof
            replay = (await rpc(exact.PROBE, **params))['result']
            assert replay['last_sequence'] == cursor['last_sequence'] + 1
            t.authority.publish_execution(t.sid, t.generation, 'message.delta', {'text': 'tail'})
            joined = (await rpc(exact.METHOD, **params))['result']
            assert joined['session_id'] == joined['stored_session_id'] == t.sid
            assert joined['last_sequence'] == replay['last_sequence'] + 1
            assert joined['replay_epoch'] == cursor['replay_epoch']
            assert joined['messages_omitted'] is True and not joined['messages']
            assert list(t.live.subscribers) == [joined['subscription_id']]
            events = (await rpc('session.events.since', **cursor))['result']['events']
            assert [e['payload']['text'] for e in events] == ['prefix', 'tail']
            _refused(await rpc(exact.METHOD, **params))
            assert list(t.live.subscribers) == [joined['subscription_id']]
            await t.finish()


def _forbid_side_effects(mp):
    def unexpected(*args, **kwargs):
        pytest.fail('A reconnect entered a fresh-opening path')

    for location in (
        'gateway.session_local_migration.resolve_local_target', 'gateway.session_local_migration.adopt_legacy_session',
        'gateway.session_local_adoption.adopt_before_restore', 'gateway.session_policy_refresh.refresh_resumed_policy',
        'gateway.session_open.open_local', 'gateway.session_policy.refresh_profile_hooks',
        'gateway.session_controls.AuthorityConnection._spawn_notice',
        'gateway.session_deferred_pick.reask_on_attach', 'agent.subagents.background.allow_for_session',
    ):
        mp.setattr(location, unexpected)


@pytest.mark.asyncio
async def test_only_immediately_preceding_successful_same_socket_replay_can_arm_join(tmp_path, monkeypatch):
    async with _held(tmp_path, monkeypatch) as t:
        assert exact.install(t.authority)
        async with _socket(t.app, _ticket(t.authority)) as first, _socket(t.app, _ticket(t.authority)) as second:
            cursor = _cursor(t)
            params = _params(t, cursor)
            assert 'result' in await first(exact.PROBE, **params)
            _refused(await second(exact.METHOD, **params))
            assert 'result' in await first('runtime.describe')  # an interleaved read consumes the proof
            _refused(await first(exact.METHOD, **params))
            for changes in (dict(replay_epoch='other'), dict(last_sequence=cursor['last_sequence'] + 1)):
                assert 'result' in await first(exact.PROBE, **params)
                bad = await first(exact.PROBE, **{**params, **changes})
                assert bad['result']['snapshot_required'] is True
                _refused(await first(exact.METHOD, **params))
            for changes in (
                dict(instance_id='elsewhere'), dict(authority_epoch=t.authority.epoch + 1),
                dict(last_sequence=cursor['last_sequence'] + 1), dict(replay_epoch='foreign'),
                dict(authority_epoch=True), dict(last_sequence=False), dict(replay_epoch=['bad']),
                dict(session_id='local-' + 'a' * 16), dict(session_id='not_here'),
                dict(session_id=''), dict(instance_id=''), dict(session_id=[]),
            ):
                assert 'result' in await first(exact.PROBE, **params)
                with monkeypatch.context() as mp:
                    _forbid_side_effects(mp)
                    _refused(await first(exact.METHOD, **{**params, **changes}))
                _refused(await first(exact.METHOD, **params))
            for forbidden in ('latest', 'title', 'profile', 'api_key', 'editor', 'omit_messages'):
                assert 'result' in await first(exact.PROBE, **params)
                response = await first(exact.METHOD, **params, **{forbidden: 'forbidden'})
                assert response['error']['message'] == 'invalid_params'
                assert 'attached' not in response['error']['data']
                _refused(await first(exact.METHOD, **params))
            assert not t.live.subscribers and 'not_here' not in t.authority.sessions
            await t.finish()


@pytest.mark.asyncio
@pytest.mark.parametrize('change', [
    'early_remap', 'late_remap', 'retired', 'replaced', 'route', 'replaced_stream', 'gap', 'authority',
    'transport', 'permission', 'foreign', 'removed', 'profile', 'disabled',
])
async def test_changes_before_or_during_attach_never_open_or_register_a_viewer(tmp_path, monkeypatch, change):
    from dataclasses import replace
    from gateway import session_onboarding
    from gateway.session_events import SessionEvents
    async with _held(tmp_path, monkeypatch) as t:
        owner, live = t.authority, t.live
        assert exact.install(owner)
        async with _socket(t.app, _ticket(owner)) as rpc:
            cursor = _cursor(t)
            params = _params(t, cursor)
            assert 'result' in await rpc(exact.PROBE, **params)
            old_revision = live.viewer_revision
            checked = []
            with monkeypatch.context() as mp:
                _forbid_side_effects(mp)
                original = session_onboarding.keep_from_discard
                prior = exact.validate
                links = []

                def validated(link, *args):
                    links.append(link)
                    return prior(link, *args)

                def remap():
                    lineage = owner.persistence.lineage
                    mp.setattr(type(lineage), 'tip', lambda self, sid: 'different-private-chat')

                async def middle(authority, sid):
                    await original(authority, sid)
                    checked.append(sid)
                    link, = links
                    if change == 'late_remap':
                        remap()
                    elif change == 'retired':
                        mp.setattr(authority, 'retiring', True)
                    elif change == 'replaced':
                        mp.setitem(authority.sessions, sid, replace(live))
                    elif change == 'route':
                        mp.setattr(live, 'route', 'different-route')
                    elif change == 'replaced_stream':
                        mp.setattr(live, 'event_stream', SessionEvents())
                    elif change == 'gap':
                        mp.setattr(live.event_stream, 'epoch', 'new-replay-epoch')
                    elif change == 'authority':
                        mp.setattr(authority, 'epoch', authority.epoch + 1)
                    elif change == 'transport':
                        mp.setitem(authority.events, link.actor.transport_id, object())
                    elif change == 'permission':
                        mp.setattr(link, 'actor', replace(link.actor, capabilities=frozenset({'session:read'})))
                    elif change == 'foreign':
                        mp.setattr(link, 'actor', replace(link.actor, subject='foreign'))
                    elif change == 'removed':
                        mp.delitem(authority.sessions, sid)
                    elif change == 'profile':
                        mp.setattr(link, 'actor', replace(link.actor, profile_id='different-profile'))
                    elif change == 'disabled':
                        mp.delattr(authority, '_exact_reconnect')
                    else:
                        pytest.fail('Unexpected attach after remap')

                mp.setattr(exact, 'validate', validated)
                mp.setattr(session_onboarding, 'keep_from_discard', middle)
                if change == 'early_remap':
                    remap()
                _refused(await rpc(exact.METHOD, **params))
                assert checked == ([] if change == 'early_remap' else [t.sid])
                assert not links[0].subscriptions and not live.subscribers
                assert not live.event_stream.fanout.contains(links[0].transport)
                assert live.viewer_revision == old_revision
            _refused(await rpc(exact.METHOD, **params))
            await t.finish()


@pytest.mark.asyncio
@pytest.mark.parametrize('failure', ['gateway.session_controls._resume_transcript',
                                      'gateway.session_viewer_close.cancel_persisted_close'])
async def test_post_join_failure_does_not_claim_to_have_refused_the_attachment(tmp_path, monkeypatch, failure):
    from persistence.core.errors import AuthorityRefusal

    def fail(*args, **kwargs):
        raise AuthorityRefusal('exact_reconnect_refused')

    async with _held(tmp_path, monkeypatch) as t:
        assert exact.install(t.authority)
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            cursor = _cursor(t)
            assert 'result' in await rpc(exact.PROBE, **_params(t, cursor))
            with monkeypatch.context() as mp:
                _forbid_side_effects(mp)
                mp.setattr(failure, fail)
                reply = await rpc(exact.METHOD, **_params(t, cursor))
                assert reply['error']['data'] == {'reason': 'exact_reconnect_refused'}
            assert len(t.live.subscribers) == 1
            with monkeypatch.context() as mp:
                _forbid_side_effects(mp)
                mp.delitem(t.authority.sessions, t.sid)
                assert 'error' in await rpc('session.events.since', **cursor)
                assert t.sid not in t.authority.sessions
            await t.finish()


@pytest.mark.asyncio
async def test_explicit_open_still_uses_native_open_callback(tmp_path, monkeypatch):
    calls = []

    class Opening:
        def fire(self, policy, route):
            calls.append(('open', route))

        def release(self):
            calls.append(('released', None))

    async with _held(tmp_path, monkeypatch) as t:
        assert exact.install(t.authority)
        monkeypatch.setattr('gateway.session_open.open_local', lambda owner, ref: Opening())
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            snap = (await rpc('session.resume', session_id=t.sid, omit_messages=True))['result']
            assert snap['session_id'] == t.sid
            assert calls == [('open', t.live.route), ('released', None)]
            await t.finish()


@pytest.mark.asyncio
async def test_eviction_has_no_restore_on_probe_join_or_post_join_replay(tmp_path, monkeypatch):
    async with _held(tmp_path, monkeypatch) as t:
        owner = t.authority
        assert exact.install(owner)
        async with _socket(t.app, _ticket(owner)) as rpc:
            cursor = _cursor(t)
            params = _params(t, cursor)

            def forbidden(*args, **kwargs):
                pytest.fail('An evicted route reached authorize or a restore path')

            with monkeypatch.context() as mp:
                _forbid_side_effects(mp)
                mp.setattr(owner, 'authorize', forbidden)
                mp.delitem(owner.sessions, t.sid)
                refused = (await rpc(exact.PROBE, **params))['error']
                assert 'attached' not in refused['data']
                assert t.sid not in owner.sessions

            with monkeypatch.context() as mp:
                _forbid_side_effects(mp)
                assert 'result' in await rpc(exact.PROBE, **params)
                with monkeypatch.context() as inner:
                    inner.setattr(owner, 'authorize', forbidden)
                    inner.delitem(owner.sessions, t.sid)
                    _refused(await rpc(exact.METHOD, **params))
                    assert t.sid not in owner.sessions
                assert 'result' in await rpc(exact.PROBE, **params)
                assert 'result' in await rpc(exact.METHOD, **params)
                assert 'result' in await rpc('session.events.since', **cursor)
                mp.setattr(owner, 'authorize', forbidden)
                mp.delitem(owner.sessions, t.sid)
                response = await rpc('session.events.since', **cursor)
                assert response['error']['data'] == {'reason': 'permission_denied'}
                assert t.sid not in owner.sessions
            await t.finish()


@pytest.mark.asyncio
async def test_physical_target_drift_and_post_attach_scope_changes(tmp_path, monkeypatch):
    async with _held(tmp_path, monkeypatch) as t:
        assert exact.install(t.authority)
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            cursor = _cursor(t)
            params = _params(t, cursor)
            with monkeypatch.context() as mp:
                _forbid_side_effects(mp)
                assert 'result' in await rpc(exact.PROBE, **params)
                with monkeypatch.context() as drift:
                    drift.setattr(exact, '_target', lambda *args: 'a-new-target-for-the-same-owner')
                    _refused(await rpc(exact.METHOD, **params))
                assert not t.live.subscribers
                assert 'result' in await rpc(exact.PROBE, **params)
                assert 'result' in await rpc(exact.METHOD, **params)
                for change in (dict(session_id='foreign'), dict(profile='other')):
                    assert 'error' in await rpc('session.events.since', **{**cursor, **change})
                mp.setattr(exact, '_target', lambda *args: 'a-new-target-for-the-same-owner')
                reply = await rpc('session.events.since', **cursor)
                assert reply['error']['data'] == {'reason': 'permission_denied'}
            await t.finish()


@pytest.mark.asyncio
async def test_detached_exact_socket_cannot_adopt_a_replacement(tmp_path, monkeypatch):
    async with _held(tmp_path, monkeypatch) as t:
        assert exact.install(t.authority)
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            cursor = _cursor(t)
            params = _params(t, cursor)
            assert 'result' in await rpc(exact.PROBE, **params)
            joined = (await rpc(exact.METHOD, **params))['result']
            detach = await rpc('session.detach', session_id=t.sid, subscription_id=joined['subscription_id'])
            assert detach['result']['detached']
            with monkeypatch.context() as mp:
                _forbid_side_effects(mp)
                mp.delitem(t.authority.sessions, t.sid)
                assert 'error' in await rpc('session.events.since', **cursor)
                assert 'error' in await rpc(exact.PROBE, **params)
                assert t.sid not in t.authority.sessions
            await t.finish()


@pytest.mark.asyncio
async def test_awaiting_confirmation_is_neither_applied_nor_rescheduled_by_rejoin(tmp_path, monkeypatch):
    import asyncio
    from gateway.session_deferred_pick import defer_pick

    async with _held(tmp_path, monkeypatch) as t:
        owner, live = t.authority, t.live
        runtime = owner.persistence.runtime
        request = dict(operation='model', payload={'model': 'fixture-proposed'},
                       request_id='guarded-model-fixture', expected_revision=owner._handle(t.ref).revision,
                       expected_generation=t.generation)
        stored = await asyncio.to_thread(defer_pick, owner, t.actor, t.ref, request)
        assert stored['status'] == 'deferred'
        before = runtime.deferred_pick(t.sid)
        await asyncio.to_thread(runtime.mark_deferred_pick_asked, t.sid, stored=before.stored, confirm='fixture-only')
        pending = runtime.deferred_pick(t.sid)
        assert pending.pick['awaiting_confirm'] == 'fixture-only'
        await t.finish()
        assert not live.reask_pick and (live.task is None or live.task.done())
        assert exact.install(owner)
        calls = []
        monkeypatch.setattr(owner, '_schedule', lambda ref: calls.append(('schedule', ref)))
        monkeypatch.setattr('agent.subagents.background.allow_for_session', lambda key: calls.append(('allow', key)))
        async with _socket(t.app, _ticket(owner)) as rpc:
            cursor = _cursor(t)
            params = _params(t, cursor)
            assert 'result' in await rpc(exact.PROBE, **params)
            assert 'result' in await rpc(exact.METHOD, **params)
            assert 'result' in await rpc('session.events.since', **cursor)
            assert runtime.deferred_pick(t.sid) == pending
            assert not live.reask_pick and not calls
            assert (live.task is None or live.task.done()) and not live.rescan
        # With the same actual stored pick, ordinary explicit opening still asks again.
        async with _socket(t.app, _ticket(owner)) as explicit:
            assert 'result' in await explicit('session.resume', session_id=t.sid, omit_messages=True)
            assert live.reask_pick and calls == [('allow', (owner.profile_id, t.sid)), ('schedule', t.ref)]
            assert runtime.deferred_pick(t.sid) == pending


@pytest.mark.asyncio
@pytest.mark.parametrize('case', ['boundary', 'probe_over', 'late_over', 'large_frame', 'large_batch', 'large_tail'])
async def test_phone_budget_is_for_the_whole_suffix_across_generations(tmp_path, monkeypatch, case):
    from gateway import session_onboarding
    async with _held(tmp_path, monkeypatch) as t:
        assert exact.install(t.authority)
        async with _socket(t.app, _ticket(t.authority)) as rpc:
            cursor = _cursor(t)
            params = _params(t, cursor)

            def publish(i, text='ok'):
                stamp = {'authority_epoch': t.authority.epoch, 'execution_generation': t.generation + i // 128}
                t.live.event_stream.publish(t.sid, {'text': text}, event_type='message.delta', execution=stamp)

            if case == 'large_frame':
                publish(0, 'é' * 131072)
            elif case in ('large_batch', 'large_tail'):
                for i in range(9 if case == 'large_batch' else 8):
                    publish(i, 'x' * 238000)
            else:
                for i in range({'boundary': 255, 'probe_over': 257, 'late_over': 256}[case]):
                    publish(i)

            result = (await rpc(exact.PROBE, **params))['result']
            if case in ('probe_over', 'large_frame', 'large_batch'):
                assert result['snapshot_required'] and result['truncated']
                assert not result['events'] and result['count'] == 0 and not result['open_requests']
                _refused(await rpc(exact.METHOD, **params))
                assert not t.live.subscribers
            else:
                assert not result['snapshot_required']
                original = session_onboarding.keep_from_discard

                async def late(owner, sid):
                    await original(owner, sid)
                    publish(result['count'], 'x' * 238000 if case == 'large_tail' else 'tail')

                monkeypatch.setattr(session_onboarding, 'keep_from_discard', late)
                answer = await rpc(exact.METHOD, **params)
                if case == 'boundary':
                    assert answer['result']['last_sequence'] == cursor['last_sequence'] + 256
                    replay = (await rpc('session.events.since', **cursor))['result']
                    assert not replay['snapshot_required'] and replay['count'] == 256
                    assert {e['execution_generation'] for e in replay['events']} == {t.generation, t.generation + 1}
                    publish(256)
                    gap = (await rpc('session.events.since', **cursor))['result']
                    assert gap['snapshot_required'] and not gap['events']
                else:
                    _refused(answer)
                    assert not t.live.subscribers
            await t.finish()


@pytest.mark.asyncio
@pytest.mark.parametrize('state', ['authorized', 'pending', 'unauthorized'])
async def test_workspace_uses_only_the_live_authorized_policy(tmp_path, monkeypatch, state):
    from gateway.config import Platform
    async with _held(tmp_path, monkeypatch) as t:
        owner, live = t.authority, t.live
        adapter = owner.runner.adapters[Platform.LOCAL]
        saved = adapter.policies[live.source.chat_id].cwd
        assert saved
        assert exact.install(owner)
        async with _socket(t.app, _ticket(owner)) as rpc:
            params = _params(t, _cursor(t))
            assert 'result' in await rpc(exact.PROBE, **params)
            with monkeypatch.context() as mp:
                _forbid_side_effects(mp)
                mp.setattr('gateway.session_local_inventory.snapshot_info',
                           lambda *args: pytest.fail('No inventory resolution allowed'))
                if state == 'pending':
                    mp.setattr(live, 'pending_workspace', '/a-future-directory')
                elif state == 'unauthorized':
                    mp.setattr(adapter, 'authorize_source', lambda source: False)
                info = (await rpc(exact.METHOD, **params))['result']['info']
                if state == 'authorized':
                    assert info['cwd'] == saved
                else:
                    assert 'cwd' not in info
            await t.finish()
