# 0. Setup: build, environment variables, work database

Do this once before the first operation. Every other manual assumes it is done.

## What you need

| Thing | Why |
|---|---|
| Java 21 | The build asks for a Java 21 toolchain |
| Docker, running | Every operation starts a small PostgreSQL in Docker (the work database) |
| A terminal opened in the `wa-task-history-loader` folder | The tool looks for `docker-compose.yml` in the folder it is started from |
| Network access to the primary, the replica and App Insights | Only the operations that use them need it, see the table in [README](README.md#what-each-operation-touches) |

## Build

```bash
./gradlew bootJar
```

This produces `build/libs/wa-task-history-loader.jar`. You only need the jar if you prefer `java -jar`.
With `./gradlew bootRun` there is nothing to build first: Gradle compiles what changed and starts the tool.

## How every operation is started

One start of the tool runs exactly one operation. You name it with `--history-loader.command`.

```bash
./gradlew bootRun --args='--history-loader.command=SNAPSHOT'
```

Everything inside `--args='...'` is passed to the tool. Several settings are separated by spaces:

```bash
./gradlew bootRun --args='--history-loader.command=APPLY --history-loader.apply.max-tasks=100'
```

The same with the jar:

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=APPLY --history-loader.apply.max-tasks=100
```

The command can also come from an environment variable:

```bash
LOADER_COMMAND=SNAPSHOT ./gradlew bootRun
```

Started without a command, the tool does nothing and says so.

Two things to know about `bootRun`:

- When an operation stops with an error, Gradle ends with `BUILD FAILED`. That is only Gradle reporting
  that the tool exited with an error. The real reason is the Java error message a few lines above it.
- `bootRun` always uses the current `application.yaml`. The jar contains the file as it was when the jar
  was built, so build again after changing it.

## What happens at every start

```mermaid
flowchart TD
    A["You start one operation"] --> B["Spring Boot runs<br/>docker compose up --wait"]
    B --> C{"Work database<br/>running?"}
    C -- "no" --> D["Docker starts PostgreSQL 14<br/>on localhost:5440"]
    C -- "yes" --> E
    D --> E["Create the work schema<br/>if it is missing"]
    E --> F["Build or update the local replica<br/>schema cft_task_db, with Flyway"]
    F --> G["Run the one operation you asked for"]
    G --> H["Tool exits<br/>the database keeps running"]
```

You never start the database by hand. The first operation on a new machine builds everything, later ones
find it ready.

## Environment variables

Set them in the terminal you run the tool from. Do not put passwords in a file that is committed.

```bash
# Primary database: only ever read
export PRIMARY_DB_HOST=<primary host>
export PRIMARY_DB_PORT=5432
export PRIMARY_DB_NAME=cft_task_db
export PRIMARY_DB_USERNAME=<user>
export PRIMARY_DB_PASSWORD=<password>
export PRIMARY_DB_OPTIONS='?sslmode=require'

# Replica database: read, and written only by APPLY / ROLLBACK with target REPLICA
export REPLICA_DB_HOST=<replica host>
export REPLICA_DB_PORT=5432
export REPLICA_DB_NAME=cft_task_db
export REPLICA_DB_USERNAME=<user>
export REPLICA_DB_PASSWORD=<password>
export REPLICA_DB_OPTIONS='?sslmode=require'

# App Insights: the application id and ONE of api key / bearer token
export APP_INSIGHTS_APP_ID=<application id>
export APP_INSIGHTS_BEARER_TOKEN="$(az account get-access-token --resource https://api.applicationinsights.io --query accessToken -o tsv)"
```

### Connections

| Variable | Default | Meaning |
|---|---|---|
| `PRIMARY_DB_HOST` | `localhost` | Host of the primary |
| `PRIMARY_DB_PORT` | `5432` | Port of the primary |
| `PRIMARY_DB_NAME` | `cft_task_db` | Database name on the primary |
| `PRIMARY_DB_USERNAME` | empty | Login. Read access to `cft_task_db.tasks` is enough |
| `PRIMARY_DB_PASSWORD` | empty | Password |
| `PRIMARY_DB_OPTIONS` | empty | Text added to the end of the JDBC URL, for example `?sslmode=require` |
| `REPLICA_DB_HOST` | `localhost` | Host of the replica |
| `REPLICA_DB_PORT` | `5432` | Port of the replica |
| `REPLICA_DB_NAME` | `cft_task_db` | Database name on the replica |
| `REPLICA_DB_USERNAME` | empty | Login. Read access to `cft_task_db`. Write access to its tables only for APPLY / ROLLBACK on the replica. It never needs the right to create anything |
| `REPLICA_DB_PASSWORD` | empty | Password |
| `REPLICA_DB_OPTIONS` | empty | Text added to the end of the JDBC URL |
| `WORK_DB_HOST` | `localhost` | Host of the work database |
| `WORK_DB_PORT` | `5440` | Port of the work database. `docker-compose.yml` reads the same variable |
| `WORK_DB_NAME` | `task_history_loader` | Database name. `docker-compose.yml` reads the same variable |
| `WORK_DB_USERNAME` | `loader` | Login. `docker-compose.yml` reads the same variable |
| `WORK_DB_PASSWORD` | `loader` | Password. `docker-compose.yml` reads the same variable |
| `APP_INSIGHTS_APP_ID` | empty | Application ID of the App Insights resource that holds "WA Task Management" |
| `APP_INSIGHTS_API_KEY` | empty | API key. Used when both key and token are set |
| `APP_INSIGHTS_BEARER_TOKEN` | empty | Azure access token, as an alternative to the key |

The work database variables have working defaults. Leave them alone unless port 5440 is taken.

### Behaviour

| Variable | Default | Same as setting | Meaning |
|---|---|---|---|
| `LOADER_COMMAND` | `NONE` | `history-loader.command` | The operation to run |
| `LOADER_AS_OF` | empty | `history-loader.as-of` | BACKTEST only: the moment to pretend the primary was read |
| `LOADER_WORK_SCHEMA` | `task_history_restore` | `history-loader.work-schema` | Schema that holds the work tables of a restore |
| `LOADER_BACKTEST_WORK_SCHEMA` | `task_history_backtest` | `history-loader.backtest-work-schema` | Schema that holds the work tables of a back-test |
| `LOADER_COPY_TIMEOUT` | `1h` | `history-loader.copy-timeout` | How long one big read from the primary or replica may run. `0` means no limit |
| `LOADER_APPLY_TARGET` | `LOCAL` | `history-loader.apply.target` | Where APPLY and ROLLBACK write: `LOCAL` (trial) or `REPLICA` |
| `LOADER_APPLY_ENABLED` | `false` | `history-loader.apply.enabled` | Must be `true` before the replica is changed |
| `LOADER_REBUILD_MODE` | `REPLACE` | `history-loader.apply.rebuild-mode` | How report records are rebuilt: `REPLACE` or `MERGE`, see [APPLY](06-apply.md#rebuild-mode) |
| `LOADER_APPLY_MAX_TASKS` | `0` | `history-loader.apply.max-tasks` | Stop APPLY after this many tasks. `0` means all |

> **Tip.** Give the two dangerous switches, `apply.target` and `apply.enabled`, on the command line of
> the one run that needs them. An `export LOADER_APPLY_ENABLED=true` stays in the terminal and applies
> to every later run.

### Settings that have no environment variable

Pass these inside `--args='...'` when you need them.

| Setting | Default | Meaning |
|---|---|---|
| `history-loader.gap-start` | written in `application.yaml` | Time of the last change the replica received before replication stopped (UTC) |
| `history-loader.gap-end` | written in `application.yaml` | Time from which the replica receives changes again (UTC) |
| `history-loader.apply.replication-slot` | none | Name of the primary's replication slot that feeds the replica. Needed by APPLY on the replica |
| `history-loader.apply.skip-replication-check` | `false` | Only for a rehearsal on a restored copy that nothing replicates into |
| `history-loader.apply.lock-timeout` | `5s` | How long APPLY waits for a task's row lock before that task fails |
| `history-loader.planning.batch-size` | `2000` | Tasks planned per batch |
| `history-loader.planning.match-tolerance` | `1m` | How long after an App Insights record its history row can have been stamped |
| `history-loader.planning.settle-period` | `15m` | A task changed more recently than this is left for the next run |
| `history-loader.planning.include-warnings` | `true` | Rebuild `AddWarning` rows |
| `history-loader.planning.include-reconfiguration` | `true` | Rebuild `MarkForReconfigure` and reconfiguration rows |
| `history-loader.planning.duplicate-creation-row` | `true` | Write a task's first row twice, as Task Management does |
| `history-loader.calibration.lookback` | `7d` | How far before the gap PLAN looks to learn Task Management's system user id |
| `azure.application-insights.chunk` | `1h` | Length of one App Insights time slice |
| `azure.application-insights.max-rows-per-query` | `400000` | A slice that returns this many rows is split in two |
| `azure.application-insights.ingestion-delay` | `10m` | EXTRACT refuses a window that ends more recently than this |
| `spring.docker.compose.enabled` | `true` | Set to `false` when the work database is not the one of `docker-compose.yml` |

## The gap dates

The gap is the period in which the replica received nothing.

```
   replica receives changes        replica receives nothing        replica receives changes
 ------------------------------|--------------------------------|------------------------------>  time
                           gap-start                         gap-end
```

**Where the dates are set.** `history-loader.gap-start` and `history-loader.gap-end` are written directly
in [`src/main/resources/application.yaml`](../src/main/resources/application.yaml). At the time of writing
they are `2026-11-04T11:48:48` and `2026-11-09T21:35:51`, both UTC.

There is no environment variable for them. The main README still shows `LOADER_GAP_START` and
`LOADER_GAP_END`, but this version of `application.yaml` does not read those names.

To use other dates for one run, pass them on the command line. The command line always wins over the file:

```bash
./gradlew bootRun --args='--history-loader.command=SNAPSHOT --history-loader.gap-start=2026-11-04T11:38:00 --history-loader.gap-end=2026-11-09T21:46:00'
```

Use the same dates for SNAPSHOT, EXTRACT and PLAN of one restore.

**How to find the gap.** Run this on the replica. It lists the longest silences in recent history:

```sql
select updated as last_before, next_updated as first_after, next_updated - updated as silence
from (select updated, lead(updated) over (order by updated) as next_updated
      from cft_task_db.task_history
      where updated >= now() - interval '21 days') history
order by silence desc nulls last
limit 5;
```

Set `gap-start` ten minutes before `last_before` and `gap-end` ten minutes after `first_after`. A window
that is a little too wide does no harm: a rebuilt row that already exists on the replica is recognised and
left out.

## The work database

Everything the tool works out is stored on your machine, never on the replica.

```mermaid
flowchart LR
    subgraph docker["Docker on your machine: database task_history_loader, port 5440"]
        direction TB
        R["Schema task_history_restore<br/>snapshot, App Insights events,<br/>plan, audit of APPLY"]
        B["Schema task_history_backtest<br/>the same tables, for BACKTEST"]
        L["Schema cft_task_db<br/>the local replica<br/>where a trial APPLY writes"]
    end
```

| Command | What it does |
|---|---|
| `docker compose ps` | Shows whether the work database is running |
| `docker compose exec work-db psql -U loader task_history_loader` | Opens a SQL prompt in it |
| `docker compose down` | Stops it. The data stays |
| `docker compose down -v` | Deletes it, with the local replica and the audit |

> **Keep the work database until the restore is accepted.** ROLLBACK works only from the audit stored
> there. After `docker compose down -v` there is nothing left to roll back from.

The tables you will look at most:

| Table | Filled by | Holds |
|---|---|---|
| `setting` | SNAPSHOT, APPLY | Small facts: `as_of`, `snapshot_lsn`, `apply_target` |
| `primary_task` | SNAPSHOT | The primary's row of every affected task, as JSON |
| `telemetry_chunk` | EXTRACT | Which App Insights time slices are already loaded |
| `telemetry_event` | EXTRACT | One row per task request or log line found |
| `task_plan` | PLAN | What was decided for each task |
| `planned_row` | PLAN | The history rows to insert |
| `plan_issue` | PLAN | Evidence that could not be used, with the reason |
| `applied_task`, `applied_row` | APPLY | The audit: what was changed, and the report records as they were before |
| `apply_failure` | APPLY, ROLLBACK | Tasks that failed, with the reason |
| `real_history`, `backtest_result` | BACKTEST | The real rows of the tested period and how the rebuild compares |

---

Next: [1. SNAPSHOT](01-snapshot.md) · Back to the [index](README.md)
