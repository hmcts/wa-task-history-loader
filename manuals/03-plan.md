# 3. PLAN

**In one sentence:** for every task in the snapshot, work out which history rows the replica is missing,
and store that list on your machine. Nothing is sent to the replica.

## Why it exists

PLAN is the thinking step. It puts everything known about a task in time order, follows the task's state
the way Task Management would have, and writes down a history row for every change that is not on the
replica yet. Because the result is only a list in the work database, you can read it, question it and
redo it as often as you like before anything is applied.

| At a glance | |
|---|---|
| Reads | The replica (`task_history` and `tasks`), and the work database (snapshot and App Insights events) |
| Writes | The work database only: `task_plan`, `planned_row`, `plan_issue` |
| Changes on the replica | None. The connection is read-only |
| Safe to run again | Yes. Each run replaces the previous plan |

## Where the evidence comes from

```mermaid
flowchart LR
    subgraph work["Work database (your machine)"]
        S["primary_task<br/>the primary's row of the task"]
        T["telemetry_event<br/>App Insights records"]
    end
    subgraph replica["Replica (read only)"]
        H["task_history<br/>rows it already has"]
        K["tasks<br/>its row of the task, if any"]
    end
    S --> P["PLAN<br/>one task at a time"]
    T --> P
    H --> P
    K --> P
    P --> O["task_plan<br/>planned_row<br/>plan_issue"]
```

The evidence is trusted in this order:

| # | Evidence | Gives | Marked as |
|---|---|---|---|
| 1 | History rows the replica already has | What needs no rebuilding | not planned |
| 2 | The primary's current row | The task's last change: action, time, user, full state | `EXACT` |
| 3 | App Insights records | That a change happened, when, and usually who did it | `OBSERVED` |
| 4 | Two rules for what App Insights did not keep | The first row of a task, and a `Complete` before a `Terminate` | `INFERRED` |

Evidence that does not fit (a request with no user, an event on a closed task) is never forced to fit.
It is written to `plan_issue` with a reason and left out.

## Workflow

```mermaid
flowchart TD
    A["Read gap-start, gap-end and the as-of time"] --> B["Calibrate: learn Task Management's own user ids<br/>from the replica's history of the 7 days before the gap"]
    B --> C["Delete the previous plan"]
    C --> D["Take the next 2000 tasks from the snapshot"]
    D --> E["Gather the evidence for each task"]
    E --> F{"Can this task<br/>be planned now?"}
    F -- "no, a person must look" --> U["UNRESOLVED"]
    F -- "no, it changed too recently" --> V["DEFERRED"]
    F -- "yes" --> G["Walk the task's events in time order<br/>and write a row for each missing change"]
    G --> I{"Anything to insert<br/>or to copy?"}
    I -- "yes" --> J["PLANNED"]
    I -- "no" --> N["NOTHING_TO_DO"]
    U --> S["Save the batch in the work database"]
    V --> S
    J --> S
    N --> S
    S --> M{"More tasks?"}
    M -- "yes" --> D
    M -- "no" --> Z["Print the totals"]
```

## A worked example

One task. The replica has its creation row from before the gap. During the gap a user claimed it and
completed it, and the system then terminated it.

```
 before the gap  |              the gap: the replica received nothing              |
                 |                                                                 |
  09:00          |   10:02:11          11:30:40            11:30:52                |
  Configure      |   claim request     complete request    Terminate               |
  (real row on   |   (App Insights)    (App Insights)      (the primary's row      |
   the replica)  |                                          as it is today)        |
             gap-start                                                          gap-end
```

PLAN writes three rows for this task. You can see them with:

```sql
select updated, update_action, updated_by, state, assignee, confidence, rule
from task_history_restore.planned_row
where task_id = '<id>'
order by updated;
```

```text
       updated       | update_action | updated_by |   state    | assignee | confidence |        rule
---------------------+---------------+------------+------------+----------+------------+---------------------
 2026-11-05 10:02:11 | Claim         | user-a     | ASSIGNED   | user-a   | OBSERVED   | claim-request
 2026-11-05 11:30:40 | Complete      | user-a     | COMPLETED  | user-a   | OBSERVED   | complete-request
 2026-11-05 11:30:52 | Terminate     | system     | TERMINATED | user-a   | EXACT      | primary-current-row
```

If App Insights had not kept the complete request, the second row would still be planned, because a
task terminated as completed always has a `Complete` row first. It would be placed one minute before the
`Terminate` row and marked `INFERRED` with the rule `complete-before-terminate`.

## What a task can end up as

| Status in `task_plan` | Meaning | What happens next |
|---|---|---|
| `PLANNED` | There are rows to insert, or the task's row must be copied to the replica | APPLY handles it |
| `NOTHING_TO_DO` | The replica already has everything | Nothing |
| `UNRESOLVED` | The task cannot be planned from the evidence, usually because the start of its history cannot be established | Left alone. The reason is in `detail` |
| `DEFERRED` | The task is missing from the replica and changed in the last 15 minutes before the snapshot, so it may only be late | Picked up by the next SNAPSHOT, EXTRACT, PLAN round |
| `APPLIED` | Set later by APPLY, not by PLAN | Already done |

Reasons you can find in `task_plan.detail`:

| Detail | Meaning |
|---|---|
| `history-without-task-row` | The replica has history for the task but no task row. Should not happen, a person must look |
| `missing-on-replica-but-created-after-gap` | The task was created after replication resumed and is still missing. That is not caused by the gap |
| `changed-too-recently` | See `DEFERRED` above |
| `system-user-unknown` | Calibration found no user id for a system action |
| `auto-assignee-unknown` | An auto-assigned task was reassigned before any exact row, so its first assignee is not recorded anywhere |
| `changed-since-snapshot` | Set by APPLY: the primary changed the task after the snapshot |

## Before you start

- [SNAPSHOT](01-snapshot.md) has run.
- [EXTRACT](02-extract.md) has run **to the end** after that snapshot. PLAN does not check this. A plan
  made without the App Insights records contains only the exact and inferred rows.

## Environment variables

| Variable | Needed | Meaning |
|---|---|---|
| `REPLICA_DB_HOST`, `REPLICA_DB_PORT`, `REPLICA_DB_NAME` | Yes | Where the replica is |
| `REPLICA_DB_USERNAME`, `REPLICA_DB_PASSWORD` | Yes | Login with read access to `cft_task_db` |
| `REPLICA_DB_OPTIONS` | If the server needs it | For example `?sslmode=require` |
| `WORK_DB_*` | Optional | Defaults match `docker-compose.yml` |

The primary and App Insights are not contacted. PLAN uses what SNAPSHOT and EXTRACT already stored.

## Run it

```bash
./gradlew bootRun --args='--history-loader.command=PLAN'
```

With the jar:

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=PLAN
```

Leaving out one kind of row, for example warnings:

```bash
./gradlew bootRun --args='--history-loader.command=PLAN --history-loader.planning.include-warnings=false'
```

## What you should see

The numbers are examples.

```text
Running PLAN in work schema task_history_restore
Calibrated on the PT168H before the gap: system users {Configure=..., AutoAssign=..., AddWarning=..., MarkForReconfigure=...}
Planned 9321 history rows. Tasks by outcome: {PLANNED=4210, NOTHING_TO_DO=43790, UNRESOLVED=95, DEFERRED=118}
Finished PLAN
```

`PT168H` is seven days, the calibration period.

## Check the result

```bash
docker compose exec work-db psql -U loader task_history_loader
```

```sql
-- tasks by outcome
select status, count(*) as tasks, sum(planned_rows) as history_rows
from task_history_restore.task_plan
group by status
order by tasks desc;

-- tasks that could not be planned, with the reason
select task_id, status, detail
from task_history_restore.task_plan
where status in ('UNRESOLVED', 'DEFERRED');

-- evidence that was left out, by reason
select issue, event_kind, count(*)
from task_history_restore.plan_issue
group by 1, 2
order by 3 desc;
```

For a readable summary of all of this, run [REPORT](04-report.md).

## Settings that change the plan

All are optional and have no environment variable. Pass them in `--args`.

| Setting | Default | Effect |
|---|---|---|
| `history-loader.planning.include-warnings` | `true` | Rebuild `AddWarning` rows. They do not affect report records |
| `history-loader.planning.include-reconfiguration` | `true` | Rebuild `MarkForReconfigure` and reconfiguration `Configure` rows |
| `history-loader.planning.duplicate-creation-row` | `true` | Write a task's first row twice, as Task Management does. Reports count rows |
| `history-loader.planning.match-tolerance` | `1m` | A real row within this time after an App Insights record is taken to be that record's row, so it is not rebuilt twice |
| `history-loader.planning.settle-period` | `15m` | Tasks changed more recently than this before the snapshot are `DEFERRED` |
| `history-loader.calibration.lookback` | `7d` | Length of the period before the gap used for calibration |

## Good to know

- **A new plan never forgets what was applied.** PLAN deletes `task_plan`, `planned_row` and
  `plan_issue`. The audit of APPLY (`applied_task`, `applied_row`) stays.
- **Planning again after APPLY on the replica is safe.** The inserted rows are now on the replica, so
  PLAN sees them and plans nothing more for those tasks.
- **Times.** A rebuilt row carries the timestamp of its App Insights record. Task Management stamped
  the real row a moment later. Nobody reading a report can tell the difference, so the tool does not
  estimate it.

## If it goes wrong

| Message | Meaning | What to do |
|---|---|---|
| `Set history-loader.gap-start and history-loader.gap-end` | A gap date is missing | Set both, see [The gap dates](00-setup.md#the-gap-dates) |
| `history-loader.gap-end must be after history-loader.gap-start` | The dates are the wrong way round | Correct them |
| `The moment the primary was read is not known. Run the SNAPSHOT command first.` | No snapshot in this work schema | Run [SNAPSHOT](01-snapshot.md) |
| `The primary was read at ..., before the gap ended at ...` | `gap-end` is later than the snapshot | Check `gap-end` |
| A connection error that names the replica's host | The replica cannot be reached | Check VPN and `REPLICA_DB_*` |

---

Next: [4. REPORT](04-report.md) · Back to the [index](README.md)
