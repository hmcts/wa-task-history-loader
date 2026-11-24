# 2. EXTRACT

**In one sentence:** download from App Insights the records of the task requests and reconfigurations
made between the gap start and the snapshot, and store them on your machine.

## Why it exists

The primary only remembers each task's *last* change. The changes in between (a claim, then an unclaim,
then an assign) are gone from the database. App Insights still has a record of the requests and log
lines that caused them. EXTRACT collects those records so PLAN can turn them into history rows.

| At a glance | |
|---|---|
| Reads | App Insights (the query API) |
| Writes | The work database only: `telemetry_event` and `telemetry_chunk` |
| Changes on the replica | None |
| Safe to run again | Yes. It continues where it stopped |

## What it collects

Two queries run for every time slice.

| Query | Looks for | Becomes event kind |
|---|---|---|
| `REQUESTS` | Successful requests to `/task/{id}/initiation` | `INITIATION` |
| | `/task/{id}/claim` | `CLAIM` |
| | `/task/{id}/unclaim` | `UNCLAIM` |
| | `/task/{id}/assign` | `ASSIGN` |
| | `/task/{id}/complete` | `COMPLETE` |
| | `/task/{id}/cancel` | `CANCEL` |
| | `/task/{id}/notes` | `WARNING` |
| `TRACES` | Log lines starting with `Mark task-id` | `MARK_RECONFIGURE` |
| | Log lines starting with `Re-configure task-id` | `RECONFIGURE` |

For requests, the tool also reads the `Task Action:` log line of the same operation. That line says who
made the request and, for an assign, who the task was given to.

## What it does not collect

Two kinds of change are not asked for.

| Change | Why it is left out |
|---|---|
| A termination: the request `DELETE /task/{id}` and its log line `Terminate task-id` | It is a task's last change, so the primary still has that row. [SNAPSHOT](01-snapshot.md) reads it, and [PLAN](03-plan.md) writes it as an exact `Terminate` row with the rule `primary-current-row` |
| An update that repeats the row before it: a search-index refresh, or a case marked for deletion | The action, the user and the time stay the same, so the row is a copy of the one before it. Only the pair of rows a new task starts with is rebuilt, by PLAN |

So a terminated task has no terminate event in `telemetry_event`, although App Insights shows the log
line. Its `Terminate` row appears in `planned_row` after PLAN.

A termination is lost in one case: when it was not the task's last change, because the task was
terminated twice or another request changed it afterwards. Task Management does not check for either.
Both are rare, and the tool does not report them.

## Workflow

The window runs from the gap start to the moment SNAPSHOT read the primary. It is cut into one-hour
slices, and each slice is saved on its own.

```mermaid
flowchart TD
    A["Window = gap-start to the as-of time of SNAPSHOT"] --> B{"Did the window finish<br/>more than 10 minutes ago?"}
    B -- "no" --> X["Stop: run again later"]
    B -- "yes" --> C["Cut the window into 1-hour slices"]
    C --> D["Take the next slice<br/>first for REQUESTS, then for TRACES"]
    D --> E{"Slice already<br/>loaded?"}
    E -- "yes" --> M
    E -- "no" --> F["Ask App Insights"]
    F --> G{"Answer incomplete,<br/>or 400000 rows?"}
    G -- "yes" --> H["Split the slice in half"]
    H --> F
    G -- "no" --> I["Save the events and mark the slice<br/>as loaded, in one transaction"]
    I --> M{"More slices?"}
    M -- "yes" --> D
    M -- "no" --> Z["Print the totals"]
```

Because a slice and its "loaded" mark are saved together, a crash can never leave a slice marked as
loaded with only half of its events.

## Before you start

- [SNAPSHOT](01-snapshot.md) has run. EXTRACT takes the end of its window from it.
- At least ten minutes have passed since SNAPSHOT. App Insights needs that long to show the newest
  records.
- You have the App Insights application id and a key or token.

## Environment variables

| Variable | Needed | Meaning |
|---|---|---|
| `APP_INSIGHTS_APP_ID` | Yes | Application ID of the App Insights resource that holds "WA Task Management" |
| `APP_INSIGHTS_API_KEY` | One of the two | API key of that resource. Used when both are set |
| `APP_INSIGHTS_BEARER_TOKEN` | One of the two | Azure access token |
| `WORK_DB_*` | Optional | Defaults match `docker-compose.yml` |

Get a token with the Azure CLI:

```bash
export APP_INSIGHTS_BEARER_TOKEN="$(az account get-access-token --resource https://api.applicationinsights.io --query accessToken -o tsv)"
```

The primary and the replica are not contacted, so their variables are not needed here.

## Run it

```bash
./gradlew bootRun --args='--history-loader.command=EXTRACT'
```

With the jar:

```bash
java -jar build/libs/wa-task-history-loader.jar --history-loader.command=EXTRACT
```

If you passed gap dates on the command line for SNAPSHOT, pass the same `--history-loader.gap-start`
here.

## What you should see

One line per slice and query, then the totals. The numbers are examples.

```text
Running EXTRACT in work schema task_history_restore
REQUESTS [2026-11-04T11:48:48, 2026-11-04T12:48:48) loaded: 1873 rows, 0 skipped
TRACES [2026-11-04T11:48:48, 2026-11-04T12:48:48) loaded: 412 rows, 0 skipped
REQUESTS [2026-11-04T12:48:48, 2026-11-04T13:48:48) loaded: 2011 rows, 0 skipped
...
Telemetry extract finished: 412907 events stored, 574 slices loaded, 0 slices skipped as already loaded
Finished EXTRACT
```

On a second run, slices that are already stored are skipped:

```text
REQUESTS [2026-11-04T11:48:48, 2026-11-04T12:48:48) already loaded, skipped
```

## Check the result

```bash
docker compose exec work-db psql -U loader task_history_loader
```

```sql
-- how far the extract has got, per query
select stream, count(*) as slices, min(chunk_start) as first_slice, max(chunk_end) as last_slice,
       sum(rows_loaded) as events
from task_history_restore.telemetry_chunk
group by stream;

-- how many events of each kind were found
select kind, count(*) as events
from task_history_restore.telemetry_event
group by kind
order by events desc;

-- everything EXTRACT stored for one task (never a termination: see "What it does not collect")
select event_time, kind, actor, assignee
from task_history_restore.telemetry_event
where task_id = '<id>'
order by event_time;
```

`last_slice` should equal the as-of time of the snapshot (`select value from
task_history_restore.setting where name = 'as_of'`).

## Good to know

- **App Insights keeps a sample, not everything.** About 85% of task requests on weekdays and about
  half of the warnings are kept. A change that left no record cannot be rebuilt from here. The tool
  never invents one. [REPORT](04-report.md) shows how much was kept.
- **It resumes.** If the run stops (network, expired token, closed laptop), start it again. Finished
  slices are skipped.
- **Tokens run out.** An Azure access token is short-lived. On a long extract, fetch a new token and
  run EXTRACT again when you see HTTP 401.
- **Busy answers are retried.** HTTP 429 and 5xx answers are tried three times before the run stops.
- **PLAN does not check that EXTRACT finished.** Make sure the last line was
  `Telemetry extract finished` before you run PLAN.

## If it goes wrong

| Message | Meaning | What to do |
|---|---|---|
| `No as-of time: run SNAPSHOT first` | There is no snapshot in this work schema | Run [SNAPSHOT](01-snapshot.md) |
| `App Insights can take up to PT10M to show new records ... Run EXTRACT again after <time> UTC` | SNAPSHOT ran less than ten minutes ago | Wait until the time in the message |
| `No App Insights credentials` | Neither key nor token is set | Set `APP_INSIGHTS_API_KEY` or `APP_INSIGHTS_BEARER_TOKEN` |
| `App Insights query failed with HTTP 401` or `403` | Token expired, or wrong key or application id | Get a new token, check `APP_INSIGHTS_APP_ID`, run again |
| `... is too big or partial and cannot be split below one minute` | One minute of telemetry is larger than a query may return | Raise `--azure.application-insights.max-rows-per-query` |
| `As-of time ... is not after gap-start ...` | The gap start is later than the snapshot | Correct the gap dates, or run SNAPSHOT again |

---

Next: [3. PLAN](03-plan.md) · Back to the [index](README.md)
