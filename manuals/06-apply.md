# 6. APPLY

**In one sentence:** write the planned history rows into a database: by default into a copy on your
machine (a trial), and only when you set one flag into the real replica.

## Why it exists

Everything before APPLY only read data and made lists. APPLY is the first operation that changes
something. To keep that safe it has two modes, and the harmless one is the default.

| | Trial (default) | Real |
|---|---|---|
| Setting | nothing, or `apply.real-replica=false` | `apply.real-replica=true` |
| Writes to | The local replica: schema `cft_task_db` in the work database on your machine | The replica |
| The real replica | Only read | **Changed** |
| Safety gate | Third | Fourth and last |

In both modes it also writes the audit to the work database, so that [ROLLBACK](07-rollback.md) can
undo it.

## Workflow: the check before anything is written

```mermaid
flowchart TD
    A["APPLY starts"] --> B{"apply.real-replica?"}
    B -- "false (default)" --> C["Write to the local replica"]
    B -- "true" --> D["Write to the real replica"]
    C --> E{"Does this work schema still hold<br/>work applied to the OTHER one?"}
    D --> E
    E -- "yes" --> X["Stop: ROLLBACK there first,<br/>then PLAN again"]
    E -- "no" --> G["Apply the planned tasks,<br/>100 at a time"]
```

APPLY does not wait for replication. The gap is long past, so a task the replica still lacks is lost,
not late.

## Workflow: what happens to one task

Each task is one transaction on the target. A task that fails is undone on its own, and the others
continue.

```mermaid
flowchart TD
    A["Lock the task's row on the target"] --> B{"Is the task there, or absent,<br/>as the plan expected?"}
    B -- "no" --> S["SKIPPED_REPLICA_CHANGED<br/>nothing is touched"]
    B -- "yes" --> C["Remember the task's report records<br/>as they are now"]
    C --> D["Delete the report records"]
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
| `LOADER_APPLY_WORKERS` | Optional | How many tasks to work on at once. Default 1. See [Workers](#workers) |
| `LOADER_APPLY_REAL_REPLICA` | Leave unset | Unset means trial |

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
        L->>C: apply the plan, one task per worker at a time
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
Applying the plan to the local replica (a trial; set history-loader.apply.real-replica=true for the real one). Tasks to apply: 100. Workers: 1
41250 tasks are planned. This run stops after 100, as history-loader.apply.max-tasks says.
APPLY: 31 of 100 tasks done (31.0%) in 10s. Speed: 3.1 tasks/s. About 22s left. Outcomes so far: {INSERTED=3, SEEDED=12, SYNCED=16}
APPLY: 64 of 100 tasks done (64.0%) in 20s. Speed: 3.2 tasks/s. About 11s left. Outcomes so far: {INSERTED=6, SEEDED=25, SYNCED=33}
APPLY: 97 of 100 tasks done (97.0%) in 30s. Speed: 3.2 tasks/s. About 0s left. Outcomes so far: {INSERTED=9, SEEDED=37, SYNCED=51}
Applied 100 tasks to the local replica (a trial; set history-loader.apply.real-replica=true for the real one) in 31s. Outcomes: {INSERTED=9, SEEDED=38, SYNCED=53}
Finished APPLY
```

How to read it:

| Line | Tells you |
|---|---|
| `Tasks to apply: 100` | How many tasks this run has ahead of it: the tasks still `PLANNED`, or `max-tasks` if that is fewer |
| `41250 tasks are planned. This run stops after 100` | Only with `max-tasks`: how much of the plan is left for later runs |
| `APPLY: 31 of 100 tasks done (31.0%) in 10s` | Where it is now. A line like this comes about every 10 seconds |
| `Speed: 3.1 tasks/s` | The average since the run started, all workers together |
| `About 22s left` | The tasks left at that speed. It is rough at first and settles as the run goes on |
| `Outcomes so far` | The tasks done, counted as in [Outcomes](#outcomes). A `FAILED` count that keeps growing is a reason to stop and look |
| `Applied 100 tasks ... in 31s` | The run is over, and how long it took |

A task that fails also gets a line of its own, with the reason, the moment it fails.

In a trial the speed includes copying each 100 tasks from the replica to your machine, so it says little
about the speed of the real run.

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
  per task. Over a slow link expect a few tasks per second per worker, see [Workers](#workers).

### Environment variables

| Variable | Needed | Meaning |
|---|---|---|
| `REPLICA_DB_*` | Yes | The login needs **write** access to the tables of `cft_task_db`. It does not need the right to create anything |
| `PRIMARY_DB_*` | Yes | Read only: the check that a task has not changed since the snapshot |

Give the settings below on the command line of each run, not as exported variables.

| Setting | Meaning |
|---|---|
| `--history-loader.apply.real-replica=true` | Write to the real replica |
| `--history-loader.apply.max-tasks=100` | Stop after 100 tasks |
| `--history-loader.apply.workers=4` | Work on 4 tasks at once. See [Workers](#workers) |

### Run it

First 100 tasks:

```bash
./gradlew bootRun --args='--history-loader.command=APPLY --history-loader.apply.real-replica=true --history-loader.apply.max-tasks=100'
```

Check them with the queries under [Look at the result](#look-at-the-result). The `task_history_restore`
tables are still in the work database. Run the `cft_task_db` queries on the replica this time.

Then the rest:

```bash
./gradlew bootRun --args='--history-loader.command=APPLY --history-loader.apply.real-replica=true'
```

With the jar:

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=APPLY \
  --history-loader.apply.real-replica=true --history-loader.apply.max-tasks=100
```

A second run continues with the tasks that are still `PLANNED`. Tasks already applied are not applied
again.

### Until nothing is left

Some tasks are put off because they changed on the primary after the snapshot. Repeat the round until
[REPORT](04-report.md) shows no `DEFERRED` tasks.

```mermaid
flowchart LR
    A["SNAPSHOT"] --> B["wait 10 min"] --> C["EXTRACT"] --> D["PLAN"] --> E["APPLY<br/>real replica"] --> F["REPORT"]
    F --> G{"DEFERRED<br/>tasks left?"}
    G -- "yes" --> A
    G -- "no" --> H["Done"]
```

A repeat round adds nothing for tasks that are already restored.

## Workers

APPLY works on one task at a time unless told otherwise. Over a link to Azure most of a task's time is
spent waiting: about ten round trips to the replica and one to the primary, one after the other. With
`apply.workers=N` it works on N tasks at once, each in its own transaction on its own connection, so
while the network is what holds it back it gets nearly N times faster.

What stays the same:

- Each task is one transaction that locks only that task's rows. Two workers never get the same task,
  and tasks on different workers do not wait for each other.
- The audit is saved before each task commits, so ROLLBACK covers every task that was kept. If the tool
  dies, up to N tasks can be cut off halfway instead of one. A new PLAN or a ROLLBACK puts them right.
- The next 100 tasks are read once the whole page is done.

What changes:

- **The replica takes N times the load.** Each task fires the replica's triggers, which rebuild report
  records in tables with many indexes, while replication writes to the same replica and reports read from
  it. Start with 4 and watch replication lag. Go higher only if it stays low.
- Each worker holds a connection to the replica, and one to the primary, until its task commits. Every
  connection pool gets at least as many connections as there are workers.
- Tasks commit in the order they finish, so new `update_id` numbers no longer follow task order. The
  replica's report functions order a task's history by `updated`, not `update_id`.
- [ROLLBACK](07-rollback.md) uses the same setting and works the same way.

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

## Report records

The report records (`reportable_task`, `task_assignments`) are computed from a task's history. APPLY
deletes a task's report records and builds them again from the completed history, because the report
functions keep the first values they see (first assigned, wait time), and those came from the incomplete
history.

The values are correct afterwards. But `task_assignments.assignment_id` and `reportable_task.update_id`
change, and fields an older version of the report function left empty (`outcome`, `agent_name`) are filled
in. Tell whoever consumes these tables.

## Good to know

- **The audit comes first.** For each task the audit is saved in the work database before the target
  commits. If the tool dies in between, the audit may list a task the target did not keep, which a new
  PLAN or a ROLLBACK puts right. It never misses a task the target did keep.
- **One target at a time.** A work schema serves either the local replica or the real one. To switch,
  ROLLBACK on the old target and PLAN again.
- **A trial is always safe.** Unless `apply.real-replica=true` is set, the tool's connections to the
  replica are read-only, so the database itself refuses a write.

## If it goes wrong

| Message | Meaning | What to do |
|---|---|---|
| `This work schema holds the plan and the audit of an APPLY to LOCAL, which mean nothing on REPLICA` | A trial is still applied | Run `ROLLBACK` without the flag, then `PLAN`, then APPLY again |
| In `apply_failure`: `the history row the plan copies from no longer exists` | The replica changed since PLAN | Run PLAN again |
| In `apply_failure`: `canceling statement due to lock timeout` | Replication held the task's row | Run APPLY again |

---

Next: [7. ROLLBACK](07-rollback.md) · Back to the [index](README.md)
