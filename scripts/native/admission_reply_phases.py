"""Opt-in reply phase proof for a disposable Hermes 0.23.6 authority.

Importing this module enables nothing. The optional patch contains a byte-identical copy.
Only trusted host startup may install the producer. Never join the stream fanout, change
delivery semantics, submit a prompt, or synthesize audio here.
"""
from __future__ import annotations

import asyncio
from dataclasses import dataclass
from hashlib import sha256
import json
import re
from time import time_ns

from gateway.session_contract import SessionRef
from gateway.owner_identity import host_owner_subject
from gateway.session_persistence import authority_persistence
from gateway.session_runtime_workers import tracked_write
from persistence.core.errors import AuthorityRefusal

CAPABILITY = 'admission-reply-phases-v1'
METHOD = 'prompt.activity.phases'
_ID = re.compile('[0-9a-f]{32}')
_SCHEMA = """
CREATE TABLE IF NOT EXISTS session_admission_reply_phases (
    admission_id TEXT NOT NULL,
    phase_sequence INTEGER NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('text_started', 'saving_reply')),
    subordinal INTEGER NOT NULL CHECK (subordinal BETWEEN 0 AND 64),
    recorded_at_ms INTEGER NOT NULL CHECK (recorded_at_ms > 0),
    binding TEXT NOT NULL,
    PRIMARY KEY (admission_id, phase_sequence, kind),
    FOREIGN KEY (admission_id, phase_sequence)
        REFERENCES session_admission_activity(admission_id, sequence) ON DELETE CASCADE
)"""

# A claim's recorded execution, visible principal and admission all come from the same snapshot.
_CONTEXT = """
FROM session_admissions a
JOIN session_admission_activity e
  ON e.admission_id=a.admission_id AND e.target_session_id=a.target_session_id
 AND e.kind='claimed' AND e.authority_epoch=a.owner_epoch AND e.execution_generation=a.generation
JOIN runtime_epoch r ON r.singleton=1 AND r.epoch=?
"""
_CLAIM = """
WHERE a.target_session_id=? AND a.principal_id=? AND a.admission_id=? AND a.intent='queue'
  AND a.generation>0 AND a.owner_epoch>0 AND a.owner_epoch<=r.epoch
  AND CASE WHEN json_valid(a.payload_json)
           THEN json_type(a.payload_json)='object'
            AND json_extract(a.payload_json, '$.display_v1.kind') IS NOT 'hidden'
           ELSE 0 END
"""


@dataclass(frozen=True)
class ReplyPhase:
    event_id: str
    kind: str
    after_sequence: int
    recorded_at_ms: int


@dataclass(frozen=True)
class ReplyPhases:
    ref: SessionRef
    admission_id: str
    sequence: int
    authority_epoch: int
    execution_generation: int
    events: list[ReplyPhase]


def _binding(profile, row):
    fields = [profile, row['target_session_id'], row['principal_id'], row['admission_id'],
              row['seq'], row['owner_epoch'], row['generation']]
    return sha256(json.dumps(fields, separators=(',', ':')).encode()).hexdigest()


def _current(authority, ref, live, admission_id, epoch, generation):
    # Caller holds the native stream lock. Managed and plugin turns need no adopted local agent.
    stamp = live.event_stream.execution
    return (not authority.retiring and ref.profile_id == authority.profile_id and authority.epoch == epoch
            and authority.sessions.get(ref.session_id) is live
            and authority.executing.get(ref.session_id) == generation
            and stamp.get('admission_id') == admission_id and stamp.get('authority_epoch') == epoch
            and stamp.get('execution_generation') == generation and admission_id not in live.settling)


def _last_delta(stream, ref, admission, epoch, generation, since):
    """Sample only the just-published managed text frame. No additional subscriber or text storage."""
    ring, sequence = stream.watermark()
    if sequence < 1 or since is not None and since != (ring, sequence - 1):
        return False
    tail = stream.since(ring, sequence - 1)
    if tail['snapshot_required'] or tail['truncated'] or len(tail['events']) != 1:
        return False
    event = tail['events'][0]
    payload = event.get('payload')
    return (event.get('type') == 'message.delta' and event.get('session_id') == ref.session_id
            and event.get('seq') == sequence and event.get('replay_epoch') == ring
            and event.get('admission_id') == admission and event.get('authority_epoch') == epoch
            and event.get('execution_generation') == generation
            and type(payload) is dict and set(payload) == {'text'}
            and type(payload['text']) is str and bool(payload['text'].strip()))


class ReplyPhaseTurn:
    """Construct once with a trusted native claim. Never expose these callbacks to a client or tool."""

    def __init__(self, proof, ref, row):
        self.proof = proof
        self.ref = ref
        self.live = proof.authority.sessions[ref.session_id]
        self.admission = row['admission_id']
        self.epoch = row['owner_epoch']
        self.generation = row['generation']
        self.sequence = row['seq']
        self.principal = row['principal_id']
        self.binding = _binding(ref.profile_id, row)
        self.attempted = set()
        if not (_ID.fullmatch(self.admission) and row['target_session_id'] == ref.session_id
                and row['intent'] == 'queue' and row['status'] == 'started'
                and all(type(n) is int and n > 0 for n in (self.epoch, self.generation, self.sequence))):
            raise ValueError('Expected an active queued admission')

    def before_delta(self, text):
        """Snapshot a watermark before the first nonblank worker delta. No text is retained."""
        try:
            if type(text) is str and text.strip() and _ready(self.proof.authority) is self.proof:
                return self.live.event_stream.watermark()
        except Exception:
            pass
        return None

    async def published_delta(self, *, since=None):
        """Call just after publishing the managed delta, before reading the next frame."""
        return await self._observe('text_started', since)

    async def before_ordinary_save(self, reply, *, failed, interrupted, internal):
        """Trusted consumer boundary immediately before appending the verified ordinary assistant reply."""
        if (failed is not False or interrupted is not False or internal is not False
                or type(reply) is not str or not reply.strip()):
            return False
        return await self._observe('saving_reply')

    async def _observe(self, kind, since=None):
        try:
            with self.live.event_stream.lock:
                if (not self.proof.active() or kind in self.attempted or 'saving_reply' in self.attempted or not _current(
                        self.proof.authority, self.ref, self.live, self.admission, self.epoch, self.generation)):
                    return False
                if kind == 'text_started' and not _last_delta(
                        self.live.event_stream, self.ref, self.admission, self.epoch, self.generation, since):
                    return False
                self.attempted.add(kind)
                recorded = time_ns() // 1_000_000
            # Release the stream lock before the bounded SQLite write. A miss cannot veto the reply.
            return await tracked_write(self.proof.authority, lambda: self._write(kind, recorded))
        except Exception:
            return False

    def _write(self, kind, recorded):
        def write(conn):
            row = conn.execute("""
                SELECT a.seq, a.target_session_id, a.principal_id, a.admission_id, a.owner_epoch, a.generation,
                       e.sequence AS phase,
                       COALESCE((SELECT max(t.subordinal) FROM session_admission_tool_activity t
                                  WHERE t.admission_id=e.admission_id AND t.phase_sequence=e.sequence), 0) AS anchor
                """ + _CONTEXT + _CLAIM + """
                AND a.status='started' AND a.owner_epoch=r.epoch AND a.generation=? AND a.seq=?
                AND NOT EXISTS (SELECT 1 FROM session_admission_reply_phases p
                    WHERE p.admission_id=e.admission_id AND p.phase_sequence=e.sequence AND p.kind='saving_reply')
                """, (self.epoch, self.ref.session_id, self.principal, self.admission,
                      self.generation, self.sequence)).fetchone()
            if row is None or _binding(self.ref.profile_id, row) != self.binding or not self.proof.active():
                return False
            return conn.execute("""
                INSERT INTO session_admission_reply_phases
                    (admission_id, phase_sequence, kind, subordinal, recorded_at_ms, binding)
                VALUES (?,?,?,?,?,?) ON CONFLICT(admission_id, phase_sequence, kind) DO NOTHING
                """, (self.admission, row['phase'], kind, row['anchor'], recorded, self.binding)).rowcount == 1

        holder = self.proof.holder
        return holder._execute_write(write, patience_s=holder._ACTIVITY_WRITE_PATIENCE_S)


class IsolatedReplyPhases:
    """Test-only SQLite adapter. Construction provisions one additive table in the test profile."""

    def __init__(self, authority):
        self.authority = authority
        self.profile = authority.profile_id
        self.epoch = authority.epoch
        self.persistence = authority_persistence(authority)
        self.holder = self.persistence.admissions._store.holder()
        self.holder._execute_write(self._provision, patience_s=self.holder._ACTIVITY_WRITE_PATIENCE_S)

    def _provision(self, conn):
        if not conn.execute('PRAGMA foreign_keys').fetchone()[0]:
            raise ValueError('Reply phases require foreign keys')
        if not conn.execute('SELECT 1 FROM runtime_epoch WHERE singleton=1 AND epoch=?', (self.epoch,)).fetchone():
            raise ValueError('Stale authority')
        # Verify the dependent tables and SQLite JSON support before provisioning.
        conn.execute('SELECT a.seq, t.subordinal ' + _CONTEXT + """
            JOIN session_admission_tool_activity t
              ON t.admission_id=e.admission_id AND t.phase_sequence=e.sequence
            """ + _CLAIM + ' LIMIT 0', (self.epoch, '', '', '')).fetchall()
        conn.execute(_SCHEMA)
        schema = conn.execute("SELECT sql FROM sqlite_master WHERE type='table' "
                              "AND name='session_admission_reply_phases'").fetchone()
        if not schema or schema[0].split() != _SCHEMA.replace('IF NOT EXISTS ', '').split():
            raise ValueError('Incompatible reply phase schema')

    def active(self):
        return (not self.authority.retiring and self.authority.epoch == self.epoch
                and self.authority.profile_id == self.profile and self.authority.persistence is self.persistence)

    def _snapshot(self, ref, principal, admission):
        with self.holder._read_ctx() as conn:
            rows = conn.execute("""
                SELECT a.seq, a.target_session_id, a.principal_id, a.admission_id, a.owner_epoch, a.generation,
                       a.status, e.sequence AS phase, p.kind, p.subordinal, p.recorded_at_ms, p.binding
                """ + _CONTEXT + """
                JOIN session_admission_reply_phases p
                  ON p.admission_id=e.admission_id AND p.phase_sequence=e.sequence
                """ + _CLAIM + """
                AND (a.status='started' AND a.owner_epoch=r.epoch OR
                     a.status='terminal' AND EXISTS (
                        SELECT 1 FROM session_admission_activity z WHERE z.admission_id=a.admission_id
                           AND z.target_session_id=a.target_session_id AND z.kind='terminal'
                           AND z.authority_epoch=a.owner_epoch AND z.execution_generation=a.generation))
                AND (p.subordinal=0 OR EXISTS (
                    SELECT 1 FROM session_admission_tool_activity t WHERE t.admission_id=p.admission_id
                       AND t.phase_sequence=p.phase_sequence AND t.subordinal=p.subordinal))
                ORDER BY CASE p.kind WHEN 'text_started' THEN 1 ELSE 2 END LIMIT 3
                """, (self.authority.epoch, ref.session_id, principal, admission)).fetchall()
        if not rows or len(rows) > 2:
            return None
        row = rows[0]
        phase = row['phase']
        events = []
        for event in rows:
            kind = event['kind']
            anchor = 128 * phase + event['subordinal']
            if (event['phase'] != phase or event['binding'] != _binding(ref.profile_id, row)
                    or kind not in {'text_started', 'saving_reply'}
                    or events and (events[0].after_sequence > anchor or events[0].kind == kind)):
                return None
            events.append(ReplyPhase(f'{admission}:{phase}:{kind}', kind, anchor, event['recorded_at_ms']))
        return row['status'], ReplyPhases(ref, admission, row['seq'], row['owner_epoch'], row['generation'], events)

    async def read(self, connection, ref, params):
        if (type(params) is not dict or set(params) != {'session_id', 'admission_id'}
                or params['session_id'] != ref.session_id or type(params['admission_id']) is not str
                or not _ID.fullmatch(params['admission_id'])):
            raise AuthorityRefusal('invalid_params')
        authority = self.authority
        live = authority.sessions.get(ref.session_id)
        admission = params['admission_id']

        def authorize(actor):
            if (live is None or connection.authority is not authority or connection.actor is not actor
                    or connection.transport is None
                    or authority.events.get(actor.transport_id) is not connection.transport
                    or authority.sessions.get(ref.session_id) is not live or authority.retiring):
                raise AuthorityRefusal('not_found')
            if not self.active():
                raise AuthorityRefusal('not_found')
            authority.authorize(actor, ref, 'session:read')
            authority.authorize(actor, ref, 'session:submit')

        async def attached(actor, selected):
            authorize(actor)
            snapshot = await asyncio.to_thread(self._snapshot, selected, actor.subject, admission)
            authorize(actor)
            if snapshot is None:
                return None
            status, phases = snapshot
            with live.event_stream.lock:
                if (admission in live.settling or status == 'started' and not _current(
                        authority, selected, live, admission, phases.authority_epoch, phases.execution_generation)):
                    return None
                return phases

        return await connection._attached_activity(ref, 'phases', attached)


class _ManagedProducer(IsolatedReplyPhases):
    def active(self):
        return super().active() and getattr(self.authority, '_reply_phases', None) is self


async def install_managed(authority):
    """Explicit trusted bootstrap in the isolated profile, never an RPC, attach, or read side effect."""
    if _ready(authority) is not None:
        return True
    if authority.retiring:
        return False
    try:
        producer = await tracked_write(authority, lambda: _ManagedProducer(authority))
    except Exception:
        return False
    if (authority.retiring or authority.epoch != producer.epoch or authority.profile_id != producer.profile
            or authority.persistence is not producer.persistence):
        return False
    if _ready(authority) is None:
        authority._reply_phases = producer
    return True


def _ready(authority):
    producer = getattr(authority, '_reply_phases', None)
    if type(producer) is _ManagedProducer and producer.authority is authority and producer.active():
        return producer
    return None


def managed_turn(authority, ref, row):
    """One opt-in observation per owner claim. Invalid or absent evidence cannot abort the worker."""
    try:
        producer = _ready(authority)
        if producer and row['principal_id'] == host_owner_subject():
            return ReplyPhaseTurn(producer, ref, row)
    except Exception:
        pass
    return None


def capabilities(connection):
    try:
        return _capabilities(connection)
    except Exception:
        # The optional producer can never take down runtime.describe.
        return []


def _capabilities(connection):
    actor = connection.actor
    authority = connection.authority
    if (_ready(authority) is not None and actor.profile_id == authority.profile_id
            and {'session:read', 'session:submit'} <= actor.capabilities
            and connection.transport is not None and authority.events.get(actor.transport_id) is connection.transport
            and actor.subject == host_owner_subject()):
        return [CAPABILITY]
    return []


async def read_phases(connection, ref, params):
    if type(ref.session_id) is not str or not 0 < len(ref.session_id) <= 256:
        raise AuthorityRefusal('invalid_params')
    authority, actor = connection.authority, connection.actor
    proof = _ready(authority)
    live = authority.sessions.get(ref.session_id)
    subscription = connection.subscriptions.get(ref.session_id)

    def require_owner():
        if (proof is None or not proof.active() or not capabilities(connection)
                or authority is not connection.authority or actor is not connection.actor
                or live is None or live is not authority.sessions.get(ref.session_id)
                or subscription is None or connection.subscriptions.get(ref.session_id) is not subscription
                or live.subscribers.get(subscription) is not actor):
            raise AuthorityRefusal('not_found')

    require_owner()
    try:
        result = await proof.read(connection, ref, params)
    except AuthorityRefusal:
        raise
    except Exception:
        raise AuthorityRefusal('not_found') from None
    require_owner()
    return result
