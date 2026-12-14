# Task history loader: manuals

One manual per operation. Each one explains in plain words what the operation does, shows its workflow
as a diagram, lists the environment variables it needs, and gives the Gradle command to run it.

| # | Manual | Read it when |
|---|---|---|
| 0 | [Setup](00-setup.md) | Before anything else: build, environment variables, the gap dates, the work database |
| 1 | [SNAPSHOT](01-snapshot.md) | You start a restore |
| 2 | [EXTRACT](02-extract.md) | Ten minutes after SNAPSHOT |
| 3 | [PLAN](03-plan.md) | After EXTRACT has finished |
| 4 | [REPORT](04-report.md) | After PLAN, and whenever you want to see where things stand |
| 5 | [BACKTEST](05-backtest.md) | Before the first APPLY, to measure how accurate the rebuild is |
| 6 | [APPLY](06-apply.md) | First as a trial on your machine, then on the real replica |
| 7 | [ROLLBACK](07-rollback.md) | After every trial, and when an APPLY must be undone |
| 8 | [Tests](08-tests.md) | You changed the code |
| 9 | [Verify by hand](09-verify-by-hand.md) | You have run the operations and want to check the result yourself, task by task |
| 10 | [CHECK](10-check.md) | You want to know how many tasks the replica shows in the wrong state, before a restore and after a trial |

## The idea in one minute

The replica database keeps a diary of every task: the table `task_history`. Every change to a task on
the primary is copied to the replica, and the replica adds a line to the diary. For a few days that
copying was down. This period is called **the gap**. The diary has missing lines for it, and the
reports built from the diary are wrong.

This tool writes the missing lines back. It has two sources:

- **The primary**, which knows how each task looks today. That gives the task's last change, exactly.
- **App Insights**, which recorded the requests users made in between. That gives the changes before
  the last one, as far as App Insights kept them.

Each operation is one small job:

| Operation | In plain words | Changes |
|---|---|---|
| **SNAPSHOT** | Take a photo of every affected task as it is on the primary today | Your machine only |
| **EXTRACT** | Collect the App Insights records of what happened to tasks | Your machine only |
| **PLAN** | Work out the missing diary lines, task by task | Your machine only |
| **REPORT** | Print a summary of the plan | Nothing |
| **BACKTEST** | Check the method on an older period where the right answer is known | Your machine only |
| **APPLY** | Write the lines: first into a copy on your machine, then into the replica | A local copy, or **the replica** |
| **ROLLBACK** | Take the lines out again | A local copy, or **the replica** |
| **CHECK** | Count the tasks whose state on the replica is not the primary's | Your machine only |

The replica is only read until you run APPLY or ROLLBACK with two explicit switches. Until then the
database itself refuses any write from the tool.

## The whole workflow

Run the operations in this order. Each diamond is a point to stop and think.

```mermaid
flowchart TD
    S0["0. Setup"] --> S1["1. SNAPSHOT"]
    S1 --> W["Wait 10 minutes"]
    W --> S2["2. EXTRACT"]
    S2 --> S3["3. PLAN"]
    S3 --> S4["4. REPORT"]
    S4 --> Q1{"Gate 1<br/>Does the report look right?"}
    Q1 -- "no" --> FIX["Check the gap dates and settings"]
    FIX --> S1
    Q1 -- "yes" --> S5["5. BACKTEST"]
    S5 --> Q2{"Gate 2<br/>Is the accuracy good enough?"}
    Q2 -- "no" --> STOP["Stop and discuss"]
    Q2 -- "yes" --> T1["6. APPLY as a trial<br/>writes to the local replica"]
    T1 --> Q3{"Gate 3<br/>Does the local result look right?"}
    Q3 -- "no" --> STOP
    Q3 -- "yes" --> T2["7. ROLLBACK the trial"]
    T2 --> T3["3. PLAN again"]
    T3 --> R1["6. APPLY to the replica<br/>first 100 tasks"]
    R1 --> Q4{"Gate 4<br/>Are those 100 right?"}
    Q4 -- "no" --> RB["7. ROLLBACK on the replica"]
    Q4 -- "yes" --> R2["6. APPLY to the replica<br/>all tasks"]
    R2 --> R3["4. REPORT"]
    R3 --> Q5{"DEFERRED tasks left?"}
    Q5 -- "yes" --> S1
    Q5 -- "no" --> DONE["Restore accepted<br/>docker compose down -v"]
```

The same as commands, for the first pass:

```bash
./gradlew bootRun --args='--history-loader.command=SNAPSHOT'
```

```bash
./gradlew bootRun --args='--history-loader.command=EXTRACT'
```

```bash
./gradlew bootRun --args='--history-loader.command=PLAN'
```

```bash
./gradlew bootRun --args='--history-loader.command=REPORT'
```

```bash
./gradlew bootRun --args='--history-loader.command=BACKTEST --history-loader.gap-start=2026-10-26T00:00:00 --history-loader.gap-end=2026-11-01T00:00:00 --history-loader.as-of=2026-11-03T00:00:00'
```

```bash
./gradlew bootRun --args='--history-loader.command=APPLY --history-loader.apply.max-tasks=100'
```

```bash
./gradlew bootRun --args='--history-loader.command=ROLLBACK'
```

```bash
./gradlew bootRun --args='--history-loader.command=PLAN'
```

```bash
./gradlew bootRun --args='--history-loader.command=APPLY --history-loader.apply.real-replica=true --history-loader.apply.max-tasks=100'
```

Run them from the `wa-task-history-loader` folder, with Docker running. Wait ten minutes between
SNAPSHOT and EXTRACT.

[CHECK](10-check.md) is not a step of this chain. Run it before a restore to count the tasks that are
not in sync, and again after the trial APPLY, with `check.local-replica=true`, to see whether they are
in sync now:

```bash
./gradlew bootRun --args='--history-loader.command=CHECK'
```

```bash
./gradlew bootRun --args='--history-loader.command=CHECK --history-loader.check.local-replica=true'
```

## Who talks to what

```mermaid
flowchart LR
    subgraph prod["Production"]
        P[("Primary DB")]
        R[("Replica DB")]
        AI["App Insights"]
    end
    subgraph mine["Your machine"]
        L["The loader"]
        subgraph wdb["Work database in Docker"]
            WS["Work schemas<br/>snapshot, events, plan, audit"]
            LC["Local replica<br/>copy of the replica's tables"]
        end
    end
    P -- "SNAPSHOT reads" --> L
    AI -- "EXTRACT reads" --> L
    R -- "PLAN and BACKTEST read" --> L
    L -- "every operation" --> WS
    L -- "APPLY and ROLLBACK, trial" --> LC
    L -. "APPLY and ROLLBACK<br/>only with real-replica=true" .-> R
```

The dotted arrow is the only way anything reaches the replica.

## What each operation touches

| Operation | Primary DB | Replica DB | App Insights | Work database |
|---|---|---|---|---|
| SNAPSHOT | read | | | write |
| EXTRACT | | | read | write |
| PLAN | | read | | write |
| REPORT | | | | read |
| BACKTEST | | read | read | write, own schema |
| APPLY, trial | read | read | | write, with the local replica |
| APPLY, replica | read | **write** | | write |
| ROLLBACK, trial | | | | write, with the local replica |
| ROLLBACK, replica | | **write** | | write |
| CHECK | read | read | | write |
| CHECK, after a trial | read | read | | write, reads the local replica |

An empty cell means the operation does not connect to that system, so its variables are not needed.

## Environment variables at a glance

The full list with defaults is in [Setup](00-setup.md#environment-variables).

| Group | Variables | Used by |
|---|---|---|
| Primary | `PRIMARY_DB_HOST`, `PRIMARY_DB_PORT`, `PRIMARY_DB_NAME`, `PRIMARY_DB_USERNAME`, `PRIMARY_DB_PASSWORD`, `PRIMARY_DB_OPTIONS` | SNAPSHOT, APPLY, CHECK |
| Replica | `REPLICA_DB_HOST`, `REPLICA_DB_PORT`, `REPLICA_DB_NAME`, `REPLICA_DB_USERNAME`, `REPLICA_DB_PASSWORD`, `REPLICA_DB_OPTIONS` | PLAN, BACKTEST, APPLY, ROLLBACK on the replica, CHECK |
| App Insights | `APP_INSIGHTS_APP_ID`, and `APP_INSIGHTS_API_KEY` or `APP_INSIGHTS_BEARER_TOKEN` | EXTRACT, BACKTEST |
| Work database | `WORK_DB_HOST`, `WORK_DB_PORT`, `WORK_DB_NAME`, `WORK_DB_USERNAME`, `WORK_DB_PASSWORD` | All. The defaults work |
| Behaviour | `LOADER_COMMAND`, `LOADER_AS_OF`, `LOADER_WORK_SCHEMA`, `LOADER_BACKTEST_WORK_SCHEMA`, `LOADER_COPY_TIMEOUT`, `LOADER_APPLY_REAL_REPLICA`, `LOADER_APPLY_MAX_TASKS`, `LOADER_APPLY_WORKERS`, `LOADER_CHECK_LOCAL_REPLICA` | See each manual |

The gap dates have no environment variable. They are set in `application.yaml` or on the command line,
see [The gap dates](00-setup.md#the-gap-dates).

## Words used in these manuals

| Word | Meaning |
|---|---|
| **Primary** | The Task Management database the application writes to. The tool only ever reads it |
| **Replica** | The copy of the primary used for reporting. It holds `task_history` and the report tables. This is what gets repaired |
| **The gap** | The period in which the replica received no changes |
| **gap-start**, **gap-end** | The two times that mark the gap, in UTC |
| **as-of** | The moment SNAPSHOT read the primary. Everything is planned up to this moment |
| **App Insights** | Azure's log and request store. It kept a sample of the requests made to Task Management |
| **Work database** | A small PostgreSQL in Docker on your machine. All working data lives here, never on the replica |
| **Work schema** | The part of the work database one restore uses. Default `task_history_restore` |
| **Local replica** | A copy of the replica's tables in the work database, where a trial APPLY writes |
| **Trial** | An APPLY or ROLLBACK that writes to the local replica and only reads the real one |
| **Report records** | The rows in `reportable_task` and `task_assignments`, which the replica computes from a task's history |
| **Audit** | The record of what APPLY changed, kept in the work database. ROLLBACK works from it |
| **Operation** | One job of the tool. The code and the settings call it a command |

## About these manuals

- The diagrams are written in Mermaid. GitHub shows them as pictures. IntelliJ shows them once the
  Mermaid extension of its Markdown plugin is installed.
- All times are UTC.
- Numbers in the sample outputs are invented examples.
- The main [README](../README.md) of the project explains the design and its limits in more depth.
