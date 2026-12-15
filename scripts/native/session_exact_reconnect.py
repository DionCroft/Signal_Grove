"""Optional authenticated rejoin of the exact logical owner already read on this socket.

Trusted startup must install this per authority. No replay, descriptor or RPC enables it.
Never resolve an alias, adopt history, refresh launch policy, open a plugin or dispatch a turn.
"""
from dataclasses import dataclass
import json
import re
from weakref import ref as weak

from gateway.config import Platform
from gateway.owner_identity import host_owner_subject
from persistence.core.errors import AuthorityRefusal

CAPABILITY = 'session-reconnect-exact-v1'
PROBE = 'session.reconnect_probe'
METHOD = 'session.reconnect_exact'


class ExactReconnectRefused(AuthorityRefusal):
    # Raised exclusively by the guards before any subscription or join effect.
    def __init__(self):
        super().__init__('exact_reconnect_refused')


@dataclass(frozen=True, repr=False)
class _Installed:
    authority: object
    profile: str
    instance: str
    epoch: int
    store: object


def install(authority):
    """Trusted, in-memory setup. Never inherit consent across a replacement authority."""
    if authority.retiring or authority.retired or authority.persistence is None:
        return False
    authority._exact_reconnect = _Installed(authority, authority.profile_id, authority.instance_id,
                                             authority.epoch, authority.persistence)
    return True


def capabilities(connection):
    try:
        owner, actor = connection.authority, connection.actor
        state = getattr(owner, '_exact_reconnect', None)
        if (type(state) is _Installed and owner is state.authority and not owner.retiring and not owner.retired
                and owner.persistence is state.store and owner.epoch == state.epoch
                and owner.profile_id == state.profile == actor.profile_id and owner.instance_id == state.instance
                and {'session:read', 'session:submit'} <= actor.capabilities and actor.subject == host_owner_subject()
                and connection.transport is not None and owner.events.get(actor.transport_id) is connection.transport):
            return [CAPABILITY]
    except Exception:
        pass  # No optional feature on uncertain scope.
    return []


def _target(owner, ref, live):
    """Read the binding without calling any resolver that can adopt or publish a different route."""
    sid = ref.session_id
    store = owner.persistence
    row = store.sessions.get(sid)
    if live.source is None or owner.logical_owner(sid) != sid or row is None or row.session_key != live.route:
        raise ExactReconnectRefused()
    target = store.lineage.tip(sid)
    if live.source.platform == Platform.LOCAL:
        from gateway.session_local_recovery import owned_receipt
        from gateway.session_local_adoption import _binding
        receipt, source, route, entry = owned_receipt(owner, sid)
        if (route != live.route or source.chat_id != live.source.chat_id or source.user_id != live.source.user_id
                or entry.session_id != target):
            raise ExactReconnectRefused()
        store.bindings.validate_lineage(_binding(receipt))
    else:
        from gateway.session_route_recovery import messaging_owner_ref
        from persistence.authority.vocabulary import LEGACY_LOCAL_SOURCES
        if row.source in LEGACY_LOCAL_SOURCES | {Platform.LOCAL.value} or messaging_owner_ref(owner, ref) != ref:
            raise ExactReconnectRefused()
    return target


@dataclass(frozen=True, repr=False)
class _Replay:
    state: _Installed
    link: object
    actor: object
    transport: object
    session: object
    stream: object
    route: str
    target: str
    ref: object
    epoch: str
    start: int
    tail: int

    def require_live(self, owner, actor, ref, *, joined=False):
        link, live = self.link, self.session()
        if (not capabilities(link) or self.state is not getattr(owner, '_exact_reconnect', None)
                or owner is not link.authority or actor is not link.actor or actor is not self.actor
                or link.transport is not self.transport or link.handed_back or (link.subscriptions and not joined)
                or ref != self.ref or ref.profile_id != self.state.profile
                or live is None or owner.sessions.get(ref.session_id) is not live
                or live.event_stream is not self.stream() or live.route != self.route):
            raise ExactReconnectRefused()
        return live

    def checked_target(self, owner, actor, ref):
        # Called under the same stream lock as fanout registration. No yield between proof and join.
        live = self.require_live(owner, actor, ref)
        try:
            target = _target(owner, ref, live)
            replay = bounded(owner, ref, live.event_stream, self.epoch, self.start)
        except Exception:
            raise ExactReconnectRefused() from None
        if (target != self.target or replay['snapshot_required'] or replay['truncated']
                or replay['replay_epoch'] != self.epoch
                or replay['last_sequence'] < self.tail):
            raise ExactReconnectRefused()
        return target


def _check_params(ref, params):
    if (set(params) != {'session_id', 'instance_id', 'authority_epoch', 'replay_epoch', 'last_sequence'}
            or any(type(params[k]) is not str or not params[k].strip() or len(params[k]) > 512
                   for k in ('session_id', 'instance_id', 'replay_epoch'))
            or type(params['authority_epoch']) is not int or params['authority_epoch'] < 1
            or type(params['last_sequence']) is not int or params['last_sequence'] < 0
            or re.fullmatch(r'local-[0-9a-f]{16}', ref.session_id)):
        raise ExactReconnectRefused()


def probe(link, ref, params):
    _check_params(ref, params)
    owner = link.authority
    live = owner.sessions.get(ref.session_id)
    if (not capabilities(link) or live is None or link.subscriptions or link.handed_back
            or getattr(link, '_exact_attachment', None) is not None
            or ref.profile_id != owner.profile_id or params['instance_id'] != owner.instance_id
            or params['authority_epoch'] != owner.epoch):
        raise ExactReconnectRefused()
    # A missing or evicted session must not reach authorize(), which can restore or adopt it.
    with live.event_stream.lock:
        try:
            owner.authorize(link.actor, ref, 'session:read')
            target = _target(owner, ref, live)
        except Exception:
            raise ExactReconnectRefused() from None
        stream = live.event_stream
        epoch, start = params['replay_epoch'], params['last_sequence']
        replay = bounded(owner, ref, stream, epoch, start)
        if not replay['snapshot_required'] and not replay['truncated'] and replay['replay_epoch'] == epoch:
            link._exact_replay = _Replay(owner._exact_reconnect, link, link.actor, link.transport, weak(live),
                                         weak(stream), live.route, target, ref, epoch, start, replay['last_sequence'])
        return replay


def validate(link, proof, ref, params):
    _check_params(ref, params)
    if (type(proof) is not _Replay or proof.link is not link or proof.ref != ref
            or (params['instance_id'], params['authority_epoch']) != (proof.state.instance, proof.state.epoch)
            or (params['replay_epoch'], params['last_sequence']) != (proof.epoch, proof.start)):
        raise ExactReconnectRefused()
    owner = link.authority
    live = proof.require_live(owner, link.actor, ref)
    try:
        owner.authorize(link.actor, ref, 'session:read')
    except AuthorityRefusal:
        raise ExactReconnectRefused() from None
    with live.event_stream.lock:
        proof.checked_target(owner, link.actor, ref)
    return proof.epoch, proof.tail


def check_joined_replay(link, proof, ref, params):
    # No eligibility for a pre-join refusal once attach has succeeded. A lost binding is uncertain.
    try:
        if 'profile' in params:
            raise AuthorityRefusal('permission_denied')
        owner = link.authority
        live = proof.require_live(owner, link.actor, ref, joined=True)
        key = link.subscriptions.get(ref.session_id)
        if (not key or live.subscribers.get(key) is not link.actor or not live.event_stream.fanout.contains(link.transport)
                or _target(owner, ref, live) != proof.target):
            raise AuthorityRefusal('permission_denied')
    except Exception:
        raise AuthorityRefusal('permission_denied') from None


def _depth_ok(value, depth=1):
    if not isinstance(value, (dict, list)):
        return True
    return depth <= 32 and all(_depth_ok(child, depth + 1)
                               for child in (value.values() if isinstance(value, dict) else value))


def bounded(owner, ref, stream, epoch, start):
    """Budget the full suffix from the saved cursor, across all generations, including any late tail."""
    from gateway.session_server_requests import open_requests
    replay = stream.since(epoch, start)
    gap = {**replay, 'events': [], 'count': 0, 'truncated': True, 'snapshot_required': True, 'open_requests': []}
    events = replay['events']
    if (replay['snapshot_required'] or replay['truncated'] or replay['replay_epoch'] != epoch
            or len(events) > 256 or replay['last_sequence'] != start + len(events)):
        return gap
    try:
        remaining = 2 * 1024 * 1024
        for seq, frame in enumerate(events, start + 1):
            if (frame['session_id'] != ref.session_id or frame['replay_epoch'] != epoch
                    or type(frame['seq']) is not int or frame['seq'] != seq or type(frame['payload']) is not dict
                    or frame['type'] == 'session.replay_gap' or type(frame['type']) is not str
                    or not frame['type'].strip() or len(frame['type'].encode('utf-16-le')) > 512
                    or re.search(r'[\x00-\x1f\x7f-\x9f]', frame['type'])):
                return gap
            for name in ('authority_epoch', 'execution_generation'):
                number = frame.get(name)
                if number is not None and (type(number) is not int or not 0 <= number < 2**63
                                           or name == 'authority_epoch' and number != owner.epoch):
                    return gap
            size = len(json.dumps(frame, ensure_ascii=False, separators=(',', ':'), allow_nan=False).encode())
            if size > 256 * 1024 or size > remaining:
                return gap
            remaining -= size
        response = {**replay, 'open_requests': open_requests(stream, ref.session_id)}
        # Native Webapp transport includes spaces. Reserve the RPC envelope and a full Android Long ID.
        envelope = {'jsonrpc': '2.0', 'id': '9' * 20, 'result': response}
        if not _depth_ok(envelope) or len(json.dumps(envelope, ensure_ascii=False, allow_nan=False).encode()) > 2097152:
            return gap
        return response
    except (KeyError, TypeError, ValueError, RecursionError, OverflowError):
        return gap


def workspace(link, proof):
    """Read only an already-authorized LOCAL adapter policy. Never create adapters or resolve a path."""
    from gateway.session_local import LocalSessionAdapter
    try:
        owner, ref = link.authority, proof.ref
        live = proof.require_live(owner, link.actor, ref, joined=True)
        key = link.subscriptions.get(ref.session_id)
        if (not key or live.subscribers.get(key) is not link.actor or live.source.platform != Platform.LOCAL
                or live.pending_workspace is not None or _target(owner, ref, live) != proof.target):
            return {}
        runner = owner.runner
        registry = getattr(runner, 'session_authorities', None)
        name = registry.profile_name(owner) if registry is not None else None
        adapters = runner.adapters if name is None else runner._profile_adapters.get(name, {})
        adapter = adapters.get(Platform.LOCAL)
        if (isinstance(adapter, LocalSessionAdapter) and adapter.authority is owner
                and adapter.authorize_source(live.source)):
            cwd = adapter.policies[live.source.chat_id].cwd
            if type(cwd) is str and cwd.strip() and len(cwd.encode()) <= 8192 and not re.search(r'[\x00-\x1f\x7f-\x9f]', cwd):
                return {'cwd': cwd}
    except Exception:
        pass
    return {}
