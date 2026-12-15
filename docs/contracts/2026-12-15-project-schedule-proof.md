# One reviewed scheduled project occurrence

On 15 December 2026 an isolated Hermes 0.23.6 gateway connected a fixture chat to its registered workspace and processed one due occurrence per case. A second owner transport recovered the decision and scheduler outcome from SQLite. The test used two independent synthetic worker roles. No phone, real worker, external server or project was involved.

## What happened

| Decision or failure | Scheduler receipt after reconnect | Worker effects per case |
|---|---|---|
| Approve, then lose the submission response | The original receipt confirmed completion | One marker under the reviewed workspace |
| Deny | The original occurrence was cancelled | None |
| Approve, then lose both submission response and terminal observation | The scheduler retained unknown even when the worker later reported completion | One marker under the reviewed workspace |

Each case kept one occurrence, one execution ID and one decision record. Repeating the decision when either worker became available produced no additional execution. Foreign owner, wrong profile, stale attachment, unavailable worker and changed checkout checks refused the operation before dispatch. A worker result with a mismatched approval digest was rejected. The original approval never authorized a second launch.

The test disconnects the first transport after acceptance. In the approval cases it holds the worker before the effect and then releases it. A new transport and a fresh schedule operator read the outcome. The review, signed request, queue binding and observed effect agree on the exact project, worker instance and canonical workspace. The scheduler receipt alone does not contain the entire checkout proof. An unknown outcome needs reconciliation against the exact worker receipt and files.

## Runtime changes

The [native workspace reader](../../server_extensions/coordinator_workspaces/native_workspace_adapter.py) now reads the session record from the current authority's persistence interface on Hermes 0.23.6. Older authorities without that interface retain their original database reader. Missing and invalid records fail closed. Subscription, authenticated operator, revision, generation, archive and working-directory checks still apply.

The [incremental patch](../../scripts/native/hermes-0.23.6-project-schedule.patch) targets the exact maintained test baseline that already contains reviewed Run once, output and execution-reservation support. It adds the existing [project hold and decision logic](../../server_extensions/coordinator_workspaces/install_adapter.py) to the four scheduler modules and includes the matching workspace reader. Do not stack this patch on a gateway that already has project gates or a different workspace reader. Verify all five [input and output hashes](../../scripts/native/hermes-0.23.6-project-schedule.preimages.json) on a disposable source copy.

**Operational consequence** — When these gates are installed, jobs outside a valid automatic schedule policy are held. A missing policy can hold every ordinary job. Production use requires reviewing existing jobs, approved automatic specifications, trusted project routes, owner policy and rollback before any activation.

## Repeat the checks

With the patched isolated Hermes tree first on the Python import path and this repository importable, run [the synthetic fixture](../../scripts/native/hermes_0236_project_schedule_fixture.py) using pytest and its asyncio plugin. Use disposable homes, a temporary directory outside any real checkout and an external-I/O guard. Run the companion tests under `scripts/tests` for attached policy, project holds, project decisions and Run once approval.

The combined run passed 43 tests and 39 subtests. Eight tests exercise the new candidate directly, covering six schedule cases and both storage backends. The fixture uses real gateway session storage and subscriptions, owner method handlers, review validation, native fire and job locks, scheduler ledger, signed worker request, worker queue, claim and launch gates. It replaces platform-specific protected file readers, identity and checkout observations, transport and the launched program with isolated equivalents. The only worker effect is an exclusive marker file in a test directory. Neither a scheduler daemon nor an inference process runs.

Still open are real device and network delivery, the production attachment and policy resolver, complete Linux permission and Windows owner checks, the deployed worker transport, process interruption on real hardware, and an approved live occurrence with reconnect and receipt review. This evidence does not authorize activation.
