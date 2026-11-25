# 4. REPORT

**In one sentence:** print a summary of the plan, and of what has been applied so far, so you can decide
whether to go on.

## Why it exists

The plan can hold thousands of rows. REPORT turns it into five short tables you can read in a minute.
It is the first safety gate: read it before any APPLY.

| At a glance | |
|---|---|
| Reads | The work database only |
| Writes | Nothing |
| Changes on the replica | None. The replica is not even contacted |
| Safe to run again | Yes, as often as you like |

## Workflow

```mermaid
flowchart LR
    W[("Work database")] --> R["REPORT"]
    R --> A["1. App Insights records loaded"]
    R --> B["2. Tasks by plan outcome"]
    R --> C["3. History rows to insert"]
    R --> D["4. Evidence left out"]
    R --> E["5. Applied so far"]
    A --> Y{"You decide:<br/>go on, or fix and plan again?"}
    B --> Y
    C --> Y
    D --> Y
    E --> Y
```

## Before you start

- [PLAN](03-plan.md) has run. Without a plan, tables 2 to 4 are empty and print `(none)`.

## Environment variables

None are required. Only the work database is used, and its defaults match `docker-compose.yml`.

| Variable | Needed | Meaning |
|---|---|---|
| `WORK_DB_*` | Optional | Only if the work database is not the default one |
| `LOADER_WORK_SCHEMA` | Optional | Only if the restore uses another work schema |

## Run it

```bash
./gradlew bootRun --args='--history-loader.command=REPORT'
```

With the jar:

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=REPORT
```

## How to read the output

Each table starts with a `== title ==` line, followed by one line per row. The numbers below are
examples.

### 1. App Insights records loaded

```text
== App Insights records loaded (stored is what App Insights kept of the estimated real number) ==
{kind=CLAIM, stored=30112, estimated_real=35420, stored_percent=85.0}
{kind=WARNING, stored=5210, estimated_real=10400, stored_percent=50.1}
```

| Column | Meaning |
|---|---|
| `stored` | Records found in App Insights |
| `estimated_real` | How many really happened, by App Insights' own estimate |
| `stored_percent` | The share that was kept. The rest cannot be rebuilt |

**Look for:** a kind with a much lower percentage than expected, or a kind that is missing. That
usually means EXTRACT did not finish.

### 2. Tasks by plan outcome

```text
== Tasks by plan outcome (detail says why a task was left out) ==
{status=NOTHING_TO_DO, on_replica=true, detail=null, tasks=43790, rows=0}
{status=PLANNED, on_replica=false, detail=null, tasks=1630, rows=4102}
{status=PLANNED, on_replica=true, detail=null, tasks=2580, rows=5219}
{status=UNRESOLVED, on_replica=false, detail=auto-assignee-unknown, tasks=95, rows=0}
```

| Column | Meaning |
|---|---|
| `status` | The outcome, see [What a task can end up as](03-plan.md#what-a-task-can-end-up-as) |
| `on_replica` | `true`: the replica has the task. `false`: the replica never received it |
| `detail` | Why a task is `UNRESOLVED` or `DEFERRED`, see [the reasons](03-plan.md#what-a-task-can-end-up-as). `null` for the other outcomes |
| `tasks`, `rows` | How many tasks, and how many history rows are planned for them |

**Look for:** `DEFERRED` tasks appear only after APPLY: the primary changed them after the snapshot, so
another SNAPSHOT, EXTRACT, PLAN, APPLY round is needed.
`UNRESOLVED` tasks are left alone by APPLY.

A task with `on_replica=false` gets its row created on the replica by APPLY. For a task the replica has,
APPLY decides when it runs whether the row there is behind and must be brought up to date.

### 3. History rows to insert, by action and how they were established

```text
== History rows to insert, by action and how they were established ==
{update_action=Claim, confidence=OBSERVED, rule=claim-request, rows=2103}
{update_action=Complete, confidence=INFERRED, rule=complete-before-terminate, rows=311}
{update_action=Terminate, confidence=EXACT, rule=primary-current-row, rows=1870}
```

| `confidence` | Meaning |
|---|---|
| `EXACT` | Taken from the primary. Time, user and state are the real ones |
| `OBSERVED` | Recorded by App Insights. The time is that of the request or log line |
| `INFERRED` | Placed by a rule. The event is certain, its time or user is an estimate |

| `rule` | The row comes from |
|---|---|
| `primary-current-row` | The primary's row of the task as it is today |
| `creation-row-pair` | The second copy of a new task's first row, as Task Management writes it |
| `primary-last-reconfiguration-time` | The reconfiguration time stored on the primary's row |
| `initiation-request` | The task's first row, timed by the initiation request |
| `task-created-time` | The task's first row, timed by the task's `created` time because no initiation request was kept |
| `claim-request`, `unclaim-request`, `assign-request`, `complete-request`, `cancel-request` | The request of that name, with the user from its log line |
| `claim-user-from-next-row` | A claim whose user was not recorded, taken from the next exact row |
| `unclaim-user-assumed-assignee` | An unclaim whose user was not recorded, assumed to be the assignee |
| `complete-user-assumed-assignee` | A completion whose user was not recorded, assumed to be the assignee |
| `complete-before-terminate` | A `Complete` row placed one minute before a `Terminate` that says "completed" |
| `notes-request` | An `AddWarning` row from a notes request |
| `mark-log-line`, `reconfigure-log-line` | `MarkForReconfigure` and reconfiguration rows from log lines |

**Look for:** the share of `INFERRED` rows. These are the estimates.

### 4. Evidence left out

```text
== Evidence left out ==
{issue=event-after-task-closed, event_kind=CLAIM, occurrences=412, tasks=398}
{issue=assign-without-user, event_kind=ASSIGN, occurrences=57, tasks=55}
```

| `issue` | Meaning |
|---|---|
| `event-before-creation` | A request on a task that, as far as the plan can tell, did not exist yet |
| `event-after-last-update` | A request made after the primary's last change, so it wrote no row |
| `event-after-task-closed` | A request on a completed, cancelled or terminated task. Task Management accepts it but changes nothing |
| `claim-without-user`, `unclaim-without-user`, `assign-without-user`, `complete-without-user`, `cancel-without-user` | The request was found but not who made it, and no rule can tell |
| `assign-without-effect` | An assign that would not have changed the assignee |
| `reconfiguration-without-open-task` | A reconfiguration on a task that is closed or not created yet |
| `no-room-for-complete-row` | No free moment before the `Terminate` row to place the `Complete` row |
| `completer-unknown` | The terminated task has no assignee, so who completed it is unknown |

Why a whole task could not be planned is not in this table. It is the `detail` in table 2, and the
reasons are listed in [PLAN](03-plan.md#what-a-task-can-end-up-as).

### 5. Applied so far

```text
== Applied so far ==
{tasks=0, tasks_created=0, tasks_updated=0, history_rows=0, failures=0}
```

| Column | Meaning |
|---|---|
| `tasks` | Tasks APPLY has changed |
| `tasks_created` | Tasks whose row was created on the target, because it was missing |
| `tasks_updated` | Tasks whose row was brought up to date |
| `history_rows` | History rows written, counting those the target's triggers wrote |
| `failures` | Entries in `apply_failure` |

Before the first APPLY everything is `0`.

## What to decide

```mermaid
flowchart TD
    A["Read the report"] --> B{"App Insights coverage<br/>as expected?"}
    B -- "no" --> B1["Run EXTRACT again,<br/>then PLAN"]
    B -- "yes" --> C{"Many UNRESOLVED tasks<br/>or unexpected issues?"}
    C -- "yes" --> C1["Look at single tasks with SQL,<br/>check the gap dates"]
    C -- "no" --> D["Go on to BACKTEST,<br/>then the trial APPLY"]
```

To look at one task in detail, see the SQL in [PLAN](03-plan.md#a-worked-example).

---

Next: [5. BACKTEST](05-backtest.md) · Back to the [index](README.md)
