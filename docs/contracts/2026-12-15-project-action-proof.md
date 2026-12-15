# Project action review proof • 15 December 2026

**Isolated prototype, 50 synthetic tests passed twice.** This proof runs from the repository on a test machine. It creates no RPC, install step, host policy, client grant or live job. Leave `project-approval-v1` unadvertised.

## Why the dispatcher must own this review

Hermes 0.23.6 ordinary approvals carry a command, description, choices and prompt identity. `PendingControls.register` and the managed worker’s `_prompt_frame` carry no authoritative target checkout. A project change can remain pending until the turn boundary. Joining an approval to the latest session folder could display the wrong project.

The proof uses an independent `HostAction` supplied by a trusted dispatcher. The host chooses a unique action ID and an immutable `RunOnceScope` from its own job, registry and policy. The grant holder must supply a fresh `OwnerView` under its lock before and after worker I/O. It must verify the authenticated host owner, active subscription, profile home, exact run, current permissions, active action registration and local policy revision. Withdrawals, edits and reassignments must replace that registration. Only this review can submit a packet in the proof. No generic approval waiter, manual fallback, session-wide approval or automatic retry is registered.

## Candidate Android contract

All objects are closed. Every request and result includes the same five fields.

| Field | Meaning |
| --- | --- |
| `profile` | Selected profile slug, 1–64 lowercase ASCII letters, digits, underscores or hyphens. Starts with a letter or digit. Excludes `all`. |
| `session_id` | Nonblank identifier up to 256 characters |
| `admission_id` | 32 lowercase hexadecimal digits |
| `authority_epoch`, `execution_generation` | Positive signed 64-bit integers for that original admission |

`project.approval.current` takes only those fields. Its result adds either `{"status":"none"}` or all of the following fields.

```json
{
  "status": "pending",
  "action_id": "22222222222222222222222222222222",
  "review_digest": "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee",
  "expires_in_seconds": 180,
  "choices": ["once", "deny"],
  "scope": {
    "project": "synthetic-project",
    "workspace": "D:\\Fixture",
    "branch": "fixture/review",
    "commit": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    "worker": "WORKER-A",
    "worker_instance": "08aae96d-eaf9-4c66-9743-211144f629ee",
    "access": "write",
    "task": "Record one synthetic test marker."
  }
}
```

The host and worker must match on all displayed fields. The review digest also binds the native profile, hidden policy and checkout revisions, run, action ID and random nonce. Only the current owner on that transport can consume that review within 1–180 seconds. After reconnect, fetch a fresh review if it remains pending. Keep task and workspace details on the unlocked owner screen.

`project.approval.decide` adds only `action_id`, `review_digest` and `choice` (`once` or `deny`). The two IDs are opaque lowercase hexadecimal strings of 32 and 64 characters respectively. Scope fields never come from the client.

`project.approval.receipt` adds only `action_id`. Reading a settled decision after reconnect requires the same authority, principal, profile home and exact original run. A later live epoch can read an earlier authenticated receipt. Only the current live epoch can review or decide.

Both methods echo the five fields and action ID, plus precisely these four fields.

| status | decision | execution | execution_id |
| --- | --- | --- | --- |
| unknown | null | unknown | null |
| confirmed | deny | not_started | null |
| confirmed | once | unknown, completed or failed | Opaque 32 lowercase hexadecimal digits |

Treat lost replies as uncertain. Read the exact receipt without repeating the decision. The coordinator commits one unique choice before any handoff. A crash in that interval can leave an allowed action with unknown execution. Only a terminal worker observation matching the exact execution ID and original signed packet digest proves an outcome. The controller ledger keeps binding hashes, the choice and receipt selectors, excluding the task, raw packet and signing key.

## Reproduce

Run from the repository root with Python and pytest. Use an isolated temporary directory.

```sh
python -B -m pytest -q -p no:cacheprovider scripts/native/hermes_0236_project_action_fixture.py
```

The tests use the validators in `ReviewedWorkerSsh` with every transport call replaced, real `ReviewedWrite` signing with a throwaway key, `ReviewedWorkerOperator`, SQLite queue and decision ledgers, and the actual `ReviewedWorkerAdmission.claim` and `.launch` gates. They cover two concurrent clients, stale and revoked views, competing choices, grant and checkout changes, altered task or worker, missing signatures, lost replies, unavailable evidence and scoped receipt recovery after reconstructing the coordinator and worker objects. Launch records a test marker in memory.

Authentication, the protected registry and credentials, filesystem and Git observation, and process creation are stand-ins. The coordinator uses a fixture-only ledger. Before live use, bind a real exclusive action producer and cancellation mechanism to durable authority transactions, enforce replay protection across retention and recovery, prevent any alternate dispatch path in the actual host, review receipt retention, and test the authenticated client, real worker and process restart. Generic approvals remain unattributed. These tests establish no production job, live deployment, Android or physical-device acceptance.
