# 1. SNAPSHOT

**In one sentence:** copy the current row of every task the gap may have affected from the primary to
your machine, and write down the exact moment you did it.

## Why it exists

The primary still knows how each task looks today. That row is the exact record of the task's last
change, and the list of rows is the to-do list for every later operation. SNAPSHOT takes a photo of it
so that the planning happens on your machine, without loading the primary again.

| At a glance | |
|---|---|
| Reads | The primary (`cft_task_db.tasks`) |
| Writes | The work database only: `primary_task` and `setting` |
| Changes on the replica | None |
| Safe to run again | Yes. It replaces the previous snapshot |

## Workflow

```mermaid
sequenceDiagram
    actor You
    participant L as Loader
    participant P as Primary DB (read only)
    participant W as Work DB (Docker)

    You->>L: run SNAPSHOT
    L->>W: start the database, create missing schemas
    L->>P: what time is it, in UTC?
    P-->>L: the as-of time
    L->>P: COPY the tasks the gap may have affected
    P-->>L: task rows as JSON, streamed one by one
    L->>W: replace primary_task with these rows
    L->>P: where does your write-ahead log stand?
    P-->>L: the log position
    L->>W: save as_of and snapshot_lsn in setting
    L-->>You: Copied N task rows from the primary
```

## Which tasks are copied

A task is copied when it changed at or after the gap started **and** was created before the gap ended.

```sql
select t.task_id, to_jsonb(t)
from cft_task_db.tasks t
where t.last_updated_timestamp >= '<gap-start>'
  and t.created < '<gap-end>'
```

| Task | Copied? | Why |
|---|---|---|
| Last changed before the gap | No | The replica already has all of its history |
| Changed during the gap | Yes | That change was never sent |
| Created during the gap | Yes | The replica never received the task at all |
| Created after the gap | No | It was replicated normally |

The whole row is stored as JSON, so the tool does not depend on the exact columns of the tasks table.

## Before you start

- [Setup](00-setup.md) is done and Docker is running.
- The gap dates are right, see [The gap dates](00-setup.md#the-gap-dates).

## Environment variables

| Variable | Needed | Meaning |
|---|---|---|
| `PRIMARY_DB_HOST`, `PRIMARY_DB_PORT`, `PRIMARY_DB_NAME` | Yes | Where the primary is |
| `PRIMARY_DB_USERNAME`, `PRIMARY_DB_PASSWORD` | Yes | Login with read access to `cft_task_db.tasks` |
| `PRIMARY_DB_OPTIONS` | If the server needs it | For example `?sslmode=require` |
| `LOADER_COPY_TIMEOUT` | Optional, default `1h` | How long the copy may run |
| `WORK_DB_*` | Optional | Defaults match `docker-compose.yml` |

The replica and App Insights are not contacted, so their variables are not needed here.

## Run it

```bash
./gradlew bootRun --args='--history-loader.command=SNAPSHOT'
```

With the jar:

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=SNAPSHOT
```

With other gap dates for this run:

```bash
./gradlew bootRun --args='--history-loader.command=SNAPSHOT --history-loader.gap-start=2026-11-04T11:38:00 --history-loader.gap-end=2026-11-09T21:46:00'
```

## What you should see

The numbers are examples.

```text
Running SNAPSHOT in work schema task_history_restore
Work schema task_history_restore is ready
Copied 48213 task rows from the primary, read at 2026-11-16T10:15:02.418377
Finished SNAPSHOT
```

Write down the `read at` time. EXTRACT may only run ten minutes after it.

## Check the result

Open a SQL prompt in the work database:

```bash
docker compose exec work-db psql -U loader task_history_loader
```

```sql
-- how many tasks were copied
select count(*) from task_history_restore.primary_task;

-- when the primary was read, and where its log stood
select name, value from task_history_restore.setting;

-- the primary's row of one task, as the snapshot read it
select jsonb_pretty(data) from task_history_restore.primary_task where task_id = '<id>';
```

## Good to know

- **The copy is all or nothing.** The old snapshot is replaced inside one transaction. If the copy
  fails halfway, the previous snapshot and its as-of time stay as they were.
- **The primary cannot be changed by mistake.** The tool's connections to the primary are read-only at
  the database level, so the database itself refuses a write.
- **The server's own timeout does not apply.** The production primary stops statements after 60
  seconds. For this one copy the tool replaces that limit with `LOADER_COPY_TIMEOUT`.
- **Running it again moves the as-of time forward.** Run EXTRACT and PLAN again afterwards, so they
  cover the same period.

## If it goes wrong

| Message | Meaning | What to do |
|---|---|---|
| `history-loader.gap-start is required` | No gap start is set | Set it in `application.yaml` or pass `--history-loader.gap-start=...` |
| `history-loader.gap-end (...) must be after history-loader.gap-start (...)` | The two dates are the wrong way round | Correct the dates |
| `The work database cannot be reached` | Docker is not running, or port 5440 is blocked | Start Docker and run again |
| `canceling statement due to statement timeout` | The copy took longer than the copy timeout | Run again with a larger `LOADER_COPY_TIMEOUT`, for example `2h` |
| A connection error that names the primary's host | The primary cannot be reached | Check VPN, host, port, user and password in `PRIMARY_DB_*` |

---

Next: wait ten minutes, then [2. EXTRACT](02-extract.md) · Back to the [index](README.md)
