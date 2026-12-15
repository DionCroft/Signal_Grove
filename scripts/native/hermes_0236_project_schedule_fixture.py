"""In-process, synthetic scheduled project trial. Run ONLY inside an isolated test home.

The native gateway, host decision flow, schedule and worker ledgers, review
signature and worker claim/launch state machine are real. The host file
readers, platform identity, repository observation and IPC are fixtures.
No transport, job executable, application or project outside tmp_path is used.
"""
import asyncio
from contextlib import closing, contextmanager, nullcontext
from dataclasses import replace
from datetime import datetime, timedelta, timezone
from hashlib import sha256
import json
import os
from pathlib import Path
import sqlite3
from threading import Event
from time import time
from types import SimpleNamespace

import pytest

from cron import jobs
from gateway import owner_identity
from gateway.config import GatewayConfig
from gateway.run import GatewayRunner
from gateway.session_authority import SessionAuthority, initialize_session_authority
from gateway.session_controls import AuthorityConnection
from gateway.session_cron import unbind_owner
from gateway.session_local import create_local_session
from gateway.signal_grove_workspaces import (
    cron_edit, cron_history, cron_project_holds as holds, cron_project_decisions as decisions,
    native_adapter as rpc, native_workspace_adapter as workspace, reviewed_worker as signed,
)
from gateway.signal_grove_workspaces.attached import AttachedWorkspaceReads, RegisteredAttachment
from gateway.signal_grove_workspaces.coordinator import ReadRefused, scope_for
from gateway.signal_grove_workspaces.cron_run_once_approval import RunOnceScope
from gateway.signal_grove_workspaces.policy_file import PolicyDocument
from persistence_assembly import close_stores_under, open_persistence, profile_scope
from server_extensions.worker_workspaces import reviewed_operator as broker, reviewed_dispatch as gates
from server_extensions.worker_workspaces.approval_envelope import verify
from server_extensions.worker_workspaces.reviewed_checkout import ReviewedCheckout
from server_extensions.worker_workspaces.workspace_provider import RegisteredProject, WorkspaceError, WorkspaceProvider


AUTHORITY = 'synthetic-owner-runtime'
PROJECT = 'workspace-project'
PROFILE = 'default'
TASK = 'Write a single synthetic receipt marker.'
JOB = 'once-fixture'
DEVICES = ('WORKER-A', 'WORKER-B')
SID = 'S-1-5-21-123-456-789-1000'


def _fixture_owner_io(monkeypatch, home, key):
    """Stand in only for protected Linux descriptors and Windows credential reads."""
    root = home / 'cron'
    policy = json.dumps({'schema':1, 'automatic':[], 'project_writes':[{'job_id':JOB, 'project_id':PROJECT}]}).encode()

    def directory(path):
        assert Path(path) == root
        return nullcontext(root)

    def identity(parent, name):
        assert parent == root and name in ('jobs.json', '.jobs.lock')
        path = root / name
        return path.stat().st_ino if path.is_file() else None

    def catalogue(parent, name, maximum):
        assert name == 'jobs.json'
        data = (root/name).read_bytes()
        assert len(data) <= maximum
        return data, identity(parent, name)

    def read_policy(parent, name):
        assert Path(parent) == root and name == holds.POLICY_NAME
        return PolicyDocument(policy, sha256(policy).hexdigest())

    def keyfile(parent, name, maximum):
        assert parent == root and name == 'test-key' and maximum == len(key) == 32
        return key, 'temporary'

    @contextmanager
    def ledger(parent):
        assert parent == root
        file = root / 'executions.db'
        if not file.is_file():
            yield None
            return
        with closing(sqlite3.connect(file.as_uri()+'?mode=ro', uri=True)) as db:
            db.row_factory = sqlite3.Row
            db.execute('PRAGMA query_only=ON')
            db.execute('PRAGMA trusted_schema=OFF')
            yield db

    monkeypatch.setattr(holds, 'read_owner_document', read_policy)
    for module in (cron_edit, cron_history, signed):
        monkeypatch.setattr(module, 'open_owner_directory', directory)
    monkeypatch.setattr(cron_edit, '_ledger_identity', identity)
    monkeypatch.setattr(cron_edit, 'read_owner_file', catalogue)
    monkeypatch.setattr(signed, 'read_owner_file', keyfile)
    monkeypatch.setattr(cron_history, 'sys', SimpleNamespace(platform='linux'))
    monkeypatch.setattr(cron_history, 'os', SimpleNamespace(fstat=lambda path:path.stat()))
    monkeypatch.setattr(cron_history, '_open_read_ledger', ledger)


class SyntheticOwner:
    def __init__(self, monkeypatch, home, root, device, scope, key, online):
        self.home, self.root, self.device = home, root, device
        self.queue_path = root / 'synthetic-queue.sqlite'
        self.key, self.online = key, online
        self.scope = scope
        self.instance = 'a8858069-2113-43cb-bc54-e19d71149932'
        self.provider = WorkspaceProvider(lambda *a: self.registration, scope_id=scope)
        self.provider.device, self.provider.instance = device, self.instance
        self.registration = RegisteredProject(PROJECT, device, str(root), 'a'*64, scope)
        self.checkout = ReviewedCheckout(self.registration, self.instance, str(root), (1,2), (3,4),
                                         'fixture/approved', 'b'*40)
        self.owner = broker.OwnerObservation(device, SID, 1234, 100, 1, True)
        policy = json.dumps({'schema':1,'authority':AUTHORITY,'device':device,'owner_sid':SID,
            'grants':[{'scope_id':scope, 'profile':PROFILE, 'project':PROJECT,
                       'model_profile':'synthetic', 'native_scope':'a'*64+':synthetic'}]}).encode()

        def credentials(path, *, owner_sid, maximum):
            assert owner_sid == SID and path in ('fixture-policy','fixture-key')
            data = key if path == 'fixture-key' else policy
            assert len(data) <= maximum
            return data

        def observe(provider, project, *, git_executable):
            assert provider is self.provider and project == PROJECT and git_executable == 'fake-git'
            if not self.online[self.device]:
                raise WorkspaceError('UNAVAILABLE')
            assert self.root.resolve(strict=True) == self.root
            return self.checkout

        def hold(provider, expected, *, git_executable):
            if observe(provider, PROJECT, git_executable=git_executable) != expected:
                raise WorkspaceError('CHANGED')
            return nullcontext(expected)

        monkeypatch.setattr(broker, 'read_protected_file', credentials)
        monkeypatch.setattr(broker, 'observe_checkout', observe)
        for module in (broker, gates):
            monkeypatch.setattr(module, 'hold_reviewed_checkout', hold)
        self.operator = self.reconnect()
        self.submitted, self.effects = [], []
        self.started, self.release = Event(), Event()
        self.selector, self.packet = None, None
        self.errors = []

    @contextmanager
    def queue(self):
        with closing(sqlite3.connect(self.queue_path)) as db, db:
            db.execute('CREATE TABLE IF NOT EXISTS requests('
                       'id TEXT PRIMARY KEY,payload TEXT,state TEXT,created REAL,lease REAL)')
            yield db

    @contextmanager
    def read(self):
        with closing(sqlite3.connect(self.queue_path.as_uri()+'?mode=ro', uri=True)) as db:
            yield db

    def reconnect(self):
        return broker.ReviewedWorkerOperator(policy_path='fixture-policy', key_path='fixture-key',
                 provider_for_scope=lambda scope:self.provider if scope == self.scope else None,
                 queue_db=self.queue, read_queue=self.read, git_executable='fake-git', owner_observer=lambda:self.owner)

    def route(self, raw):
        self.submitted.append(sha256(raw).hexdigest())
        self.packet = raw
        try:
            approved = verify(raw, self.key, now=time())
            assert (approved.project, approved.worker, approved.workspace, approved.task) == (
                PROJECT, self.device, str(self.root), TASK)
            expected = (self.scope, PROFILE, PROJECT, self.instance)
            receipt = self.operator.accept(raw, expected_route=expected, approval_sha256=self.submitted[0])
            assert receipt == {'id': approved.execution_id, 'state': 'ready'}
            self.started.set()
            assert self.release.wait(timeout=15)
            ident = receipt['id']
            gate = self.operator.lookup(ident)
            with self.queue() as db:
                payload, state = db.execute('SELECT payload, state FROM requests WHERE id=?',(ident,)).fetchone()
                request = json.loads(payload)
                assert state == 'ready' and request['binding'] == {
                    'id': PROJECT, 'device':self.device, 'root':str(self.root)}
                with gate.claim(request):
                    assert db.execute("UPDATE requests SET state='claimed' WHERE id=? AND state='ready'",
                                      (ident,)).rowcount == 1
            with gate.launch(request) as checkout:
                assert checkout == self.checkout and request['prompt'] == TASK
                with (self.root/'synthetic-result.txt').open('x', encoding='utf-8') as out:
                    out.write(ident)
                self.effects.append((self.device, str(self.root), ident))
            with self.queue() as db:
                assert db.execute("UPDATE requests SET state='completed' WHERE id=? AND state='claimed'",
                                  (ident,)).rowcount == 1
            with pytest.raises(WorkspaceError):
                with gate.launch(request):
                    raise AssertionError('second launch')
        except Exception as exc:
            self.errors.append(exc)
            self.started.set()
            raise
        raise TimeoutError('synthetic worker acknowledgment lost after commit')

    def recover(self, selector):
        self.selector = selector
        return self.reconnect().observe(selector.scope_id, selector.profile, selector.project,
            selector.execution_id, selector.worker_instance, approval_sha256=selector.approval_sha256)

@pytest.mark.asyncio
@pytest.mark.parametrize('device', DEVICES)
@pytest.mark.parametrize('variant', ['approve','deny','lost-receipt'])
async def test_real_schedule_to_signed_worker_and_exact_reconnect(tmp_path, monkeypatch, device, variant):
    """One due synthetic occurrence per isolated case. No scheduler or worker process is started."""
    decision = 'deny' if variant == 'deny' else 'approve'
    home = tmp_path/'fixture-home'
    home.mkdir()
    (home/'cron').mkdir()
    root = tmp_path/device
    root.mkdir()
    alias = home/'attachment'
    alias.mkdir()
    monkeypatch.setenv('HERMES_HOME', str(home))
    monkeypatch.setenv('HERMES_MACHINE_ID','fixture')
    monkeypatch.setattr(owner_identity, 'host_owner_subject', lambda:'fixture-user')
    monkeypatch.setattr(SessionAuthority, '_schedule', lambda self,ref:None)
    runner = GatewayRunner(GatewayConfig(sessions_dir=home/'sessions'))
    persistence = open_persistence(profile_scope(home=home))
    monkeypatch.setattr(GatewayRunner, 'persistence', persistence)
    authority = await initialize_session_authority(
        runner, profile_id=str(home), instance_id='fixture-owner', persistence=persistence)
    def connect(user='fixture-user'):
        return AuthorityConnection(authority, object(), {
            'provider':'local', 'user_id':user, 'profile_id':str(home), 'instance_id':authority.instance_id,
            'capabilities':['session:read','session:create','session:control','session:submit']}, operator=True)
    client = connect()
    others = []
    key = os.urandom(32)
    _fixture_owner_io(monkeypatch, home, key)
    scope = scope_for(AUTHORITY, client.actor.subject, str(home))
    online = {d: d == device for d in DEVICES}
    worker = SyntheticOwner(monkeypatch, home, root, device, scope, key, online)
    operator = None
    try:
        ref = create_local_session(authority, client.actor, dict(
            request_id='fixture-chat', source='cli', cwd=str(alias), model='fixture', toolsets=[]))
        snapshot = await authority.attach(client.actor, ref, history=False)
        client.subscriptions[ref.session_id] = snapshot.subscription_id
        current = persistence.sessions.get(ref.session_id)
        assert Path(current.cwd) == alias
        args = {'attached_session_id':ref.session_id,'expected_revision':current.runtime_revision,
                'expected_generation': current.runtime_generation}
        attachment = RegisteredAttachment(device, PROJECT, current.cwd, str(root), 'a'*64)
        def resolve(context, session_id):
            if session_id != ref.session_id or context != workspace.native_context(client):
                raise ReadRefused('DENIED')
            return attachment
        async def describe(verify_context, selected, *, grant_revision):
            assert verify_context() == workspace.native_context(client)
            assert selected == device and online[selected] and grant_revision == attachment.policy_revision
            return {'worker':selected, 'worker_instance':worker.instance}
        attached = AttachedWorkspaceReads(SimpleNamespace(describe=describe), resolve)
        monkeypatch.setattr(workspace, '_operator_service', lambda:SimpleNamespace(attachments=attached))
        methods = rpc.handlers(client)
        info = await methods[workspace.DESCRIBE_ATTACHED](None,args)
        assert info['state'] == 'ok', info
        assert info['payload'] == {'worker':device, 'worker_instance':worker.instance,
                                   'project_ids':[PROJECT], 'root':str(root)}
        stale = await methods[workspace.DESCRIBE_ATTACHED](None, {**args,'expected_generation':99})
        assert stale['state'] == 'error' and stale['code'] == 'CHANGED'
        now = datetime.now(timezone.utc) - timedelta(minutes=1)
        job = {'id':JOB,'name':'fixture','prompt':TASK,'schedule':{'kind':'once','run_at':now.isoformat()},
               'next_run_at':now.isoformat(), 'enabled':True, 'state':'scheduled',
               'repeat':{'times':1,'completed':0}, 'origin':{'platform':'local','chat_id':ref.session_id}}
        with cron_edit._profile_home(jobs, home):
            jobs.save_jobs([job])
            assert not jobs._ordinary_cron_allowed(JOB)
            assert jobs.claim_reviewed_run_once(JOB, execution_id='1'*32, authorize=lambda *_:True) is False

        def local_scope(actor, project, stored):
            expected = workspace._followed_workspace(client, ref.session_id, args['expected_revision'],
                                                      args['expected_generation'])
            binding = resolve(actor, stored['origin']['chat_id'])
            if (project != binding.project_id or expected.cwd != binding.coordinator_cwd
                    or stored['origin']['platform'] != 'local'):
                raise ReadRefused('CHANGED')
            return RunOnceScope(project,binding.worker_root,worker.checkout.branch,binding.device,worker.instance,
                                'write',binding.policy_revision,stored['prompt'],worker.checkout.commit)

        def refresh(actor, profile, request):
            review = worker.operator.prepare(scope_for(AUTHORITY, actor.subject, actor.profile_id),profile,request.project)
            return replace(request, checkout_revision=review.checkout_revision,
                           write_policy_revision=review.write_policy_revision, workspace=review.workspace,
                           branch=review.branch,commit=review.commit,
                           worker=review.worker,worker_instance=review.worker_instance)
        def observer(selector):
            if variant == 'lost-receipt':
                worker.selector = selector
                return None
            return worker.recover(selector)
        route = signed.ProjectWorkerRoute(home/'cron','test-key',worker.route,observer)
        dispatcher = signed.WorkerProjectDispatch(AUTHORITY, {device:route})
        operator = decisions.ProjectScheduleOperator(local_scope, dispatcher, refresh_scope=refresh)
        monkeypatch.setattr(rpc, '_project_schedule_operator', lambda:operator)
        profile = {'expected_profile':PROFILE}
        inbox = await methods[rpc.CRON_PROJECT_INBOX](None,profile)
        assert inbox['state'] == 'ok', inbox
        item, = inbox['payload']['entries']
        selection = {**profile, 'job_id':JOB, 'occurrence_id':item['occurrence_id']}
        review = await methods[rpc.CRON_PROJECT_PREPARE](None,selection)
        assert review['state'] == 'ok', review
        scope_fields = review['payload']['scope']
        assert scope_fields == {'project':PROJECT, 'workspace':str(root), 'worker':device, 'worker_instance':worker.instance,
                                'branch':worker.checkout.branch,'commit':worker.checkout.commit,'access':'write','task':TASK}
        params = {**selection,'decision':decision,'review_digest':review['payload']['review_digest']}
        other = connect('foreign')
        others.append(other)
        denied = await rpc.handlers(other)[rpc.CRON_PROJECT_DECIDE](None,params)
        assert denied['state'] == 'error' and denied['code'] == 'DENIED'
        other_profile = await methods[rpc.CRON_PROJECT_DECIDE](None,{**params,'expected_profile':'other'})
        assert other_profile['state'] == 'error' and not worker.effects
        if decision == 'approve':
            online[device] = False
            refusal = await methods[rpc.CRON_PROJECT_DECIDE](None,params)
            assert refusal['state'] == 'error' and not refusal['request_submitted']
            online[device] = True
            assert not worker.submitted and not worker.queue_path.exists()
            original = worker.checkout
            worker.checkout = replace(original, root=str(tmp_path/'foreign'))
            drift = await methods[rpc.CRON_PROJECT_DECIDE](None,params)
            assert drift['state'] == 'error' and drift['code'] == 'CHANGED'
            worker.checkout = original
            assert not worker.submitted and not worker.queue_path.exists()
        ack = await asyncio.wait_for(methods[rpc.CRON_PROJECT_DECIDE](None,params),timeout=12)
        assert ack['state'] == 'ok', ack
        accepted = ack['payload']
        assert accepted['state'] == ('claimed' if decision == 'approve' else 'denied')
        ident = decisions.occurrence_query(selection).execution_id()
        assert accepted['execution_id'] == ident
        if decision == 'approve':
            assert await asyncio.to_thread(worker.started.wait, 5), worker.errors
            assert not worker.effects and not worker.errors, worker.errors
        await client.close()
        worker.release.set()
        await asyncio.wait_for(asyncio.gather(*tuple(operator._tasks)), timeout=10)
        assert not worker.errors, worker.errors
        assert len(worker.effects) == (1 if decision == 'approve' else 0)
        # A fresh transport and a fresh operator have no captured review or response.
        operator = decisions.ProjectScheduleOperator(local_scope, dispatcher, refresh_scope=refresh)
        second = connect()
        others.append(second)
        again = rpc.handlers(second)
        result = await again[rpc.CRON_PROJECT_OBSERVE](None,selection)
        assert result['state'] == 'ok', result
        saved = result['payload']
        outcome = {'approve':'completed', 'deny':'cancelled', 'lost-receipt':'unknown'}[variant]
        assert (saved['execution_id'], saved['decision'], saved['outcome']) == (ident,decision,outcome)
        assert saved['execution']['status'] == outcome and saved['execution']['execution_id'] == ident
        assert saved['scheduled_instant'] == item['scheduled_instant']
        assert (await again[rpc.CRON_PROJECT_INBOX](None,profile))['payload']['entries'] == []
        assert (await rpc.handlers(other)[rpc.CRON_PROJECT_OBSERVE](None,selection))['code'] == 'DENIED'
        online.update({d:False for d in DEVICES})
        for returning in DEVICES:
            online[returning] = True
            retry = await again[rpc.CRON_PROJECT_DECIDE](None,params)
            assert retry['state'] == 'error' and retry['code'] == 'DUPLICATE'
            assert await again[rpc.CRON_PROJECT_OBSERVE](None,selection) == result
        with closing(sqlite3.connect((home/'cron'/'executions.db').as_uri()+'?mode=ro', uri=True)) as db:
            assert db.execute('SELECT id,job_id,status FROM executions').fetchall() == [(ident, JOB, outcome)]
            assert db.execute('SELECT execution_id,decision,outcome FROM signal_grove_project_decisions').fetchall() == [
                (ident,decision,outcome)]
        assert len(worker.submitted) == len(worker.effects) == (1 if decision == 'approve' else 0)
        if decision == 'approve':
            assert worker.effects == [(device,str(root),ident)]
            assert (root/'synthetic-result.txt').read_text(encoding='utf-8') == ident
            assert worker.recover(worker.selector) == {'id':ident,'state':'completed','approval_sha256':worker.submitted[0]}
            # The worker remembers its original completed row even if the host
            # could not verify the reply. A read never resolves uncertainty.
            assert await again[rpc.CRON_PROJECT_OBSERVE](None,selection) == result
            assert worker.reconnect().accept(worker.packet)['state'] == 'completed'
            with worker.read() as db:
                assert db.execute('SELECT id,state FROM requests').fetchall() == [(ident,'completed')]
            with pytest.raises(WorkspaceError):
                worker.recover(replace(worker.selector, approval_sha256='0'*64))
        else:
            assert not (root/'synthetic-result.txt').exists() and not worker.queue_path.exists()
    finally:
        worker.release.set()
        if operator:
            await asyncio.gather(*tuple(operator._tasks), return_exceptions=True)
        for connection in [client,*others]:
            await connection.close()
        unbind_owner(authority)
        close_stores_under(tmp_path)

@pytest.mark.parametrize('legacy', [False, True])
def test_followed_session_storage_backend_fails_closed(monkeypatch, legacy):
    """A missing record or a corrupt current store must never fall through to old data."""
    from gateway import session_policy
    actor = SimpleNamespace(subject='owner', profile_id='fixture', transport_id='transport',
                            capabilities={'session:operator','session:read'})
    transport = object()
    row = {'runtime_revision':2, 'runtime_generation':3, 'cwd':'synthetic-cwd', 'archived':False}
    legacy_reads = []
    def read_legacy(query, args):
        legacy_reads.append(args)
        assert args == ('chat',)
        return row
    authority = SimpleNamespace(db=SimpleNamespace(_read_one=read_legacy), profile_id=actor.profile_id,
        instance_id='server', runner=object(), events={actor.transport_id:transport}, sessions={
            'chat': SimpleNamespace(source=object(), subscribers={'sub':actor})})
    if not legacy:
        authority.persistence = SimpleNamespace(sessions=SimpleNamespace(get=lambda sid:SimpleNamespace(**row)))
    viewer = SimpleNamespace(authority=authority, actor=actor, transport=transport,
        _operator=True, _identity={'instance_id':'server'}, subscriptions={'chat':'sub'})
    monkeypatch.setattr(owner_identity,'host_owner_subject', lambda:'owner')
    monkeypatch.setattr(session_policy,'policy_for_source', lambda *_:SimpleNamespace(cwd='synthetic-cwd'))
    assert workspace._followed_workspace(viewer, 'chat', 2, 3).cwd == row['cwd']
    for key, change in [('runtime_revision',4),('runtime_generation',4),('archived',True),('cwd','wrong')]:
        original = row[key]
        row[key] = change
        with pytest.raises(ReadRefused):
            workspace._followed_workspace(viewer, 'chat', 2, 3)
        row[key] = original
    if legacy:
        assert len(legacy_reads) == 5
    else:
        authority.persistence.sessions.get = lambda _:None
        with pytest.raises(ReadRefused):
            workspace._followed_workspace(viewer, 'chat', 2, 3)
        authority.persistence = None
        with pytest.raises(ReadRefused):
            workspace._followed_workspace(viewer, 'chat', 2, 3)
        assert not legacy_reads
