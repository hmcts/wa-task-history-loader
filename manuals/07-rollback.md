# 7. ROLLBACK

**In one sentence:** undo what APPLY did: remove the history rows it added and put the report records
back as they were.

## Why it exists

ROLLBACK is the way back. You use it in two situations:

1. **After every trial.** It clears the local replica's changes so the work schema can be used for the
   real replica.
2. **After a real APPLY that should not stay.** It takes the replica back to how it was.

It works only from the audit that APPLY saved in the work database (`applied_task`, `applied_row`). It
does not need the primary, App Insights or a plan.

| | Trial (default) | Real |
|---|---|---|
| Setting | nothing, or `apply.target=LOCAL` | `apply.target=REPLICA` **and** `apply.enabled=true` |
| Changes | The local replica on your machine | **The replica** |
| Must match | The target the APPLY had | The target the APPLY had |

## Workflow

```mermaid
flowchart TD
    A["ROLLBACK starts"] --> B{"Target REPLICA without<br/>apply.enabled=true?"}
    B -- "yes" --> X1["Stop: ROLLBACK is switched off"]
    B -- "no" --> C{"Was the APPLY made<br/>to this same target?"}
    C -- "no" --> X2["Stop: use the target<br/>the APPLY had"]
    C -- "yes" --> D["Read the audit,<br/>100 tasks at a time"]
    D --> E["Undo each task<br/>in its own transaction"]
    E --> F{"More tasks<br/>in the audit?"}
    F -- "yes" --> D
    F -- "no" --> G["Print how many were rolled back"]
```

What "undo each task" means:

```mermaid
flowchart TD
    A["Lock the task's row on the target"] --> B{"Did APPLY create<br/>this task's row?"}
    B -- "yes" --> C["Delete the task's row<br/>and all of its history"]
    B -- "no" --> D["Delete only the history rows<br/>APPLY inserted"]
    C --> E["Delete the task's report records"]
    D --> E
    E --> F["Put back the report records<br/>saved before APPLY"]
    F --> G{"Did APPLY create<br/>this task's row?"}
    G -- "no" --> H["Run the report functions once, so the records<br/>include what replication delivered since"]
    G -- "yes" --> I["Commit on the target"]
    H --> I
    I --> J["Remove the task from the audit"]
```

## What ROLLBACK does not reverse

Two things stay as APPLY left them, on purpose.

| Situation | What stays | Why |
|---|---|---|
| APPLY brought a task's row up to date (`SYNCED`) | The row stays up to date, together with the one history row that update wrote | Putting a row back that is known to be stale has no value |
| APPLY created a task's row (`SEEDED`) | The task is removed completely, including history that replication has written for it since | The replica goes back to not having the task, so its updates are skipped again |

## Before you start

- An APPLY has run from this work schema, and the work database still exists.
- You use the same target the APPLY had.

## Environment variables

**Trial (local replica):** none are required. Everything it needs is in the work database.

**Real replica:**

| Variable | Needed | Meaning |
|---|---|---|
| `REPLICA_DB_*` | Yes | The login needs write access to the tables of `cft_task_db` |

The primary and App Insights are not contacted in either mode. No replication slot is needed.

## Run it

Undo a trial:

```bash
./gradlew bootRun --args='--history-loader.command=ROLLBACK'
```

Undo an APPLY on the real replica:

```bash
./gradlew bootRun --args='--history-loader.command=ROLLBACK --history-loader.apply.target=REPLICA --history-loader.apply.enabled=true'
```

With the jar:

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=ROLLBACK \
  --history-loader.apply.target=REPLICA --history-loader.apply.enabled=true
```

## What you should see

The numbers are examples.

```text
Running ROLLBACK in work schema task_history_restore
Rolled back 100 tasks on the local replica (a trial; set history-loader.apply.target=REPLICA for the real one)
Finished ROLLBACK
```

On the real replica the line ends with `on the replica`.

## Check the result

```bash
docker compose exec work-db psql -U loader task_history_loader
```

```sql
-- the audit should be empty after a complete rollback
select (select count(*) from task_history_restore.applied_task) as tasks_still_applied,
       (select count(*) from task_history_restore.applied_row)  as rows_still_applied;

-- tasks that could not be rolled back, with the reason
select task_id, failed_at, message
from task_history_restore.apply_failure
where step = 'ROLLBACK'
order by failed_at desc;
```

## Always run PLAN afterwards

```bash
./gradlew bootRun --args='--history-loader.command=PLAN'
```

After a rollback the stored plan still marks the tasks as applied, so it no longer matches the target.
A new PLAN puts that right. APPLY on the other target is refused until it has run.

The usual switch from trial to real is therefore:

```mermaid
flowchart LR
    A["APPLY<br/>trial"] --> B["Look at<br/>the result"] --> C["ROLLBACK<br/>trial"] --> D["PLAN"] --> E["APPLY<br/>target REPLICA"]
```

## Good to know

- **Do not delete the work database before the restore is accepted.** `docker compose down -v` removes
  the audit. Without it there is nothing to roll back from.
- **A task that fails stays applied.** It is logged in `apply_failure` and keeps its audit entry. Run
  ROLLBACK again to retry it.
- **The audit is removed last.** A task leaves the audit only after its rollback has been committed on
  the target. If the tool dies in between, the task is still listed and the next ROLLBACK handles it.
- **Cleaning up at the very end.** When the restore is accepted and rollback is no longer wanted,
  `docker compose down -v` removes the work database and the local replica. Nothing is left to clean up
  on the replica.

## If it goes wrong

| Message | Meaning | What to do |
|---|---|---|
| `ROLLBACK changes replica data and is switched off` | `apply.target=REPLICA` without `apply.enabled=true` | Add `--history-loader.apply.enabled=true` |
| `This work schema holds the plan and the audit of an APPLY to REPLICA, which mean nothing on LOCAL` | The APPLY was made to the replica, and you are rolling back the local replica | Add `--history-loader.apply.target=REPLICA --history-loader.apply.enabled=true` |
| `This work schema holds the plan and the audit of an APPLY to LOCAL, which mean nothing on REPLICA` | The APPLY was a trial, and you are rolling back the replica | Leave out `apply.target` |
| `... tasks could not be rolled back and still carry the applied rows` | Some tasks failed, usually on a row lock | Read `apply_failure`, then run ROLLBACK again |

---

Next: [8. Tests](08-tests.md) · Back to the [index](README.md)
