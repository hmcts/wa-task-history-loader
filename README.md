# wa-task-history-loader

Rebuilds task history that the Task Management replica database lost while logical replication was down,
and pushes it back so the reporting tables are correct again.

Everything the tool works out is kept in a work database on your own machine, a throwaway PostgreSQL in
Docker that every step starts and builds for itself. The replica is only read until `APPLY` is run with the replica named as its target and an explicit
switch, and what `APPLY` sends it then is finished rows for its own tables: the tool never creates a schema,
a table or a function there, not even a temporary one. Until both are set, the tool's connections to the
replica are read-only, so the database itself refuses a write.

Left to itself, `APPLY` is a trial: the plan, made from the real replica, is applied to the local replica, a
copy of the replica schema in that same database, so the whole run can be seen end to end before the replica
is touched.

## The problem it solves

Every change to a task on the primary is replicated to the replica's `cft_task_db.tasks`. Triggers there
append a row to `task_history` and rebuild `reportable_task` and `task_assignments`. While replication was
down:

- changes to tasks the replica already had were never sent, so their history has a hole;
- tasks created in that period never reached the replica at all, and the replica has silently skipped
  every later update to them as well, so they are still losing history today.

## Where the rebuilt rows come from

| Evidence | What it gives | How exact |
|---|---|---|
| The task's current row on the primary | The task's last change: action, time, user, full state | Exact |
| `last_reconfiguration_time` on that row | The latest reconfiguration | Exact time |
| App Insights requests `claim`, `unclaim`, `assign`, `complete`, `cancel`, `notes`, `initiation` | That the change happened, when, and (from the `Task Action:` log line) who did it and, for assign, to whom | Time of the request |
| App Insights log lines `Mark task-id` and `Re-configure task-id` | Mark-for-reconfigure and reconfiguration rows | Time of the log line |
| Two rules for what App Insights did not keep | First row of a task with no initiation record, at the task's `created` time; a `Complete` row a minute before a `Terminate` that says "completed" | Estimated time |

App Insights keeps a sample (about 85% of task requests on weekdays, about 50% of warnings), so some rows
cannot be rebuilt. The tool never invents an event to fill such a hole. Evidence it cannot use is written
to `plan_issue` with a reason.

### Times

The timestamp of an App Insights record is the time of the row rebuilt from it. Task Management stamps the
real row a moment after the request arrives or the line is logged; nobody reading a report can tell the
difference, so the tool does not try to estimate it.

The same fact tells a row that needs no rebuilding from one that does. A real row (on the replica, or the
primary's current row) stands for the latest record of its kind in the minute before it
(`history-loader.planning.match-tolerance`), and that record is left out. Reconfiguration log lines within
that time of each other, or of the primary's `last_reconfiguration_time`, are one reconfiguration.

The action name of each row is worked out with the same rules Task Management uses
(`TaskActionAttributesBuilder`), from the task's state at that point in its timeline.

## Steps

One step runs per start: `--history-loader.command=<STEP>`. The command alone decides what runs:
`SNAPSHOT` to `ROLLBACK` are the steps of a restore, and `BACKTEST` is a whole back-test.

| Step | What it does | Changes |
|---|---|---|
| `SNAPSHOT` | Copies the current row of every affected task from the primary | Work database only |
| `EXTRACT` | Loads task requests and log lines from App Insights, in time slices; resumes where it stopped | Work database only |
| `PLAN` | Works out the missing history rows, task by task, reading the replica's history | Work database only |
| `REPORT` | Prints the plan: rows by action and confidence, tasks by outcome, evidence left out | Nothing |
| `BACKTEST` | A whole back-test in one run: rebuilds the tasks of an intact period from the replica's own history, extracts, plans with the real rows hidden, and compares the plan with them | Work database only (its own schema) |
| `APPLY` | Inserts the rows, copies missing or stale task rows, rebuilds report records | The local replica; with `apply.target=REPLICA`, **replica data** |
| `ROLLBACK` | Removes what `APPLY` added and restores the report records | The local replica; with `apply.target=REPLICA`, **replica data** |

### The work database

Every step starts it before it does anything else: Spring Boot runs `docker compose up --wait` on
`docker-compose.yml`, in the directory the tool is run from, and leaves the database running. It is
PostgreSQL 14, as the replica is, on `localhost:5440`, database `task_history_loader`, reachable from this
machine only. The step then builds whatever is missing in it, so the first step on a new machine builds it all
and later ones find it ready:

| Schema | What it holds | Built by |
|---|---|---|
| `task_history_restore` (`history-loader.work-schema`) | Everything a restore works out | `sql/work_schema.sql` |
| `task_history_backtest` (`history-loader.backtest-work-schema`) | The same for `BACKTEST` | `sql/work_schema.sql` |
| `cft_task_db` (and `analytics`) | The [local replica](#the-trial-on-the-local-replica) | Flyway, from the replica's own migrations |

A back-test and a restore sit side by side and never touch each other's work. Everything can be read with
plain SQL before anything is applied:

```bash
docker compose exec work-db psql -U loader task_history_loader
```

Keep it until the restore has been accepted. It holds the audit of what `APPLY` changed and the report
records as they were before, and `ROLLBACK` works from those alone. `docker compose down` stops the
database and keeps the data; `docker compose down -v` throws it away, the local replica with it.

Whole rows of the task tables are stored there as JSON, written by the database they come from and read
back by the replica, so the tool does not depend on the exact columns of either side.

### How `APPLY` pushes the data

For each planned task, in one transaction on the replica:

1. Lock the task's row on the replica. Replication's apply worker takes the same lock before its triggers
   run, so the two never interleave on a task.
2. Read the task's `reportable_task` and `task_assignments` rows, to be kept in the work database (first
   time only).
3. Insert the planned rows into `task_history` with their original timestamps. Columns an event does not
   change are copied from the task's last real history row before the gap, or from the primary's row once
   a reconfiguration has been seen.
4. If the replica never had the task, insert the primary's current row into `tasks`. The replica's own
   triggers then write the final history row and build the report records. If the replica's row is older
   than a change that was lost, update it the same way; columns only the replica has keep their value.
5. Otherwise rebuild the report records with the replica's own `add_reportable_task` and
   `add_task_assignments`. In the default `REPLACE` mode the old records are deleted first, because those
   functions keep the first values they see (first assigned, wait time).

Before the transaction commits, the audit is saved in the work database: every inserted `update_id` in
`applied_row`, the task and its earlier report records in `applied_task`. The two databases cannot commit
together, so the order is chosen to be safe: the audit may list a task the replica did not keep (if the
tool dies between the two commits), which a new `PLAN` or a `ROLLBACK` puts right, but it never misses one
that the replica did keep.

A task that fails is undone on its own and logged in `apply_failure`; the others continue.

`APPLY` talks to the replica about ten times per task, so run it from a machine close to the replica. Over
a slow link, expect a few tasks per second.

## Safety gates

Run them in order. Each is a reason to stop.

1. **Read-only checks.** `SNAPSHOT`, `EXTRACT`, `PLAN`, `REPORT`. Read the report: App Insights coverage,
   rows by confidence, issue counts.
2. **Back-test on an intact period.** `BACKTEST`: same code, its own work schema. It hides real
   history, rebuilds it, and reports per action how many real rows were rebuilt, how far the times are
   off, and how often user, state and assignee match. This is the measured accuracy.
3. **Trial on the local replica.** `APPLY` and `ROLLBACK` as they come, without naming the replica: the
   plan is applied to the [local replica](#the-trial-on-the-local-replica), which is given the replica's own
   rows of each task first. Look at the history and the report records it ends up with.
4. **Production.** `APPLY` with `apply.target=REPLICA`, `apply.enabled=true` and `apply.max-tasks=100`
   first, check, then the rest.

## Running it

Docker must be running, and the tool is run from this directory, where `docker-compose.yml` is.

```bash
./gradlew bootJar
```

Connection settings come from the environment:

| Variable | Meaning |
|---|---|
| `PRIMARY_DB_HOST`, `PRIMARY_DB_PORT`, `PRIMARY_DB_NAME`, `PRIMARY_DB_USERNAME`, `PRIMARY_DB_PASSWORD`, `PRIMARY_DB_OPTIONS` | Primary; only ever read |
| `REPLICA_DB_HOST`, `REPLICA_DB_PORT`, `REPLICA_DB_NAME`, `REPLICA_DB_USERNAME`, `REPLICA_DB_PASSWORD`, `REPLICA_DB_OPTIONS` | Replica; read access to `cft_task_db`, and for `APPLY` and `ROLLBACK` with `apply.target=REPLICA` write access to its tables. No right to create anything is needed |
| `WORK_DB_HOST`, `WORK_DB_PORT`, `WORK_DB_NAME`, `WORK_DB_USERNAME`, `WORK_DB_PASSWORD` | Work database, and with it the local replica. The defaults are those of `docker-compose.yml`, which reads the same variables, so nothing needs setting. For a database not started from `docker-compose.yml`, add `--spring.docker.compose.enabled=false` |
| `APP_INSIGHTS_APP_ID` | Application ID of the App Insights resource holding "WA Task Management" |
| `APP_INSIGHTS_API_KEY` or `APP_INSIGHTS_BEARER_TOKEN` | One of the two. A token: `az account get-access-token --resource https://api.applicationinsights.io --query accessToken -o tsv` |

### Finding the gap

On the replica, the longest silence in recent history:

```sql
select updated as last_before, next_updated as first_after, next_updated - updated as silence
from (select updated, lead(updated) over (order by updated) as next_updated
      from cft_task_db.task_history
      where updated >= now() - interval '21 days') history
order by silence desc nulls last
limit 5;
```

Set `gap-start` ten minutes before `last_before` and `gap-end` ten minutes after `first_after`, both UTC.
The margin matters: Task Management stamps a change before it commits, so a change stamped just before
`last_before` can have been committed after replication stopped. A window that is too wide is harmless,
because a rebuilt row that already exists on the replica is recognised and left out.

### Back-test (gate 2)

```bash
export LOADER_GAP_START=2026-10-26T00:00:00 LOADER_GAP_END=2026-11-01T00:00:00 LOADER_AS_OF=2026-11-03T00:00:00
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=BACKTEST
```

`as-of` is the moment to pretend the primary was read; only `BACKTEST` uses it. Running it again redoes
the snapshot and plan, and the extract resumes where it stopped.

Pick a period that ends before replication first stalled. The result stays in
`task_history_backtest.backtest_result` in the work database. A back-test only reads the replica.

### Restore (gates 1 and 4)

```bash
export LOADER_GAP_START=<last_before> LOADER_GAP_END=<first_after>
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=SNAPSHOT
# wait ten minutes: App Insights needs that long to show the newest records, and EXTRACT refuses earlier
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=EXTRACT
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=PLAN
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=REPORT
```

After review, and after [the trial](#the-trial-on-the-local-replica):

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=APPLY \
  --history-loader.apply.target=REPLICA --history-loader.apply.enabled=true \
  --history-loader.apply.max-tasks=100 \
  --history-loader.apply.replication-slot=<slot of the task subscription, from pg_replication_slots on the primary>
```

Naming the replica is the whole switch-over: the plan, the work schema and every other setting stay as
they were for the trial.

`APPLY` copies task rows to the replica only when that slot is active and has confirmed everything up to
the point where `SNAPSHOT` read the primary. Until then a task missing from the replica might only be
late, and copying it by hand would stop replication on a duplicate key when it arrives.

Then without `max-tasks`. Tasks that changed on the primary after the snapshot are deferred; run
`SNAPSHOT`, `EXTRACT`, `PLAN`, `APPLY` again until `REPORT` shows none. A repeat run adds nothing for tasks
already restored.

To undo:

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=ROLLBACK \
  --history-loader.apply.target=REPLICA --history-loader.apply.enabled=true
```

Rollback removes every history row the tool inserted and puts the report records back. Two things it
does not reverse:

- A task row that was brought up to date stays up to date, together with the exact history row that
  update wrote. Putting a known-stale row back has no value.
- A task that was created on the replica is removed completely, including history that replication has
  written for it since. It goes back to having its updates skipped.

Run `PLAN` again after a rollback. When the restore is accepted and rollback is no longer wanted,
`docker compose down -v` removes the work database and the local replica. Nothing is left to clean up on
the replica.

### The trial on the local replica

The local replica is the `cft_task_db` schema of the work database, built at the start of every step that
finds it missing or behind. Flyway builds it from `src/main/resources/replica-schema`, a copy of the real
replica's migrations, as it builds the real replica, so the tables, the triggers on `tasks` and the report
functions are the replica's own. It starts with no rows, and nothing replicates into it. It needs no settings
of its own: it is reached with those of the work database.

`SNAPSHOT`, `EXTRACT`, `PLAN` and `REPORT` run as always: the plan is made from the real replica. Then:

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=APPLY --history-loader.apply.max-tasks=100
```

`history-loader.apply.target` is `LOCAL` unless it is set, so this changes the local replica and nothing
else. It needs neither `apply.enabled` nor a replication slot, and the tool's connections to the real
replica stay read-only whatever else is set. For each page of a hundred tasks, `APPLY` first copies what
the replica holds for them into the local replica: their `tasks` rows, their history and their report
records, under the same ids, read in one statement. Then it applies the plan there exactly as it would to
the replica, so the local replica ends up holding, for those tasks, what the replica would hold. The rows the
trial writes itself, and those its triggers write, are numbered from 1,000,000,001 up: they sort after every
copied row, as new rows do on the replica, and never take an id the replica has given to a row of a task
copied later.

Look at the result, in the `cft_task_db` schema:

```bash
docker compose exec work-db psql -U loader task_history_loader
```

and undo it, which is a trial of `ROLLBACK` as well:

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=ROLLBACK
```

A work schema serves one target at a time. Its audit holds update ids of the database `APPLY` wrote to;
on the other database those are other rows, and a `ROLLBACK` from them would delete those. So after a
trial, `APPLY` and `ROLLBACK` refuse the replica until the trial has been rolled back and `PLAN` has run
again, and they say so. The switch-over is therefore:

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=ROLLBACK
```

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=PLAN
```

followed by `APPLY` with `apply.target=REPLICA`, as under [Restore](#restore-gates-1-and-4). The second
`PLAN` works from the same snapshot, the same App Insights records and the same replica, so it is the plan
that was tried, apart from what replication has delivered in between.

What the trial does not show: how long `APPLY` takes against the replica over the network, whether the
replica's login may write to its tables, and how `APPLY` shares a task's row lock with replication, since
nothing else writes to the local replica.

To throw the local replica away and keep the work schemas, drop its schemas; the next step builds it again,
empty:

```sql
drop schema cft_task_db, analytics cascade;
```

If a trial was still applied to it, run `ROLLBACK` on the new, empty one to clear the trial's audit.

## Looking at the plan with SQL

In the work database (`docker compose exec work-db psql -U loader task_history_loader`):

```sql
-- what would be inserted for one task
select updated, update_action, updated_by, state, assignee, confidence, rule
from task_history_restore.planned_row where task_id = '<id>' order by updated;

-- tasks whose history start could not be established (candidates for a Camunda lookup)
select task_id, detail from task_history_restore.task_plan where status = 'UNRESOLVED';

-- evidence left out, by reason
select issue, event_kind, count(*) from task_history_restore.plan_issue group by 1, 2 order by 3 desc;

-- the primary's row of one task, as the snapshot read it
select jsonb_pretty(data) from task_history_restore.primary_task where task_id = '<id>';

-- after APPLY: what was changed for one task, and its report record as it was before
select a.applied_at, a.seeded, a.synced, a.reportable_task_before, r.update_id, r.via
from task_history_restore.applied_task a
left join task_history_restore.applied_row r using (task_id)
where a.task_id = '<id>';
```

`confidence` is `EXACT` (from the primary), `OBSERVED` (recorded by App Insights) or `INFERRED` (placed by a
rule; the event is certain, its time or user is an estimate).

## Settings worth knowing

| Property | Default | Meaning |
|---|---|---|
| `history-loader.apply.target` | `LOCAL` | Where `APPLY` and `ROLLBACK` write. `LOCAL` is the trial on the local replica; `REPLICA` is the replica itself and also needs `apply.enabled=true`. |
| `history-loader.apply.rebuild-mode` | `REPLACE` | `REPLACE` rebuilds report records from nothing: correct values, but `task_assignments.assignment_id` and `reportable_task.update_id` change, and fields an older version of the report function left empty (`outcome`, `agent_name`) are filled in. `MERGE` re-runs the report functions over the existing records as the product's own refresh does: ids stay, but values first set from incomplete history (first assigned, wait time, a wrongly timed assignment end) stay too. Decide with whoever consumes these tables. |
| `history-loader.planning.include-warnings` | `true` | Rebuild `AddWarning` rows. They do not affect report records. |
| `history-loader.planning.include-reconfiguration` | `true` | Rebuild `MarkForReconfigure` and reconfiguration `Configure` rows. |
| `history-loader.planning.duplicate-creation-row` | `true` | Write a task's first row twice, as Task Management does. Reports count rows, so this keeps rebuilt tasks consistent with their neighbours. |
| `history-loader.planning.match-tolerance` | `1m` | How long after an App Insights record its history row can have been stamped. See [Times](#times). |
| `history-loader.planning.settle-period` | `15m` | A primary row changed more recently than this is left for the next run, because it may still be on its way to the replica. |
| `history-loader.apply.replication-slot` | none | The primary's slot that feeds the replica's tasks table. Required for `apply.target=REPLICA`, unless `skip-replication-check` is set because the replica in use is a restored copy that nothing replicates into. |
| `history-loader.copy-timeout` | `1h` | How long one COPY that reads task rows from the primary (`SNAPSHOT`) or the replica (back-test) may run. It replaces the server's `statement_timeout`, 60 seconds on the production primary, for that statement alone. `0` means no limit. |
| `history-loader.apply.lock-timeout` | `5s` | How long a statement on the replica waits for a lock, above all a task's row held by replication. After that the task fails, is logged in `apply_failure`, and is picked up by the next `APPLY`. |

## What is not rebuilt

- Events App Insights did not keep and that are not a task's last change: mostly claims and assigns
  (about one in eight), half of the warnings. A completed task whose claim left no record still gets its
  `Complete` and `Terminate` rows, with the right assignee, but no `Claim` row, so its first-assigned
  time is the completion time.
- A `Cancel` row whose user is unknown. The `Terminate` row still reports the task as cancelled.
- The first assignee of an auto-assigned task that was reassigned before any exact row. Such tasks are
  left alone and listed as `UNRESOLVED`.
- Attribute values (priority, due date, work type and so on) as they stood between two reconfigurations
  inside the gap. Rebuilt rows carry the values from before the gap or from the primary's current row.
- A task that was first assigned by a reconfiguration, not at creation, is treated as auto-assigned at
  creation, because the primary only records that auto-assignment happened.
- When a claim or unclaim left no record, rebuilt rows between it and the next exact row (warnings,
  reconfigurations) carry the state and assignee from before it. The task's last row is exact, so its
  report record ends with the right values.

## Reading the back-test

Rebuilt and real rows are paired per task and action in time order. If one event of a repeated action is
missing (the second of three claims, say), the later pairs of that action on that task shift by one, which
overstates their time error and user mismatches. Read the figures for repeated actions as a worst case.

## Tests

```bash
./gradlew check
```

runs checkstyle, the unit tests and the integration tests. The integration tests start two containers of
their own in Docker; they never use the database of `docker-compose.yml`. One is PostgreSQL 14 with the real
replica schema, built by the same Flyway code as the local replica: `src/main/resources/replica-schema` is a
copy of `src/main/resources/dbreplica/migration` from wa-task-management-api (commit 8ca68f4e); refresh the
copy when that schema changes, and the next step brings the local replica up to date. The other is the work
database, on the image `docker-compose.yml` starts, holding the local replica as an operator's does. Being a
separate server, it proves that no step expects a work table on the replica, and one test compares every
schema, table, function and type of the replica before and after a whole restore and rollback. A trial is
planned from the replica and applied to the local replica, and the test compares every row of the replica
before and after.

## Project layout

Created from [hmcts/spring-boot-template](https://github.com/hmcts/spring-boot-template). The web layer was
removed: this is a command-line job (`spring.main.web-application-type: none`). The `charts`,
`infrastructure`, `Dockerfile` and Jenkins files are the template's and are not configured for this job.
`docker-compose.yml` is the one database on your machine: the work schemas and the local replica.

| Package | Role |
|---|---|
| `snapshot` | `SNAPSHOT`: the queries that read task rows from the primary |
| `telemetry` | `EXTRACT`: App Insights client, queries, slicing |
| `plan` | `PLAN`: the timeline walk (`HistoryPlanner`), Task Management's action rules, calibration |
| `apply` | `APPLY` and `ROLLBACK`. `ReplicaWriter` holds every statement that changes the replica; `TaskRestorer` runs one task in one replica transaction and keeps the audit; `ApplyRepository` is the work database's side; `LocalReplicaCopier` gives the local replica the replica's rows of the tasks a trial is about to apply |
| `report` | `REPORT` and `BACKTEST` |
| `schema` | The work database: its tables (`sql/work_schema.sql`), the local replica's schema (`ReplicaSchema`, from `replica-schema`) and the `COPY` that brings rows into work tables |
