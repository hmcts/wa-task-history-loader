# 6. APPLY

**In one sentence:** write the planned history rows into a database: by default into a copy on your
machine (a trial), and only when you say so explicitly into the real replica.

## Why it exists

Everything before APPLY only read data and made lists. APPLY is the first operation that changes
something. To keep that safe it has two modes, and the harmless one is the default.

| | Trial (default) | Real |
|---|---|---|
| Setting | nothing, or `apply.target=LOCAL` | `apply.target=REPLICA` **and** `apply.enabled=true` |
| Writes to | The local replica: schema `cft_task_db` in the work database on your machine | The replica |
| The real replica | Only read | **Changed** |
| Needs a replication slot | No | Yes |
| Safety gate | Third | Fourth and last |

In both modes it also writes the audit to the work database, so that [ROLLBACK](07-rollback.md) can
undo it.

## Workflow: the checks before anything is written

```mermaid
flowchart TD
    A["APPLY starts"] --> B{"Target?"}
    B -- "LOCAL (default)" --> D
    B -- "REPLICA" --> C{"apply.enabled=true?"}
    C -- "no" --> X1["Stop: APPLY is switched off"]
    C -- "yes" --> D{"Does this work schema still hold<br/>applied work for the OTHER target?"}
    D -- "yes" --> X2["Stop: ROLLBACK that target first,<br/>then PLAN again"]
    D -- "no" --> E{"Target REPLICA and the plan<br/>copies task rows?"}
    E -- "no" --> G
    E -- "yes" --> F{"Replication slot active and past<br/>the point of the snapshot?"}
    F -- "no" --> X3["Stop: wait for replication<br/>to catch up"]
    F -- "yes" --> G["Apply the planned tasks,<br/>100 at a time"]
```

Why the replication check: a task that is missing from the replica might only be late. If APPLY copied
it by hand and replication then delivered it as well, replication would stop on a duplicate key. Once
the slot has confirmed everything up to the snapshot, whatever is still missing is really lost.

## Workflow: what happens to one task

Each task is one transaction on the target. A task that fails is undone on its own, and the others
continue.

```mermaid
flowchart TD
    A["Lock the task's row on the target"] --> B{"Is the task there, or absent,<br/>as the plan expected?"}
    B -- "no" --> S["SKIPPED_REPLICA_CHANGED<br/>nothing is touched"]
    B -- "yes" --> C["Remember the task's report records<br/>as they are now"]
    C --> D["REPLACE mode: delete the report records"]
    D --> E["Insert the planned history rows<br/>with their original timestamps"]
    E --> F{"The task's row<br/>on the target is ..."}
    F -- "missing" --> G["Insert the primary's row.<br/>The target's own triggers write the last<br/>history row and build the report records"]
    F -- "out of date" --> H["Update it from the primary's row.<br/>The triggers do the same"]
    F -- "up to date" --> I["Rebuild the report records with the<br/>target's own functions"]
    G --> J{"Has the primary changed<br/>the task since SNAPSHOT?"}
    J -- "yes" --> K["DEFERRED_CHANGED_SINCE_SNAPSHOT<br/>this task is undone"]
    J -- "no" --> L["Save the audit in the work database"]
    H --> L
    I --> L
    L --> M["Commit on the target"]
    M --> N["SEEDED, SYNCED or INSERTED"]
```

The lock in the first box is the same lock replication takes before it writes a task, so APPLY and
replication never work on one task at the same moment.

The tool creates nothing on the replica: no schema, no table, no function, not even a temporary one. It
only inserts, updates and deletes rows in the replica's own `cft_task_db` tables.

## Part A: the trial on the local replica

### Before you start

- [SNAPSHOT](01-snapshot.md), [EXTRACT](02-extract.md) and [PLAN](03-plan.md) have run, and you have read
  the [REPORT](04-report.md).

### Environment variables

| Variable | Needed | Meaning |
|---|---|---|
| `REPLICA_DB_*` | Yes | The trial copies the replica's rows of each task to your machine first. Read access is enough |
| `PRIMARY_DB_*` | Yes | For a task the replica never had, APPLY asks the primary whether it changed since the snapshot |
| `LOADER_APPLY_MAX_TASKS` | Optional | Stop after this many tasks |
| `LOADER_REBUILD_MODE` | Optional, default `REPLACE` | See [Rebuild mode](#rebuild-mode) |
| `LOADER_APPLY_TARGET`, `LOADER_APPLY_ENABLED` | Leave unset | Unset means trial |

### Run it

A first look at 100 tasks:

```bash
./gradlew bootRun --args='--history-loader.command=APPLY --history-loader.apply.max-tasks=100'
```

Then everything:

```bash
./gradlew bootRun --args='--history-loader.command=APPLY'
```

With the jar:

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=APPLY --history-loader.apply.max-tasks=100
```

### What the trial does differently

```mermaid
sequenceDiagram
    participant W as Work DB (the plan)
    participant L as Loader
    participant R as Replica (read only)
    participant C as Local replica (your machine)

    loop every 100 planned tasks
        L->>W: next 100 planned tasks
        L->>R: read these tasks' rows, history and report records
        R-->>L: rows as JSON, in one statement
        L->>C: replace what the local replica holds for these tasks
        L->>C: apply the plan, task by task
        L->>W: save the audit
    end
```

The local replica has the real replica's tables, triggers and report functions, built from the same
migrations. After the copy it holds for these tasks exactly what the replica holds. So what you see
there after APPLY is what the replica would look like.

### What you should see

The numbers are examples.

```text
Running APPLY in work schema task_history_restore
Applying the plan to the local replica (a trial; set history-loader.apply.target=REPLICA for the real one)
Applied 100 tasks to the local replica (a trial; set history-loader.apply.target=REPLICA for the real one). Outcomes: {INSERTED=9, SEEDED=38, SYNCED=53}
Finished APPLY
```

### Look at the result

```bash
docker compose exec work-db psql -U loader task_history_loader
```

```sql
-- which tasks were applied, and how
select task_id, applied_at, seeded, synced
from task_history_restore.applied_task
order by applied_at
limit 20;

-- the history of one task on the local replica, old and new rows together
select update_id, updated, update_action, updated_by, state, assignee
from cft_task_db.task_history
where task_id = '<id>'
order by updated, update_id;

-- which of those rows APPLY added: INSERT = inserted by the tool, TRIGGER = written by the trigger
select update_id, via
from task_history_restore.applied_row
where task_id = '<id>'
order by update_id;

-- the task's report record after the rebuild
select * from cft_task_db.reportable_task where task_id = '<id>';

-- the same record as it was before APPLY
select jsonb_pretty(reportable_task_before)
from task_history_restore.applied_task
where task_id = '<id>';
```

### After the trial

The trial must be undone before the real run. Its audit holds row ids of the local replica, which mean
nothing on the real one.

```bash
./gradlew bootRun --args='--history-loader.command=ROLLBACK'
```

```bash
./gradlew bootRun --args='--history-loader.command=PLAN'
```

The second PLAN works from the same snapshot, the same App Insights records and the same replica, so it
is the plan you just tried.

### What the trial cannot show

- How long APPLY takes against the replica over the network.
- Whether the replica's login is allowed to write to its tables.
- How APPLY shares a task's row lock with replication, because nothing else writes to the local replica.

## Part B: the real replica

### Before you start

- [ ] The [REPORT](04-report.md) has been reviewed.
- [ ] The [BACKTEST](05-backtest.md) accuracy is acceptable.
- [ ] The trial looked right, has been rolled back, and PLAN has run again.
- [ ] Replication is running again and has caught up.
- [ ] You run the tool from a machine close to the replica. APPLY talks to the replica about ten times
  per task. Over a slow link expect a few tasks per second.
- [ ] You know the name of the replication slot that feeds the replica's tasks table. On the primary:

  ```sql
  select slot_name, active, confirmed_flush_lsn from pg_replication_slots;
  ```

### Environment variables

| Variable | Needed | Meaning |
|---|---|---|
| `REPLICA_DB_*` | Yes | The login needs **write** access to the tables of `cft_task_db`. It does not need the right to create anything |
| `PRIMARY_DB_*` | Yes | Read only: the replication slot check, and the check that a task has not changed since the snapshot |
| `LOADER_REBUILD_MODE` | Optional, default `REPLACE` | See [Rebuild mode](#rebuild-mode) |

Give the settings below on the command line of each run, not as exported variables.

| Setting | Meaning |
|---|---|
| `--history-loader.apply.target=REPLICA` | Write to the replica |
| `--history-loader.apply.enabled=true` | The explicit switch. Without it APPLY refuses the replica |
| `--history-loader.apply.replication-slot=<slot>` | The primary's slot that feeds the replica's tasks table |
| `--history-loader.apply.max-tasks=100` | Stop after 100 tasks |

For a rehearsal against a restored copy of the replica, which nothing replicates into, there is no slot
to check. Use `--history-loader.apply.skip-replication-check=true` in place of the slot name. Never use
it against the live replica.

### Run it

First 100 tasks:

```bash
./gradlew bootRun --args='--history-loader.command=APPLY --history-loader.apply.target=REPLICA --history-loader.apply.enabled=true --history-loader.apply.max-tasks=100 --history-loader.apply.replication-slot=<slot>'
```

Check them with the queries under [Look at the result](#look-at-the-result). The `task_history_restore`
tables are still in the work database. Run the `cft_task_db` queries on the replica this time.

Then the rest:

```bash
./gradlew bootRun --args='--history-loader.command=APPLY --history-loader.apply.target=REPLICA --history-loader.apply.enabled=true --history-loader.apply.replication-slot=<slot>'
```

With the jar:

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=APPLY \
  --history-loader.apply.target=REPLICA --history-loader.apply.enabled=true \
  --history-loader.apply.max-tasks=100 \
  --history-loader.apply.replication-slot=<slot>
```

A second run continues with the tasks that are still `PLANNED`. Tasks already applied are not applied
again.

### Until nothing is left

Some tasks are put off because they changed on the primary after the snapshot. Repeat the round until
[REPORT](04-report.md) shows no `DEFERRED` tasks.

```mermaid
flowchart LR
    A["SNAPSHOT"] --> B["wait 10 min"] --> C["EXTRACT"] --> D["PLAN"] --> E["APPLY<br/>target REPLICA"] --> F["REPORT"]
    F --> G{"DEFERRED<br/>tasks left?"}
    G -- "yes" --> A
    G -- "no" --> H["Done"]
```

A repeat round adds nothing for tasks that are already restored.

## Outcomes

The last log line counts the tasks by outcome.

| Outcome | Meaning | What to do |
|---|---|---|
| `INSERTED` | The missing history rows were inserted and the report records rebuilt | Nothing |
| `SEEDED` | The target never had the task. Its row was created from the primary's | Nothing |
| `SYNCED` | The target's row of the task was behind. It was brought up to date from the primary's | Nothing |
| `SKIPPED_REPLICA_CHANGED` | The task arrived on, or left, the replica after it was planned. Untouched | Run PLAN again |
| `DEFERRED_CHANGED_SINCE_SNAPSHOT` | The primary changed the task after the snapshot. Untouched | Run SNAPSHOT, EXTRACT, PLAN, APPLY again |
| `FAILED` | Applying it failed. That task was undone | Read the reason, see below |

```sql
-- why tasks failed
select task_id, failed_at, step, message
from task_history_restore.apply_failure
order by failed_at desc;
```

A failed task stays `PLANNED`, so the next APPLY tries it again. The usual cause is a task's row that
replication held locked for more than five seconds.

## Rebuild mode

The report records (`reportable_task`, `task_assignments`) are computed from a task's history.

| `apply.rebuild-mode` | What it does | Result |
|---|---|---|
| `REPLACE` (default) | Deletes the task's report records and builds them again from the completed history | Correct values. But `task_assignments.assignment_id` and `reportable_task.update_id` change, and fields an older version of the report function left empty (`outcome`, `agent_name`) are filled in |
| `MERGE` | Runs the report functions over the existing records, as the product's own refresh does | Ids stay. But values that were first computed from the incomplete history (first assigned, wait time) stay too |

Decide with whoever consumes these tables.

## Good to know

- **The audit comes first.** For each task the audit is saved in the work database before the target
  commits. If the tool dies in between, the audit may list a task the target did not keep, which a new
  PLAN or a ROLLBACK puts right. It never misses a task the target did keep.
- **One target at a time.** A work schema serves either the local replica or the real one. To switch,
  ROLLBACK on the old target and PLAN again.
- **A trial is always safe.** Unless both `apply.target=REPLICA` and `apply.enabled=true` are set, the
  tool's connections to the replica are read-only, so the database itself refuses a write.

## If it goes wrong

| Message | Meaning | What to do |
|---|---|---|
| `APPLY changes replica data and is switched off` | `apply.target=REPLICA` without `apply.enabled=true` | Add `--history-loader.apply.enabled=true` if you really mean the replica |
| `This work schema holds the plan and the audit of an APPLY to LOCAL, which mean nothing on REPLICA` | A trial is still applied | Run `ROLLBACK`, then `PLAN`, then APPLY again |
| `Set history-loader.apply.replication-slot ...` | No slot name was given | Add `--history-loader.apply.replication-slot=<slot>` |
| `The primary has no replication slot named ...` | Wrong slot name | Check `pg_replication_slots` on the primary |
| `Replication slot ... is not active` | Replication is not running | Start replication first |
| `Replication slot ... has not yet confirmed the point where the primary was read` | The replica is still catching up | Wait, then run APPLY again |
| `The snapshot does not record where the primary's log stood` | No log position is stored with the snapshot | Run SNAPSHOT and PLAN again |
| In `apply_failure`: `the history row the plan copies from no longer exists` | The replica changed since PLAN | Run PLAN again |
| In `apply_failure`: `canceling statement due to lock timeout` | Replication held the task's row | Run APPLY again |

---

Next: [7. ROLLBACK](07-rollback.md) · Back to the [index](README.md)
