"""Opt-in reply phase proof for a disposable Hermes 0.23.6 authority.

No listener or RPC registration. This side projection never changes V2, submits a prompt,
synthesizes audio, or acts as an event observer (which would change delivery semantics).
"""
from __future__ import annotations

import asyncio
from dataclasses import dataclass
from hashlib import sha256
import json
import re
from time import time_ns

from gateway.session_contract import SessionRef
from gateway.session_persistence import authority_persistence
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


def _last_delta(stream, ref, admission, epoch, generation):
    """Sample only the just-published managed text frame. No additional subscriber or text storage."""
    ring, sequence = stream.watermark()
    if sequence < 1:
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

    async def published_delta(self):
        """Call just after publish_execution accepts a managed delta, before reading the next frame."""
        return await self._observe('text_started')

    async def before_ordinary_save(self, reply, *, failed, interrupted, internal):
        """Trusted consumer boundary immediately before appending the verified ordinary assistant reply."""
        if (failed is not False or interrupted is not False or internal is not False
                or type(reply) is not str or not reply.strip()):
            return False
        return await self._observe('saving_reply')

    async def _observe(self, kind):
        try:
            with self.live.event_stream.lock:
                if (kind in self.attempted or 'saving_reply' in self.attempted or not _current(
                        self.proof.authority, self.ref, self.live, self.admission, self.epoch, self.generation)):
                    return False
                if kind == 'text_started' and not _last_delta(
                        self.live.event_stream, self.ref, self.admission, self.epoch, self.generation):
                    return False
                self.attempted.add(kind)
                recorded = time_ns() // 1_000_000
            # Release the stream lock before the bounded SQLite write. A miss cannot veto the reply.
            return await asyncio.to_thread(self._write, kind, recorded)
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
            if row is None or _binding(self.ref.profile_id, row) != self.binding:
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
        self.holder = authority_persistence(authority).admissions._store.holder()
        self.holder._execute_write(lambda conn: conn.execute(_SCHEMA))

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
