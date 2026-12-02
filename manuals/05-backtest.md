# 5. BACKTEST

**In one sentence:** test the rebuild on a period where the replica's history is complete, by hiding
that history, rebuilding it, and comparing the rebuild with the real rows.

## Why it exists

For the real gap nobody knows the right answer, so nobody can say how good the plan is. BACKTEST picks
an older period where nothing was lost. It pretends that period was a gap, rebuilds it with exactly the
same code, and then counts how many real rows it got back and how close they are. The result is the
measured accuracy of the tool. It is the second safety gate.

| At a glance | |
|---|---|
| Reads | The replica (`task_history`), App Insights |
| Writes | The work database only, in its own schema `task_history_backtest` |
| Changes on the replica | None. The connection is read-only |
| Touches the primary | Never |
| Touches a restore in progress | Never. A restore lives in `task_history_restore` |
| Safe to run again | Yes |

## The three dates

```
                    hidden from the planner
                |<--------------------------->|
 ---------------+-----------------------------+----------------+----------->  time
            gap-start                      gap-end           as-of
     (start of the test period)     (end of the test    (the pretend "today":
                                         period)         when the primary
                                                         would have been read)
```

- `gap-start` and `gap-end` mark a period where the replica's history is **intact**.
- `as-of` is the moment to pretend the primary was read. It must not be before `gap-end`.
- All three must lie before replication first stalled, and App Insights must still hold records for
  that period.

## Workflow

BACKTEST is four operations in one run.

```mermaid
flowchart TD
    A["1. Pretend snapshot<br/>rebuild each task's row as it stood at as-of,<br/>from the replica's own history"] --> B["2. EXTRACT<br/>load App Insights records<br/>from gap-start to as-of"]
    B --> C["3. PLAN<br/>with the real rows of the period hidden"]
    C --> D["4. Compare<br/>copy the real rows of the period<br/>and pair them with the rebuilt rows"]
    D --> E["Print accuracy per action<br/>and keep it in backtest_result"]
```

How the comparison pairs rows: per task and per action, in time order. The first rebuilt `Claim` of a
task is compared with its first real `Claim`, the second with the second, and so on.

## Before you start

- [Setup](00-setup.md) is done and Docker is running.
- You have chosen a test period, a few days long, that ended before the real gap began.
- You have App Insights credentials, as for [EXTRACT](02-extract.md).

> **Always pass the three dates on the command line.** `application.yaml` holds the dates of the *real*
> gap. A BACKTEST started without its own dates would test the broken period itself, and its result
> would mean nothing.

## Environment variables

| Variable | Needed | Meaning |
|---|---|---|
| `REPLICA_DB_HOST`, `REPLICA_DB_PORT`, `REPLICA_DB_NAME` | Yes | Where the replica is |
| `REPLICA_DB_USERNAME`, `REPLICA_DB_PASSWORD` | Yes | Login with read access to `cft_task_db` |
| `REPLICA_DB_OPTIONS` | If the server needs it | For example `?sslmode=require` |
| `APP_INSIGHTS_APP_ID` | Yes | Application ID of the App Insights resource |
| `APP_INSIGHTS_API_KEY` or `APP_INSIGHTS_BEARER_TOKEN` | One of the two | Credentials, see [EXTRACT](02-extract.md#environment-variables) |
| `LOADER_AS_OF` | Optional | Another way to give `as-of`. The command line is clearer |
| `LOADER_BACKTEST_WORK_SCHEMA` | Optional, default `task_history_backtest` | The schema the back-test works in |
| `LOADER_COPY_TIMEOUT` | Optional, default `1h` | How long one big read from the replica may run |

The primary is not contacted, so `PRIMARY_DB_*` is not needed.

## Run it

A test period of six days, read two days later:

```bash
./gradlew bootRun --args='--history-loader.command=BACKTEST --history-loader.gap-start=2026-10-26T00:00:00 --history-loader.gap-end=2026-11-01T00:00:00 --history-loader.as-of=2026-11-03T00:00:00'
```

With the jar:

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=BACKTEST --history-loader.gap-start=2026-10-26T00:00:00 --history-loader.gap-end=2026-11-01T00:00:00 --history-loader.as-of=2026-11-03T00:00:00
```

All times are UTC.

## What you should see

The numbers are examples.

```text
Running BACKTEST in work schema task_history_backtest
Rebuilt 51877 task rows from replica history as they stood at 2026-11-03T00:00
REQUESTS [2026-10-26T00:00, 2026-10-26T01:00) loaded: 1520 rows, 0 skipped
...
Telemetry extract finished: 498210 events stored, 384 slices loaded, 0 slices skipped as already loaded
Calibrated on the PT168H before the gap: system user ...
Planned 61204 history rows. Tasks by outcome: {PLANNED=40112, NOTHING_TO_DO=11640, UNRESOLVED=125}
== Rebuilt rows against real rows, by action (recovered = real rows that were rebuilt, correct = rebuilt rows that have a real counterpart) ==
{update_action=ALL, real_rows=70530, rebuilt_rows=61204, matched_rows=59880, recovered_percent=84.9, correct_percent=97.8, ...}
{update_action=Claim, real_rows=18200, rebuilt_rows=15610, matched_rows=15480, recovered_percent=85.1, correct_percent=99.2, median_time_error_s=0.412, p95_time_error_s=1.903, same_user_percent=99.8, same_state_percent=99.9, same_assignee_percent=99.7}
...
== Tasks by plan outcome (detail says why a task was left out) ==
{status=PLANNED, on_replica=true, detail=null, tasks=40112, rows=61204}
...
== Evidence left out ==
{issue=event-after-task-closed, event_kind=CLAIM, occurrences=388, tasks=371}
Finished BACKTEST
```

## How to read the result

One line per action, plus a line `ALL` for the total.

| Column | Meaning | Good is |
|---|---|---|
| `real_rows` | Real history rows of that action in the test period | |
| `rebuilt_rows` | Rows the plan produced | |
| `matched_rows` | Rebuilt rows that pair with a real row | |
| `recovered_percent` | Share of the real rows that were rebuilt | High. Limited by what App Insights keeps, about 85% for user actions |
| `correct_percent` | Share of the rebuilt rows that have a real counterpart | Close to 100. A lower value means rows that never existed |
| `median_time_error_s`, `p95_time_error_s` | How far the rebuilt time is from the real time, in seconds | Small |
| `same_user_percent` | Matched rows with the same `updated_by` | Close to 100 |
| `same_state_percent` | Matched rows with the same `state` | Close to 100 |
| `same_assignee_percent` | Matched rows with the same `assignee` | Close to 100 |

**One thing that looks worse than it is.** Rows are paired in time order. If one event of a repeated
action is missing, for example the second of three claims on a task, every later pair of that action on
that task shifts by one. Their time error and user mismatches are then overstated. Read the figures of
repeated actions as a worst case.

The result stays in the work database:

```bash
docker compose exec work-db psql -U loader task_history_loader
```

```sql
select update_action, real_rows, rebuilt_rows, matched_rows,
       round(100.0 * matched_rows / nullif(real_rows, 0), 1) as recovered_percent,
       round(100.0 * matched_rows / nullif(rebuilt_rows, 0), 1) as correct_percent
from task_history_backtest.backtest_result
order by real_rows desc;
```

## Good to know

- **Same code as the restore.** Steps 2 and 3 are the EXTRACT and PLAN of a restore. Only the snapshot
  differs: it comes from the replica's history, because the primary no longer knows how tasks looked on
  an earlier day.
- **Tasks created after the test period are left out.** A task created at or after `gap-end` reached the
  replica normally, so a restore would not touch it. The back-test does not look at it, and its rows are
  not counted as rows to recover.
- **Running it again.** The snapshot, the plan and the comparison are redone. The extract skips the
  slices it already loaded.
- **It never applies anything.** There is no APPLY in a back-test.

## If it goes wrong

| Message | Meaning | What to do |
|---|---|---|
| `history-loader.as-of is required` | No `as-of` was given | Add `--history-loader.as-of=...` |
| `history-loader.as-of (...) must not be before history-loader.gap-end (...)` | `as-of` is earlier than the end of the test period | Choose a later `as-of`. If the `gap-end` in the message is the real gap's, you forgot the dates on the command line |
| `No App Insights credentials` | Neither key nor token is set | Set `APP_INSIGHTS_API_KEY` or `APP_INSIGHTS_BEARER_TOKEN` |
| `App Insights query failed with HTTP 401` | The token expired | Get a new token and run again. The extract resumes |
| A connection error that names the replica's host | The replica cannot be reached | Check VPN and `REPLICA_DB_*` |

---

Next: [6. APPLY](06-apply.md) · Back to the [index](README.md)
