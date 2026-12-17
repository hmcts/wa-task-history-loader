# 10. CHECK

**In one sentence:** count the tasks whose state on the replica is not the state the primary has, and
after a trial APPLY see how many of them the trial has put in sync.

## Why it exists

A restore is done because the replica shows tasks in a state they no longer have. CHECK puts a number
on that. Run it before a restore to see how many tasks are affected, and after a trial APPLY to see
whether the trial fixed them.

| | Check (default) | After a trial |
|---|---|---|
| Setting | nothing, or `check.local-replica=false` | `check.local-replica=true` |
| Compares the primary with | The replica | The replica, then the local replica for the tasks that are not in sync |
| Tells you | How many tasks are not in sync on the replica | Also how many of those are in sync on the local replica now, and why the others are not |

It only reads the primary and the replica. The one thing it writes is a work table on your machine.

## What "in sync" means

CHECK looks at every task the primary has changed since `gap-start`. A task is in sync when its report
record, its row in the replica's `reportable_task` table, shows the state the task has on the primary.
That record is what the reports show.

A task with no report record on the replica is not in sync. Either the replica does not have the task
at all, or its history does not start with the task's creation, so the report functions left it out.

Only that final state is compared. CHECK does not look at the replica's `tasks` row or at
`task_history`, so it says nothing about missing history rows.

One exception keeps the count honest while users are working: if the primary changes a task again
after CHECK has read it, and the replica already has that newer change, the task counts as in sync.

## Workflow

```mermaid
flowchart TD
    A["CHECK starts"] --> B["Read from the primary the id, state and time of last change<br/>of every task changed since gap-start"]
    B --> C["Keep them in the work database"]
    C --> D["Take the next 1,000 tasks"]
    D --> E["Ask the replica what it shows for them"]
    E --> F{"check.local-replica=true<br/>and some are not in sync?"}
    F -- "yes" --> G["Ask the local replica<br/>about those tasks"]
    F -- "no" --> H{"More tasks?"}
    G --> H
    H -- "yes" --> D
    H -- "no" --> I["Print the counts"]
```

## Before you start

- `gap-start` is set, see [The gap dates](00-setup.md#the-gap-dates). `gap-end` is not used.
- For the check after a trial: a trial [APPLY](06-apply.md) has run and has not been rolled back.

CHECK needs no SNAPSHOT, EXTRACT or PLAN. It reads the primary itself.

## Environment variables

| Variable | Needed | Meaning |
|---|---|---|
| `PRIMARY_DB_*` | Yes | Read only: one pass over the `tasks` table |
| `REPLICA_DB_*` | Yes | Read only, also for the check after a trial |
| `LOADER_CHECK_LOCAL_REPLICA` | No | `true` after a trial APPLY: the same check also runs on the local replica. `false` unless set. Same as `--history-loader.check.local-replica` |
| `LOADER_COPY_TIMEOUT` | No | How long the read of the primary may run, `1h` unless set |

App Insights is not contacted.

## Run it

How many tasks are not in sync on the replica:

```bash
./gradlew bootRun --args='--history-loader.command=CHECK'
```

The same after a trial APPLY, to see whether the tasks are in sync now:

```bash
./gradlew bootRun --args='--history-loader.command=CHECK --history-loader.check.local-replica=true'
```

With the jar:

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=CHECK \
  --history-loader.check.local-replica=true
```

## What you should see

The numbers are examples.

```text
Running CHECK in work schema task_history_restore
The primary has changed 412330 tasks since the gap started at 2026-11-04T11:48:48. Comparing their state with the replica's
Tasks whose state is not in sync on the replica: 1204 of 412330
Not in sync: 810 COMPLETED on the primary, ASSIGNED on the replica. For example: 0b6c..., 1d2e..., 5f7a...
Not in sync: 290 CANCELLED on the primary, UNASSIGNED on the replica. For example: 3a4b..., 7e8f...
Not in sync: 104 COMPLETED on the primary, no report record on the replica. For example: 8d9e..., 9c1b...
Finished CHECK
```

With `check.local-replica=true` a task the local replica shows in the primary's state is fine, whatever
the replica shows. So the `Not in sync` lines list only the tasks still not in sync on the local
replica, followed by one line for each reason:

```text
Tasks whose state is not in sync on the replica: 1204 of 412330
After the trial APPLY, in sync on the local replica: 1197 of those 1204. Still not in sync: 7
Not in sync: 5 COMPLETED on the primary, ASSIGNED on the local replica. For example: 0b6c..., 1d2e..., 5f7a...
Not in sync: 2 COMPLETED on the primary, no report record on the local replica. For example: 3a4b..., 7e8f...
Still not in sync: 4 left UNRESOLVED by PLAN: auto-assignee-unknown. For example: 0b6c..., 1d2e..., 5f7a..., 9c1b...
Still not in sync: 2 failed in APPLY: the report record could not be rebuilt: the history does not start with a creation row. For example: 3a4b..., 7e8f...
Still not in sync: 1 not in the snapshot. For example: 8d9e...
```

How to read it:

| Number | Meaning |
|---|---|
| `The primary has changed ... tasks` | Every task changed since `gap-start`. These are the tasks CHECK looks at |
| `not in sync on the replica` | The tasks whose report record on the replica shows another state than the primary, or that have none |
| `in sync on the local replica` | Of those, the tasks the trial APPLY has put in sync |
| `Still not in sync` | Of those, the tasks whose report record on the local replica also shows another state, or that have none there |
| `Not in sync: 810 COMPLETED on the primary, ASSIGNED on the replica` | The two final states that differ, and how many tasks have that pair. `no report record` means the replica named has no report record of the task. The pair most tasks have is printed first, and a line names at most ten task ids. With `check.local-replica=true` only the tasks still not in sync on the local replica are listed |

### Why a task is still not in sync

CHECK works the reason out from what SNAPSHOT, PLAN and APPLY recorded about the task in the work
database. A task gets the first reason of this table that holds for it. The reason that holds for the
most tasks is printed first, and a line names at most ten task ids.

| Reason | Meaning |
|---|---|
| `not in the snapshot` | SNAPSHOT did not read the task, so nothing was planned for it. SNAPSHOT leaves out a task created after `gap-end`, and CHECK does not |
| `in the snapshot, but not planned` | PLAN has not run since that snapshot |
| `left UNRESOLVED by PLAN: ...` | PLAN could not plan the task, for the reason named, so there was nothing to apply |
| `deferred by APPLY: changed on the primary after the snapshot` | APPLY left it for the next snapshot |
| `failed in APPLY: ...` | APPLY failed on it, with the message of its last failure. The `apply_failure` table holds the same |
| `planned, but not applied` | The trial stopped before it, because of `apply.max-tasks`, or skipped it because the replica changed after PLAN |
| `changed on the primary since the snapshot` | The trial dealt with it, and the primary has changed it again since. Nothing replicates to the local replica |
| `with nothing to add, according to PLAN` | PLAN found the replica's history complete, and the report record still shows another state |
| `applied, and still not in sync` | APPLY applied it, and the local replica still does not show the primary's state |

See [APPLY: Outcomes](06-apply.md#outcomes) for what APPLY does with a task.

## Where it fits

```mermaid
flowchart LR
    A["CHECK"] --> B["SNAPSHOT<br/>to PLAN"] --> C["APPLY<br/>trial"] --> D["CHECK<br/>local-replica=true"] --> E["ROLLBACK<br/>trial"]
```

After an APPLY to the real replica, run CHECK without the setting. The number of tasks not in sync on
the replica should have dropped.

## Good to know

- **It is quiet while it compares.** The replica is asked about 1,000 tasks per statement and nothing is
  printed in between, so a long gap with many changed tasks takes a while.
- **The first count always comes from the real replica**, also with `check.local-replica=true`. The local
  replica holds only the tasks a trial has applied, so by itself it cannot say which tasks were out of sync.
- **After the trial is rolled back** the local replica shows those tasks as they were, so they all count
  as `Still not in sync` again.
- **The reasons are read from the work schema CHECK runs in.** Run it with the same `LOADER_WORK_SCHEMA`
  as the trial. In another work schema the reasons are those of another restore, mostly
  `not in the snapshot`.
- **The primary's states are kept in the work table `primary_task_state`.** Every CHECK run replaces
  its content. Nothing is created on the primary or the replica.

## If it goes wrong

| Message | Meaning | What to do |
|---|---|---|
| `history-loader.gap-start is required` | No gap start is set | Set it, see [The gap dates](00-setup.md#the-gap-dates) |
| A connection error that names the primary's host | The primary cannot be reached | Check VPN and `PRIMARY_DB_*` |
| A connection error that names the replica's host | The replica cannot be reached | Check VPN and `REPLICA_DB_*` |
| `canceling statement due to statement timeout` while the primary is read | The read took longer than `LOADER_COPY_TIMEOUT` | Raise `LOADER_COPY_TIMEOUT`, or set it to `0` for no limit |

---

Back to the [index](README.md)
