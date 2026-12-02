# 9. Verify by hand

**In one sentence:** convince yourself that the result is right without reading the code: which numbers
must agree, which task to open, what to search for in App Insights, and what you should find there.

## Why it exists

The other manuals tell you how to run each operation. None of them tells you how to check the outcome.
This one does. It assumes SNAPSHOT, EXTRACT, PLAN, REPORT, BACKTEST and a trial APPLY have run against
AAT, and that the work database still holds the result.

The result can only be wrong in four ways. Every check below hunts for one of them.

| # | What can be wrong | Called here | Hunted in |
|---|---|---|---|
| 1 | A change happened and no row was rebuilt for it | **missed** | Level 2, 3 |
| 2 | A row was rebuilt for a change that never happened, or that the replica already has | **extra** | Level 1, 2, 4 |
| 3 | The row is right, but its time, user, state or assignee is not | **wrong values** | Level 2, 3 |
| 4 | The plan is right, but it was written badly: report records wrong, rollback incomplete | **bad write** | Level 4, 5 |

| At a glance | |
|---|---|
| Reads | The work database, the AAT replica, the AAT primary, App Insights |
| Writes | Nothing, except one helper table in a schema of its own (`verify`) for the rollback check |
| Changes on the replica | None |
| Time | About a day for all of it. The [short path](#the-short-path) takes an hour |

## Workflow

```mermaid
flowchart TD
    L1["Level 1<br/>Do the numbers add up?<br/>no judgement needed"] --> Q1{"All zero?"}
    Q1 -- "no" --> STOP["Stop. See 'When a check fails'"]
    Q1 -- "yes" --> L2["Level 2<br/>The back-test as an answer key<br/>rebuilt rows next to the real ones"]
    L2 --> Q2{"Every difference<br/>explained?"}
    Q2 -- "no" --> STOP
    Q2 -- "yes" --> L3["Level 3<br/>One task per scenario<br/>traced through all four sources"]
    L3 --> L4["Level 4<br/>The trial result<br/>history and report records"]
    L4 --> L5["Level 5<br/>ROLLBACK puts it back"]
    L5 --> DONE["Fill in the sign-off sheet"]
```

Levels 1 and 2 are the strongest and the cheapest. Level 1 is arithmetic. Level 2 is the only place where
the right answer is known. Do not skip them to get to the single tasks.

### The short path

If you have one hour: checks **1.8**, **1.10**, **2.1**, **2.3** for five tasks, **4.1**, **4.2**, **4.4**.

## Before you start

### The four places you look

Every query below is marked with the place it runs.

| Mark | What | How to open it |
|---|---|---|
| **WORK** | The work database on your machine, which also holds the local replica | `docker compose exec work-db psql -U loader task_history_loader`, or the IntelliJ data source on `localhost:5440` |
| **REPLICA** | The AAT replica. Read only | The IntelliJ data source for `…-replica-aat` |
| **PRIMARY** | The AAT primary. Read only | The IntelliJ data source for the AAT primary |
| **APP INSIGHTS** | The AAT App Insights resource that holds "WA Task Management" | Azure portal, the resource, **Logs**. Close the query picker and paste the query |

In WORK, three schemas matter. All queries name the schema, so there is nothing to set first.

| Schema | Holds |
|---|---|
| `task_history_restore` | The restore: snapshot, App Insights records, plan, audit |
| `task_history_backtest` | The same tables for the back-test, plus `real_history` and `backtest_result` |
| `cft_task_db` | The local replica: where the trial APPLY wrote |

### Values used in the queries

| Value | In the queries as | Where it comes from |
|---|---|---|
| gap-start | `timestamp '2026-11-10 19:58:01'` | `application.yaml`. Already filled in. Change it everywhere if you change the gap |
| gap-end | `timestamp '2026-11-16 17:13:05'` | The same |
| as-of | Read from the `setting` table by the query itself | SNAPSHOT. For App Insights queries, take `read_at` from check 1.1 |
| The task you check | `<task-id>` | You, see [How to pick tasks](#how-to-pick-tasks) |
| The back-test's gap | `<bt-gap-start>`, `<bt-gap-end>` | What you gave BACKTEST (run configuration "BACKTEST - 5") |
| The system user | A user id | The PLAN log line `Calibrated on the PT168H before the gap: system user …` |

### How to pick tasks

Never pick tasks you already know. Every picker below orders by `md5(task_id)`, which is a fixed
shuffle: the same query gives the same tasks, and `offset 3` gives the next ones. Where it matters, the
pickers put tasks the trial has applied first, because only those are in the local replica.

If your trial ran with `apply.max-tasks=100`, only 100 tasks are in the local replica. For Levels 3 and 4
run the trial without the limit first. It only writes to your machine.

```bash
./gradlew bootRun --args='--history-loader.command=APPLY'
```

**A task for a check in App Insights must come from the App Insights records**, not from the snapshot or
the plan. Many tasks have no record there at all: the sample dropped their requests, or nothing called
Task Management for them in the period. For such a task K1 and K2 are empty, and that is the right
answer. Run on **WORK**:

```sql
-- five tasks App Insights has at least three records for
select task_id, count(*) as records, min(event_time) as first_record, max(event_time) as last_record,
       string_agg(kind, ' > ' order by event_time) as kinds
from task_history_restore.telemetry_event
group by task_id
having count(*) >= 3
order by md5(task_id)
limit 5;
```

### App Insights in two minutes

- All times are UTC. The Logs page can show local time: switch its display time to UTC before you
  compare anything.
- The queries filter on `timestamp` themselves. The time picker then shows **Set in query**. Leave it.
- `itemCount` is the sample weight. A record with `itemCount = 2` stands for two requests, of which one
  was kept. This is why some changes have no record at all.
- App Insights keeps a request when it **answered with success**. It does not know whether the task
  really changed. Keep this in mind for every **extra** row.

The three queries used throughout:

**K1. Everything App Insights kept about one task.** Requests that failed are shown too (`ok = False`).
The tool ignores those.

```kusto
let task = "<task-id>";
let t0 = datetime(2026-11-10T19:58:01Z);   // gap-start
let t1 = datetime(2026-12-01T00:00:00Z);   // as-of, or simply tomorrow
union
  (requests
   | where timestamp >= t0 and timestamp < t1
   | where cloud_RoleName == "WA Task Management" and url contains task
   | where name !startswith "GET"
   | project timestamp, source = "request", what = strcat(name, " -> ", resultCode),
             ok = tostring(success), operation_Id, itemCount),
  (traces
   | where timestamp >= t0 and timestamp < t1
   | where cloud_RoleName == "WA Task Management" and message contains task
   | where message !startswith "Task Action: Get"
   | project timestamp, source = "trace", what = substring(message, 0, 180),
             ok = "", operation_Id, itemCount)
| order by timestamp asc
```

How to read it: a request and its `Task Action:` line share one `operation_Id`. The line names the user
(`user …`) and, for an assign, the new assignee (`assignee Optional[…]`, or `Optional.empty` for nobody).
`Mark task-id … to reconfigure` and `Re-configure task-id …` are the two reconfiguration lines.

**K2. Exactly what EXTRACT should have loaded for one task.** This is the tool's own query, narrowed to
one task.

```kusto
let task = "<task-id>";
let t0 = datetime(2026-11-10T19:58:01Z);   // gap-start
let t1 = datetime(2026-12-01T00:00:00Z);   // as-of: read_at from check 1.1
let pat = @"/task/([0-9a-f-]{36})/(claim|unclaim|assign|complete|cancel|notes|initiation)";
let actors = traces
| where timestamp >= t0 - 5m and timestamp < t1 + 5m
| where cloud_RoleName == "WA Task Management" and message startswith "Task Action:" and message contains task
| extend verb = tolower(extract(@"Task Action: (\w+) task request", 1, message)),
         task_id = extract(@"task-id ([0-9a-f-]{36})", 1, message),
         actor = extract(@"user ([^,\s]+)", 1, message),
         assignee = extract(@"assignee Optional\[([^\]]+)\]", 1, message)
| extend actor = iff(actor == "null", "", actor)
| where isnotempty(verb) and isnotempty(task_id)
| summarize actor = take_any(actor), assignee = take_any(assignee) by operation_Id, task_id, verb;
requests
| where timestamp >= t0 and timestamp < t1
| where cloud_RoleName == "WA Task Management" and success == true and url contains task
| extend task_id = extract(pat, 1, url), verb = extract(pat, 2, url)
| where isnotempty(verb)
| join kind=leftouter actors on operation_Id, task_id, verb
| project timestamp, ['kind'] = verb, task_id, actor, assignee, operation_Id, itemId, itemCount
| order by timestamp asc
```

**K3. The same for the two reconfiguration log lines.**

```kusto
let task = "<task-id>";
let t0 = datetime(2026-11-10T19:58:01Z);
let t1 = datetime(2026-12-01T00:00:00Z);
traces
| where timestamp >= t0 and timestamp < t1
| where cloud_RoleName == "WA Task Management"
| where message startswith "Mark task-id" or message startswith "Re-configure task-id"
| where message contains task
| extend ['kind'] = iff(message startswith "Mark task-id", "mark", "reconfigure")
| project timestamp, ['kind'], operation_Id, itemId, itemCount
| order by timestamp asc
```

K2 and K3 together must give the same lines as this, to the microsecond. `notes` is stored as `WARNING`,
`mark` as `MARK_RECONFIGURE`, the others in capitals.

Run on **WORK**:

```sql
select event_time, kind, actor, assignee, operation_id, item_count
from task_history_restore.telemetry_event
where task_id = '<task-id>'
order by event_time;
```

**If K1 and K2 give nothing.** The query ran, so it is not a mistake in the query. What it means depends
on the WORK query just above, for the same task:

| WORK gives | Meaning | Do |
|---|---|---|
| Nothing either | App Insights kept no record of this task and the tool found none. Both agree. This is scenario S2 of Level 3 | Nothing is wrong. For a comparison with records, take a task from the picker in [How to pick tasks](#how-to-pick-tasks) |
| Lines | The tool got records that your query does not find | Run K0. Then compare `t0` and `t1` with `event_time` |

**K0. Is this the resource the tool reads?** Use the hour the task was created, or any busy hour in the
gap.

```kusto
requests
| where timestamp >= datetime(2026-11-12T09:00:00Z) and timestamp < datetime(2026-11-12T10:00:00Z)
| summarize kept = count(), estimated_real = sum(itemCount) by cloud_RoleName
| order by kept desc
```

Expect: a line `WA Task Management`. `kept` against `estimated_real` shows how much the sample dropped
in that hour: 200 kept for 1,000 real means four of five requests left no record. If the line is missing,
this page shows another resource than the one in `APP_INSIGHTS_APP_ID`. Compare that variable with
**Application ID** on the resource's **API Access** page.

---

## Level 1. Do the numbers add up?

No judgement is needed here. A number matches or it does not.

### SNAPSHOT

**1.1 The snapshot is what the log said.** Run on **WORK**:

```sql
select (select count(*) from task_history_restore.primary_task) as task_rows,
       (select value from task_history_restore.setting where name = 'as_of') as read_at,
       (select min((data ->> 'last_updated_timestamp')::timestamp)
        from task_history_restore.primary_task) as oldest_change,
       (select max((data ->> 'last_updated_timestamp')::timestamp)
        from task_history_restore.primary_task) as newest_change,
       (select max((data ->> 'created')::timestamp)
        from task_history_restore.primary_task) as newest_created;
```

Expect: `task_rows` and `read_at` are the numbers of the log line `Copied … task rows from the primary,
read at …`. `oldest_change` is not before gap-start. `newest_created` is before gap-end. `newest_change`
is at most a few seconds after `read_at`.

**1.2 The primary agrees today.** Run on **PRIMARY**. It reads the whole table, as SNAPSHOT did.

```sql
select count(*)
from cft_task_db.tasks t
where t.last_updated_timestamp >= timestamp '2026-11-10 19:58:01'
  and t.created < timestamp '2026-11-16 17:13:05';
```

Expect: `task_rows` of 1.1, or a little more. Tasks that changed since the snapshot join the set. None
leave it.

**1.3 Three rows, field by field.** Run on **WORK**, then look the same three tasks up on **PRIMARY**
with the second query.

```sql
select task_id,
       data ->> 'state' as state, data ->> 'assignee' as assignee,
       data ->> 'last_updated_action' as last_updated_action,
       data ->> 'last_updated_timestamp' as last_updated_timestamp,
       data ->> 'last_updated_user' as last_updated_user,
       data ->> 'termination_reason' as termination_reason,
       data ->> 'created' as created
from task_history_restore.primary_task
order by md5(task_id)
limit 3;
```

```sql
select task_id, state, assignee, last_updated_action, last_updated_timestamp, last_updated_user,
       termination_reason, created
from cft_task_db.tasks
where task_id in ('<task-id>', '<task-id>', '<task-id>');
```

Expect: identical. A task whose `last_updated_timestamp` on the primary is later than `read_at` changed
after the snapshot. That is not an error.

### EXTRACT

**1.4 The whole period was loaded, without a hole.** Run on **WORK**:

```sql
select stream, min(chunk_start) as from_time, max(chunk_end) as to_time,
       count(*) as slices, sum(rows_loaded) as rows_loaded
from task_history_restore.telemetry_chunk
group by stream
order by stream;
```

```sql
-- expect no rows
select stream, covered_to as hole_from, chunk_start as hole_to
from (select stream, chunk_start,
             max(chunk_end) over (partition by stream order by chunk_start, chunk_end
                                  rows between unbounded preceding and 1 preceding) as covered_to
      from task_history_restore.telemetry_chunk) slices
where chunk_start > covered_to;
```

Expect: two lines, `REQUESTS` and `TRACES`. For both, `from_time` is gap-start and `to_time` is `read_at`
of 1.1. The second query gives nothing. If `to_time` is earlier than `read_at`, SNAPSHOT ran again after
EXTRACT: run EXTRACT again, then PLAN.

**1.5 The newest slices were not loaded too early.** App Insights needs about ten minutes to show new
records. The manuals say EXTRACT refuses to run earlier, but the code has no such check, so check it
here. Run on **WORK**:

```sql
select stream, chunk_start, chunk_end, loaded_at, loaded_at - chunk_end as loaded_after
from task_history_restore.telemetry_chunk
where chunk_end > (select value::timestamp from task_history_restore.setting where name = 'as_of')
                  - interval '2 hours'
order by chunk_end desc, stream;
```

Expect: `loaded_after` is ten minutes or more on every line. If it is less, the last minutes before the
snapshot may be incomplete. Only tasks the replica never had are affected, because only they are
planned up to as-of. To repair, run SNAPSHOT, wait ten minutes, then EXTRACT and PLAN.

**1.6 What was stored, by kind.** Run on **WORK**:

```sql
select kind, count(*) as stored, sum(item_count) as estimated_real,
       round(100.0 * count(*) / nullif(sum(item_count), 0), 1) as stored_percent,
       min(event_time) as first_event, max(event_time) as last_event
from task_history_restore.telemetry_event
group by kind
order by kind;
```

Expect: the first four columns are table 1 of REPORT. `first_event` is not before gap-start and
`last_event` is before `read_at`. Write `stored_percent` down for `CLAIM`, `ASSIGN`, `COMPLETE` and
`WARNING`: this is the share of real changes the tool can see, and Level 2 must agree with it. A kind
that is missing altogether (often `CANCEL` or `MARK_RECONFIGURE` on AAT) is fine only if check 1.7 shows
none either.

**1.7 One hour, counted in App Insights and in the work database.** Pick any busy hour inside the gap.
Use the same two times in all three queries. Run on **APP INSIGHTS**:

```kusto
let t0 = datetime(2026-11-12T10:00:00Z);
let t1 = datetime(2026-11-12T11:00:00Z);
let pat = @"/task/([0-9a-f-]{36})/(claim|unclaim|assign|complete|cancel|notes|initiation)";
requests
| where timestamp >= t0 and timestamp < t1
| where cloud_RoleName == "WA Task Management" and success == true
| extend verb = extract(pat, 2, url)
| where isnotempty(verb)
| summarize kept = count(), estimated_real = sum(itemCount) by verb
| order by verb asc
```

```kusto
let t0 = datetime(2026-11-12T10:00:00Z);
let t1 = datetime(2026-11-12T11:00:00Z);
traces
| where timestamp >= t0 and timestamp < t1
| where cloud_RoleName == "WA Task Management"
| where message startswith "Mark task-id" or message startswith "Re-configure task-id"
| summarize kept = count(), estimated_real = sum(itemCount)
         by verb = iff(message startswith "Mark task-id", "mark", "reconfigure")
```

Run on **WORK**:

```sql
select kind, count(*) as kept, sum(item_count) as estimated_real
from task_history_restore.telemetry_event
where event_time >= timestamp '2026-11-12 10:00:00'
  and event_time <  timestamp '2026-11-12 11:00:00'
group by kind
order by kind;
```

Expect: the same counts, kind by kind. Do it for two hours: one in the middle of the gap and the last
full hour before `read_at`.

### PLAN

**1.8 The plan is what the log said.** Run on **WORK**:

```sql
select status, on_replica, detail, count(*) as tasks, sum(planned_rows) as planned_rows
from task_history_restore.task_plan
group by status, on_replica, detail
order by status, on_replica, detail;
```

```sql
select (select count(*) from task_history_restore.primary_task) as snapshot_tasks,
       (select count(*) from task_history_restore.task_plan) as planned_tasks,
       (select count(*) from task_history_restore.planned_row) as planned_rows,
       (select count(*) from task_history_restore.task_plan t
        where t.planned_rows <> (select count(*) from task_history_restore.planned_row p
                                 where p.task_id = t.task_id)) as tasks_with_wrong_row_count;
```

Expect, against the log line `Planned R history rows. Tasks by outcome: {PLANNED=a, NOTHING_TO_DO=b,
UNRESOLVED=c}`:

- `planned_rows` is R.
- `APPLIED` plus `PLANNED` plus `DEFERRED` tasks are a. APPLY moves a task from `PLANNED` to `APPLIED`.
- `NOTHING_TO_DO` is b and `UNRESOLVED` is c.
- `snapshot_tasks` equals `planned_tasks`: every task of the snapshot has a verdict.
- `tasks_with_wrong_row_count` is 0.

**1.9 The system user is the right one.** The tool writes this user on rows Task Management writes by
itself. Run on **REPLICA**:

```sql
select updated_by, count(*) as configure_rows
from cft_task_db.task_history
where updated >= timestamp '2026-11-10 19:58:01' - interval '7 days'
  and updated <  timestamp '2026-11-10 19:58:01'
  and update_action = 'Configure'
  and updated_by is not null
group by updated_by
order by count(*) desc, updated_by
limit 3;
```

Run on **WORK**:

```sql
select rule, updated_by, count(*) as planned_rows
from task_history_restore.planned_row
where rule in ('initiation-request', 'task-created-time', 'notes-request', 'mark-log-line',
               'reconfigure-log-line', 'primary-last-reconfiguration-time')
group by rule, updated_by
order by rule, updated_by;
```

Expect: the first line on the replica is the user of the PLAN log line, and it is far ahead of the
second. In WORK there is one user only, the same one. On AAT a second user with a large share on the
replica means several systems create tasks there: note it, it affects only `updated_by` of rows that
were written by a system anyway.

**1.10 The plan keeps its own rules.** One query, twelve rules, each line counts the rows that break one.
Run on **WORK**:

```sql
-- expect 0 on every line
select 'a. row outside the gap, for a task the replica has' as rule_broken, count(*) as violations
from task_history_restore.planned_row p
join task_history_restore.task_plan t using (task_id)
where t.on_replica
  and (p.updated < timestamp '2026-11-10 19:58:01' or p.updated >= timestamp '2026-11-16 17:13:05')
union all
select 'b. OBSERVED row with no App Insights record at that time', count(*)
from task_history_restore.planned_row p
where p.confidence = 'OBSERVED'
  and not exists (select 1 from task_history_restore.telemetry_event e
                  where e.task_id = p.task_id and e.event_time = p.updated)
union all
select 'c. primary-current-row differs from the snapshot', count(*)
from task_history_restore.planned_row p
join task_history_restore.primary_task s using (task_id)
where p.rule = 'primary-current-row'
  and (p.updated <> (s.data ->> 'last_updated_timestamp')::timestamp
       or p.update_action is distinct from s.data ->> 'last_updated_action'
       or p.updated_by is distinct from s.data ->> 'last_updated_user'
       or p.state is distinct from s.data ->> 'state'
       or p.assignee is distinct from s.data ->> 'assignee')
union all
select 'd. task-created-time row not at the created time', count(*)
from task_history_restore.planned_row p
join task_history_restore.primary_task s using (task_id)
where p.rule = 'task-created-time'
  and p.updated <> (s.data ->> 'created')::timestamp
union all
select 'e. new task whose first row is not Configure or AutoAssign', count(*)
from task_history_restore.task_plan t
cross join lateral (select p.update_action
                    from task_history_restore.planned_row p
                    where p.task_id = t.task_id
                    order by p.updated, p.plan_row_id
                    limit 1) first_row
where not t.on_replica
  and t.status in ('PLANNED', 'APPLIED')
  and first_row.update_action not in ('Configure', 'AutoAssign')
union all
select 'f. Terminate row that does not come from the primary', count(*)
from task_history_restore.planned_row p
where p.update_action = 'Terminate' and p.rule <> 'primary-current-row'
union all
select 'g. more than one primary-current-row for a task', count(*)
from (select task_id from task_history_restore.planned_row
      where snapshot_row group by task_id having count(*) > 1) tasks
union all
select 'h. row later than the primary''s current row', count(*)
from task_history_restore.planned_row p
join task_history_restore.planned_row s on s.task_id = p.task_id and s.snapshot_row
where not p.snapshot_row and p.updated > s.updated
union all
select 'i. row after the task was closed', count(*)
from (select update_action,
             lag(state) over (partition by task_id order by updated, plan_row_id) as state_before
      from task_history_restore.planned_row) r
where r.state_before in ('COMPLETED', 'CANCELLED', 'TERMINATED') and r.update_action <> 'Terminate'
union all
select 'j. creation row not written as a pair', count(*)
from (select task_id from task_history_restore.planned_row
      where rule in ('initiation-request', 'task-created-time')
      group by task_id having count(*) <> 2) tasks
union all
select 'k. same task, action and time twice, and not a creation pair', count(*)
from (select 1 from task_history_restore.planned_row
      group by task_id, update_action, updated
      having count(*) > 1
         and not bool_or(rule in ('initiation-request', 'task-created-time', 'creation-row-pair'))) dup
union all
select 'l. PLANNED task without rows, or NOTHING_TO_DO task with rows', count(*)
from task_history_restore.task_plan t
where (t.status in ('PLANNED', 'APPLIED') and t.planned_rows = 0)
   or (t.status = 'NOTHING_TO_DO' and t.planned_rows > 0)
order by 1;
```

Expect: 0 on every line. To see the rows behind a line, run that one `select` alone and put `p.*` (or
`*`) in place of `count(*)`. Rule j assumes `planning.duplicate-creation-row` is on, which is the
default.

### APPLY (trial)

**1.11 The audit is what the log said.** Run on **WORK**:

```sql
select (select value from task_history_restore.setting where name = 'apply_target') as target,
       (select count(*) from task_history_restore.applied_task where not seeded and not synced) as inserted,
       (select count(*) from task_history_restore.applied_task where seeded) as seeded,
       (select count(*) from task_history_restore.applied_task where synced and not seeded) as synced,
       (select count(*) from task_history_restore.task_plan where status = 'APPLIED') as plan_applied,
       (select count(*) from task_history_restore.task_plan where status = 'PLANNED') as plan_still_planned,
       (select count(*) from task_history_restore.task_plan where status = 'DEFERRED') as plan_deferred,
       (select count(*) from task_history_restore.apply_failure) as failures;
```

Expect, against the log line `Applied N tasks to the local replica … Outcomes: {INSERTED=…, SEEDED=…,
SYNCED=…}`, summed over all APPLY runs since the last PLAN:

- `target` is `LOCAL`.
- `inserted`, `seeded` and `synced` are the three outcomes. Their sum is `plan_applied`.
- `plan_still_planned` is 0 after a run without `max-tasks`. Otherwise it is the tasks not reached yet,
  plus those that were skipped or failed.
- `failures` is 0. If not, read them:

```sql
select step, left(message, 150) as message, count(*) as tasks, max(failed_at) as last_seen
from task_history_restore.apply_failure
group by step, left(message, 150)
order by tasks desc;
```

`apply_failure` is never emptied, so check `last_seen` before you worry about an old line.

---

## Level 2. The back-test as an answer key

BACKTEST hid the real history of an intact period, rebuilt it, and kept both: `real_history` is the
truth, `planned_row` is the rebuild. This is the only place where you can put a rebuilt row next to the
real one. Everything in this level runs on **WORK**, in the schema `task_history_backtest`.

**2.1 The scoreboard, with the two numbers that matter spelled out.**

```sql
select update_action, real_rows, rebuilt_rows, matched_rows,
       real_rows - matched_rows as missed,
       rebuilt_rows - matched_rows as extra,
       round(100.0 * matched_rows / nullif(real_rows, 0), 1) as recovered_percent,
       round(100.0 * matched_rows / nullif(rebuilt_rows, 0), 1) as correct_percent,
       round(median_time_error_s::numeric, 1) as median_off_s,
       round(p95_time_error_s::numeric, 1) as p95_off_s,
       round(100.0 * same_user_rows / nullif(matched_rows, 0), 1) as same_user_percent,
       round(100.0 * same_state_rows / nullif(matched_rows, 0), 1) as same_state_percent,
       round(100.0 * same_assignee_rows / nullif(matched_rows, 0), 1) as same_assignee_percent
from task_history_backtest.backtest_result
order by real_rows desc;
```

How to read it:

| Column | What you want | Why |
|---|---|---|
| `extra` | Close to 0 for every action | An extra row is a change that never happened. This is the dangerous column. Every one must be explained in 2.4 |
| `missed`, for `Claim`, `Unclaim`, `Assign` and their relatives, `AddWarning` | About 100 minus `stored_percent` of check 1.6 | These exist only in App Insights. What the sample dropped cannot be rebuilt |
| `missed`, for `Terminate` | Close to 0 | The last row of a task comes from the primary, exactly |
| `missed`, for `Configure`, `AutoAssign`, `Complete` | Small | They have a rule to fall back on. What remains is mostly rows that only repeat the row before them (a search-index refresh), which are never rebuilt |
| `p95_off_s` | Seconds for requests. Up to a minute or two for `Complete` | A `Complete` placed by the rule sits one minute before its `Terminate` |
| `same_user_percent`, `same_state_percent`, `same_assignee_percent` | High. Lower for actions that follow a missed claim | See "What is not rebuilt" in the [README](../README.md#what-is-not-rebuilt) |

**2.2 Which tasks to open.** The same pairing as the tool uses, counted per task. Put the back-test's
gap dates in the first line.

```sql
with bt as (select timestamp '<bt-gap-start>' as gap_start, timestamp '<bt-gap-end>' as gap_end),
real_rows as (
  select h.task_id, h.update_action, h.updated,
         row_number() over (partition by h.task_id, h.update_action
                            order by h.updated, h.update_id) as occurrence
  from task_history_backtest.real_history h
  join task_history_backtest.task_plan t using (task_id)
  cross join bt
  where not t.on_replica or (h.updated >= bt.gap_start and h.updated < bt.gap_end)
), rebuilt_rows as (
  select p.task_id, p.update_action, p.updated,
         row_number() over (partition by p.task_id, p.update_action
                            order by p.updated, p.plan_row_id) as occurrence
  from task_history_backtest.planned_row p
), paired as (
  select task_id, update_action,
         b.updated is null as missed,
         r.updated is null as extra,
         abs(extract(epoch from (b.updated - r.updated))) as off_s
  from real_rows r
  full outer join rebuilt_rows b using (task_id, update_action, occurrence)
)
select task_id,
       count(*) filter (where not missed and not extra) as paired,
       count(*) filter (where missed) as missed,
       count(*) filter (where extra) as extra,
       round(max(off_s)::numeric, 1) as worst_off_s,
       string_agg(distinct update_action, ', ') filter (where missed) as missed_actions,
       string_agg(distinct update_action, ', ') filter (where extra) as extra_actions
from paired
group by task_id
order by extra desc, missed desc, md5(task_id)
limit 20;
```

Open twelve tasks, three from each group. Change only the `order by` line:

| Group | `order by` | Why |
|---|---|---|
| Extra rows | `extra desc, md5(task_id)` | The dangerous kind |
| Missed rows | `missed desc, md5(task_id)` | Is it really only the sample? |
| Time far off | `worst_off_s desc nulls last` | Is it a real shift, or only the pairing? |
| Nothing wrong | `extra + missed, md5(task_id)` | A perfect score can hide wrong users or states. Look anyway |

**2.3 One task, rebuilt rows next to the real ones.** Put the dates in the first line and the task in
the second.

```sql
with bt as (select timestamp '<bt-gap-start>' as gap_start, timestamp '<bt-gap-end>' as gap_end,
                   '<task-id>'::text as task_id),
real_rows as (
  select h.task_id, h.update_action, h.updated, h.updated_by, h.state, h.assignee,
         row_number() over (partition by h.update_action order by h.updated, h.update_id) as occurrence
  from task_history_backtest.real_history h
  join task_history_backtest.task_plan t using (task_id)
  join bt using (task_id)
  where not t.on_replica or (h.updated >= bt.gap_start and h.updated < bt.gap_end)
), rebuilt_rows as (
  select p.task_id, p.update_action, p.updated, p.updated_by, p.state, p.assignee, p.confidence, p.rule,
         row_number() over (partition by p.update_action order by p.updated, p.plan_row_id) as occurrence
  from task_history_backtest.planned_row p
  join bt using (task_id)
)
select update_action,
       case when r.updated is null then 'EXTRA'
            when b.updated is null then 'MISSED'
            else 'paired' end as verdict,
       r.updated as real_time,
       b.updated as rebuilt_time,
       round(extract(epoch from (b.updated - r.updated))::numeric, 1) as off_s,
       case when r.updated is not null and b.updated is not null
            then r.updated_by is not distinct from b.updated_by end as same_user,
       case when r.updated is not null and b.updated is not null
            then r.state is not distinct from b.state end as same_state,
       case when r.updated is not null and b.updated is not null
            then coalesce(r.assignee, '') = coalesce(b.assignee, '') end as same_assignee,
       r.state as real_state, b.state as rebuilt_state,
       r.assignee as real_assignee, b.assignee as rebuilt_assignee,
       r.updated_by as real_user, b.updated_by as rebuilt_user,
       b.confidence, b.rule
from real_rows r
full outer join rebuilt_rows b using (task_id, update_action, occurrence)
order by coalesce(r.updated, b.updated), update_action;
```

For a task that existed before the back-test's gap, only the rows inside that gap are compared. Add what
the plan left out, and what App Insights gave it:

```sql
select 'issue' as what, event_time as at, event_kind as kind, issue as detail
from task_history_backtest.plan_issue where task_id = '<task-id>'
union all
select 'event', event_time, kind, 'actor ' || coalesce(actor, '-') || ', assignee ' || coalesce(assignee, '-')
from task_history_backtest.telemetry_event where task_id = '<task-id>'
order by at;
```

**2.4 Explain every difference.** Go line by line through 2.3. For each line that is not `paired` with
three times `true`, find it in this table. Use K1 in App Insights, with the back-test's dates, around
the time of the row.

| You see | Look for | Fine when | A fault when |
|---|---|---|---|
| `MISSED` `Claim`, `Unclaim`, `Assign…`, `AddWarning` | The request in K1 near `real_time` | There is no successful request: the sample dropped it | The request is there with `ok = True`. Then the tool had it and did not use it. The reason must be in the issue list above |
| `MISSED` row with the same action and the same `real_time` as the row above it | Nothing | It only repeats a row (search-index refresh). The creation pair is rebuilt, a third copy is not | |
| `MISSED` `Configure` or `MarkForReconfigure` in the middle of a task's life | `Re-configure task-id` or `Mark task-id` in K1 | The log line was dropped by the sample | The line is there |
| `MISSED` `AutoAssign`, `AutoUnassign`, `AutoUnassignAssign` in the middle of a task's life | The row beside it | A reconfiguration moved the assignee. The log line does not say so, so the tool rebuilds it as `Configure` with the old assignee, and you also see an `EXTRA` `Configure` at that time. A limit of the tool: count how often | |
| `MISSED` `Terminate`, `Complete` | The task's status in `task_plan`, and the issue list above | The task is `UNRESOLVED`, or the issue is `completer-unknown`, `complete-without-user` or `no-room-for-complete-row` | Neither |
| `EXTRA`, any action | The request in K1 at `rebuilt_time` | The request answered with success but changed nothing (for example a second claim by the same user), or a reconfigure line was logged and Task Management then left the task alone. Count these per action | You cannot find the reason. Stop and discuss |
| `paired`, `off_s` above 60 | `MISSED` or `EXTRA` lines of the same action in the same task | One is missing, so the later ones pair one place off. Compare by eye instead | The task has no missed or extra line of that action |
| `paired`, `same_user = false` | `rule` | It ends in `-assumed-assignee` or `-from-next-row`: the log line that names the user was dropped, and somebody else did it | The rule is a `…-request` rule. Then App Insights named another user than the replica |
| `paired`, `same_state` or `same_assignee = false` | Earlier lines of the task | A claim, unclaim or assign before it was missed, so the tool carried the older state on | Nothing before it was missed |

Write the count of each bucket on the [sign-off sheet](#sign-off-sheet). The buckets in the third
column are the limits listed under "What is not rebuilt" in the [README](../README.md#what-is-not-rebuilt).
A line that lands in the last column is a finding.

---

## Level 3. One task per scenario, through all four sources

Now the real gap. There is no answer key here, so each task is checked against the sources the plan was
made from, read by you and not by the tool.

### 3.1 Find out which scenarios your plan contains

Run on **WORK**. Each line is one shape of plan, with the number of tasks that have it and two examples.
`:E` is exact (from the primary), `:O` observed (App Insights), `:I` inferred (a rule).

```sql
select on_replica, shape, count(*) as tasks,
       round(100.0 * count(*) / sum(count(*)) over (), 1) as percent,
       min(task_id) as example_1, max(task_id) as example_2
from (select t.task_id, t.on_replica,
             string_agg(p.update_action || ':' || left(p.confidence, 1), ' > '
                        order by p.updated, p.plan_row_id) as shape
      from task_history_restore.task_plan t
      join task_history_restore.planned_row p using (task_id)
      group by t.task_id, t.on_replica) shapes
group by on_replica, shape
order by tasks desc
limit 40;
```

Check two tasks of every shape from the top down until `percent` adds up to about 90. Then read the
rest of the list for shapes that make no sense as a task's life (a `Claim` after a `Complete`, two
`Terminate` rows) and check those as well.

To get tasks for one shape, or for one rule, one issue or one outcome:

```sql
-- three tasks that have a row with a given rule (applied ones first)
select p.task_id, t.status, t.on_replica
from task_history_restore.planned_row p
join task_history_restore.task_plan t using (task_id)
where p.rule = 'claim-request'
group by p.task_id, t.status, t.on_replica
order by (t.status = 'APPLIED') desc, md5(p.task_id)
limit 3;
```

```sql
-- three tasks with a given issue
select task_id, event_kind, event_time
from task_history_restore.plan_issue
where issue = 'event-after-task-closed'
order by md5(task_id)
limit 3;
```

```sql
-- three tasks with a given outcome
select task_id, on_replica, detail
from task_history_restore.task_plan
where status = 'UNRESOLVED'
order by md5(task_id)
limit 3;
```

### 3.2 The file of one task

Do these six steps for every task you check. Steps 1 to 4 run on **WORK**.

**Step 1. The verdict.**

```sql
select t.status, t.on_replica, t.planned_rows, t.detail, a.applied_at, a.seeded, a.synced
from task_history_restore.task_plan t
left join task_history_restore.applied_task a using (task_id)
where t.task_id = '<task-id>';
```

**Step 2. The rows the plan wants to insert.**

```sql
select updated, update_action, updated_by, state, assignee, termination_reason,
       confidence, rule, template, base_update_id, snapshot_row
from task_history_restore.planned_row
where task_id = '<task-id>'
order by updated, plan_row_id;
```

**Step 3. The primary's row as SNAPSHOT read it.**

```sql
select data ->> 'created' as created,
       data ->> 'state' as state,
       data ->> 'assignee' as assignee,
       data ->> 'auto_assigned' as auto_assigned,
       data ->> 'last_updated_timestamp' as last_updated_timestamp,
       data ->> 'last_updated_action' as last_updated_action,
       data ->> 'last_updated_user' as last_updated_user,
       data ->> 'termination_reason' as termination_reason,
       data ->> 'termination_process' as termination_process,
       data ->> 'last_reconfiguration_time' as last_reconfiguration_time
from task_history_restore.primary_task
where task_id = '<task-id>';
```

**Step 4. Every App Insights record, and what the plan did with it.**

```sql
select e.event_time, e.kind, e.actor, e.assignee,
       case when e.event_time < timestamp '2026-11-10 19:58:01' then 'before the gap'
            when e.event_time >= case when t.on_replica then timestamp '2026-11-16 17:13:05'
                                      else (select value::timestamp
                                            from task_history_restore.setting where name = 'as_of') end
                 then 'after the window'
            else 'inside' end as in_window,
       (select string_agg(p.update_action || ' [' || p.rule || ']', ', ')
        from task_history_restore.planned_row p
        where p.task_id = e.task_id and p.updated = e.event_time) as became_row,
       (select string_agg(i.issue, ', ')
        from task_history_restore.plan_issue i
        where i.task_id = e.task_id and i.event_time = e.event_time) as left_out_because,
       (select string_agg(h.update_action || ' at ' || h.updated, ', ' order by h.updated)
        from cft_task_db.task_history h
        where h.task_id = e.task_id
          and h.updated >= e.event_time
          and h.updated <= e.event_time + interval '1 minute'
          and not exists (select 1 from task_history_restore.applied_row r
                          where r.update_id = h.update_id and r.via = 'INSERT')) as real_row_within_1_minute
from task_history_restore.telemetry_event e
join task_history_restore.task_plan t using (task_id)
where e.task_id = '<task-id>'
order by e.event_time;
```

Every line that is `inside` must have exactly one explanation:

| Explanation | Meaning |
|---|---|
| `became_row` | The record was turned into a history row at exactly its time |
| `left_out_because` | The plan could not use it, and says why |
| `real_row_within_1_minute` | A real row of the replica (or the primary's current row) was stamped within a minute after the request. It is that change, so it is not planned again. This column is only filled for tasks the trial has applied. For other tasks look on the replica in step 6 |

Two kinds need no explanation of their own. An `INITIATION` never becomes a row: it gives the first row
its time, so `became_row` shows the `Configure` pair at the earliest initiation. A `RECONFIGURE` within a
minute of another one, or of the primary's `last_reconfiguration_time`, is the same reconfiguration. A
line that is `before the gap` or `after the window` is not the tool's business.

An `inside` line with no explanation at all is a **missed** row. A line with two is an **extra** row.

**Step 5. App Insights, read by you.** Run K1 for the task on **APP INSIGHTS**. Compare it with step 4:
every successful request of the seven kinds in K1 must be a line in step 4, at the same time. Then judge
each planned row of step 2 with this table.

| `rule` of the row | Must be true |
|---|---|
| `initiation-request` | K1 shows a successful `POST …/initiation` at exactly `updated`. If there are several, it is the earliest |
| `task-created-time` | K1 shows no successful initiation. `updated` is `created` of step 3 |
| `claim-request`, `unclaim-request`, `complete-request`, `cancel-request` | K1 shows that request at exactly `updated`, and its `Task Action:` line names `updated_by` as the user |
| `assign-request` | The same, and the line's `assignee` is the row's `assignee`. The action name follows [the assign table](#the-assign-table) |
| `claim-user-from-next-row`, `unclaim-user-assumed-assignee`, `complete-user-assumed-assignee` | K1 shows the request at `updated`, but no `Task Action:` line with the same `operation_Id`. The user is the assignee of the next exact row, or the assignee at that moment |
| `notes-request` | K1 shows a successful `POST …/notes` at `updated`. The row is `AddWarning`, by the system user, with state and assignee unchanged |
| `mark-log-line`, `reconfigure-log-line` | K1 shows `Mark task-id …` or `Re-configure task-id …` at `updated`. By the system user |
| `primary-last-reconfiguration-time` | `updated` is `last_reconfiguration_time` of step 3 |
| `complete-before-terminate` | The `Terminate` row after it (step 3, or a real row on the replica) has termination reason `completed`. No `Complete` or `Cancel` row comes before it. `updated` is one minute before that `Terminate` row, or halfway to it when the row before leaves less than a minute. `updated_by` and `assignee` are the assignee of the `Terminate` row |
| `primary-current-row`, `creation-row-pair` | Time, action, user, state and assignee are those of step 3 |

**Step 6. The replica and the primary, as they are now.** Run on **REPLICA**:

```sql
select update_id, updated, update_action, updated_by, state, assignee, termination_reason
from cft_task_db.task_history
where task_id = '<task-id>'
order by updated, update_id;
```

```sql
select task_id, state, assignee, last_updated_timestamp, last_updated_action
from cft_task_db.tasks
where task_id = '<task-id>';
```

Run on **PRIMARY**:

```sql
select task_id, created, state, assignee, auto_assigned, termination_reason,
       last_updated_timestamp, last_updated_action, last_updated_user, last_reconfiguration_time
from cft_task_db.tasks
where task_id = '<task-id>';
```

Must be true:

- `on_replica` of step 1 is `true` exactly when the replica has a `tasks` row.
- For a task the replica has: its history has a hole where the gap is, and every planned row of step 2
  falls into that hole. No planned row has the action and nearly the time of a row that is already there.
- `base_update_id` of step 2 is the replica's last row before that planned row. Normally this is its
  last row before the gap.
- For a task the replica lacks: it has no history there either.
- The primary's row is the one of step 3. If `last_updated_timestamp` is later now, the task changed
  after the snapshot, and the next round of SNAPSHOT, EXTRACT, PLAN will see it.

### 3.3 The scenarios, and what each one must look like

Find tasks with the queries of 3.1. "System" is the system user of check 1.9. "U" is a user.

| # | Scenario | Find it by | The plan must be | Check in particular |
|---|---|---|---|---|
| S1 | New task, whole life seen | Shape `Configure:O > Configure:O > Claim:O > Complete:O > Terminate:E`, `on_replica = false` | Two identical `Configure` rows by System at the initiation time, state `UNASSIGNED`. `Claim` by U, `ASSIGNED`, assignee U. `Complete` by U, `COMPLETED`. `Terminate` from the primary. All `template = SNAPSHOT` | K1 shows exactly these four requests. The replica has nothing for the task |
| S2 | New task, App Insights kept nothing | Shape `Configure:I > Configure:I > Complete:I > Terminate:E` | `Configure` pair at `created`. `Complete` one minute before `Terminate`, by the primary's assignee | K1 shows no successful request for the task. If it shows one, EXTRACT missed it |
| S3 | New task, the claim was dropped | A `Complete` row with an assignee and no `Claim` or `Assign` row before it | `Complete` carries the assignee the primary shows | Known limit: the task's first-assigned time will be its completion time. Accept it knowingly |
| S4 | New task, never touched | Rule `creation-row-pair` | Two rows, both the primary's current row, both `EXACT` | Step 3 shows action `Configure` or `AutoAssign` and no `last_reconfiguration_time` |
| S5 | New task, auto-assigned | Action `AutoAssign` | First two rows `AutoAssign`, `ASSIGNED`, with an assignee | Where the assignee comes from: the primary if nothing changed it, otherwise the actor of the first unclaim. If it could not be known, the task is `UNRESOLVED` with `auto-assignee-unknown` |
| S6 | Existing task, changed in the gap | `on_replica = true`, rows with `template = BASE` | Rows only inside the gap. `base_update_id` is the replica's last row before the planned row | Step 6: the rows fill the hole and repeat nothing |
| S7 | Existing task, closed in the gap | `on_replica = true`, last row `Terminate:E` | `Complete` (observed or inferred), then `Terminate` from the primary | After the trial `synced = true`: the replica's stale `tasks` row was brought up to date |
| S8 | Request the replica already has | Query below | No row for it | Step 6: the replica has a row of that action, stamped up to a minute after the request |
| S9 | Reconfiguration | Rules `mark-log-line`, `reconfigure-log-line`, `primary-last-reconfiguration-time` | `MarkForReconfigure`, then `Configure`, by System. The `Configure` row and the rows after it have `template = SNAPSHOT` | K3 shows the lines. Two lines within a minute are one row. A line within a minute of the primary's `last_reconfiguration_time` is replaced by that exact time |
| S10 | Warning | Rule `notes-request` | `AddWarning` by System, state and assignee unchanged | K1 shows `POST …/notes` |
| S11 | Assign, every variant | Rule `assign-request`, one task per action | Action as in [the assign table](#the-assign-table) | The three users in the `Task Action: Assign` line |
| S12 | Cancel | Rule `cancel-request` | `Cancel`, `CANCELLED`, by the user of the log line. Assignee unchanged. Then `Terminate` from the primary | A cancel whose log line was dropped gives the issue `cancel-without-user` and no `Cancel` row. Known limit |
| S13 | User not in App Insights | Rules ending in `-from-next-row` or `-assumed-assignee` | The row exists, `INFERRED` | K1 shows the request, and no `Task Action:` line with its `operation_Id` |
| S14 | Could not be planned | `status = 'UNRESOLVED'`, one per `detail` | No rows | `history-without-task-row`: the replica has history and no `tasks` row. `missing-on-replica-but-created-after-gap`: `created` is not before gap-end. `auto-assignee-unknown`: see S5 |
| S15 | Evidence left out | One task per `issue` of REPORT table 4 | No row for that record | The reason is true. For `event-after-task-closed`: the task was closed before the request. For `event-after-last-update`: the request is later than the primary's last change, so it changed nothing |
| S16 | The edges of the gap | Query below | Nothing before gap-start or, for a task the replica has, from gap-end on | Step 6, rows in the ten minutes around each edge: none is doubled, none is missing |

S1, S2, S3, S6, S7, S8, S13 and S16 are the must-do set. Do the others when 3.1 shows the plan has them.

For S8, tasks with requests inside the gap and nothing to do:

```sql
select t.task_id, count(*) as requests_in_gap
from task_history_restore.task_plan t
join task_history_restore.telemetry_event e using (task_id)
where t.status = 'NOTHING_TO_DO'
  and t.on_replica
  and e.kind <> 'INITIATION'
  and e.event_time >= timestamp '2026-11-10 19:58:01'
  and e.event_time <  timestamp '2026-11-16 17:13:05'
group by t.task_id
order by requests_in_gap desc, md5(t.task_id)
limit 5;
```

For S16, the first and the last planned rows of tasks the replica has:

```sql
(select 'first' as edge, p.task_id, p.updated, p.update_action, p.rule
 from task_history_restore.planned_row p
 join task_history_restore.task_plan t using (task_id)
 where t.on_replica
 order by p.updated
 limit 5)
union all
(select 'last', p.task_id, p.updated, p.update_action, p.rule
 from task_history_restore.planned_row p
 join task_history_restore.task_plan t using (task_id)
 where t.on_replica
 order by p.updated desc
 limit 5)
order by updated;
```

### 3.4 Worked case: a task created and completed inside the gap

The replica never had such a task, so every row of it is rebuilt. Where App Insights keeps a small
sample, as on AAT, most of these tasks have no record there at all, and most of the others have no
initiation record. That is normal. You cannot look every row up, so you do two things:

- check each row against the source it rests on, which the row's `rule` names;
- for the two rows that are estimates, check the rule itself on tasks where the truth is known.

**Pick the tasks, the best documented first.** Run on **WORK**:

```sql
with lives as (
  select p.task_id,
         string_agg(p.update_action || ':' || p.rule, ' > ' order by p.updated, p.plan_row_id) as shape,
         count(*) filter (where p.confidence = 'OBSERVED') as rows_from_app_insights
  from task_history_restore.planned_row p
  join task_history_restore.task_plan t using (task_id)
  join task_history_restore.primary_task s using (task_id)
  where not t.on_replica
    and (s.data ->> 'created')::timestamp >= timestamp '2026-11-10 19:58:01'
    and (s.data ->> 'last_updated_timestamp')::timestamp < timestamp '2026-11-16 17:13:05'
    and s.data ->> 'termination_reason' = 'completed'
  group by p.task_id)
select rows_from_app_insights, tasks_like_it, task_id, shape
from (select *, row_number() over (partition by shape order by md5(task_id)) as n,
             count(*) over (partition by shape) as tasks_like_it
      from lives) ranked
where n = 1
order by rows_from_app_insights desc, tasks_like_it desc;
```

Each line is one shape with one example task. Take the first three lines, which App Insights documents
best. Then take the first two lines with `rows_from_app_insights = 0`: they have the highest
`tasks_like_it` and are what most tasks look like. Do [the file](#32-the-file-of-one-task) for each, and
judge the rows with this table.

| Row | `rule` | Rests on | It is right when |
|---|---|---|---|
| The first two rows | `initiation-request` | The initiation request | K1 shows a successful `POST …/initiation` at exactly `updated` |
| The first two rows | `task-created-time` | `created` on the primary. An estimate | `updated` is `created` of step 3, and K1 shows no initiation. Then check A |
| `Claim`, `Unclaim`, `Assign…` | ends in `-request` | The request | K1 shows it at exactly `updated`. Its `Task Action:` line names `updated_by` |
| `Complete` | `complete-request` | The request | The same |
| `Complete` | `complete-before-terminate` | One minute before `Terminate`. An estimate | The last row says `completed`, `updated_by` is the primary's assignee, and K1 shows no complete. Then check B |
| `Terminate`, the last row | `primary-current-row` | The primary's row as it is today. Exact | Step 6 on PRIMARY: time, action, user, state, assignee and reason are the same |

Two things can be missing, and both are correct:

- **No `Claim` row, but `Complete` has an assignee.** The claim left no record. This is S3.
- **No `Complete` row, although the last row says `completed`.** The primary shows no assignee, so the
  plan cannot say who completed the task. It notes `completer-unknown` and writes no row. Whether a
  healthy task of this kind has a `Complete` row is check C.

**Check A. Is `created` a good time for the first row?** A new task that nobody touched is the answer
key: the primary's current row is still its first row, with the exact time. Run on **WORK**:

```sql
select count(*) as tasks,
       round(percentile_cont(0.5) within group (order by late_by)::numeric, 3) as median_s,
       round(percentile_cont(0.95) within group (order by late_by)::numeric, 3) as p95_s,
       round(max(late_by)::numeric, 1) as max_s,
       count(*) filter (where late_by > 60) as over_a_minute,
       count(*) filter (where late_by < 0) as before_created
from (select extract(epoch from (s.data ->> 'last_updated_timestamp')::timestamp
                                - (s.data ->> 'created')::timestamp) as late_by
      from task_history_restore.primary_task s
      join task_history_restore.task_plan t using (task_id)
      where not t.on_replica
        and s.data ->> 'last_updated_action' in ('Configure', 'AutoAssign')
        and s.data ->> 'last_reconfiguration_time' is null) untouched;
```

Expect: `p95_s` of a few seconds at most, and `before_created` 0. The first row then lands on the right
day and the right minute, which is all the reports use. `over_a_minute` counts tasks whose initiation
was late. For those the estimate is early by that much.

**Check B. Is one minute before `Terminate` a good time for `Complete`?** Tasks whose complete request
App Insights kept are the answer key. Run on **WORK**:

```sql
select count(*) as tasks,
       round(percentile_cont(0.5) within group (order by gap_s)::numeric, 1) as median_s,
       round(percentile_cont(0.95) within group (order by gap_s)::numeric, 1) as p95_s,
       round(max(gap_s)::numeric, 1) as max_s
from (select extract(epoch from z.updated - c.updated) as gap_s
      from task_history_restore.planned_row c
      join task_history_restore.planned_row z using (task_id)
      where c.rule = 'complete-request'
        and z.rule = 'primary-current-row'
        and z.update_action = 'Terminate') seen;
```

Expect: a median near one minute and a `p95_s` of a few minutes. The estimated `Complete` rows are then
off by minutes at most. If `p95_s` is hours, the rule does not fit this environment: stop and discuss.

**Check C. Does a task closed as completed, with no assignee, have a `Complete` row?** Healthy tasks
created in the six days after the gap are the answer key. Run on **REPLICA**:

```sql
select count(*) as tasks, count(*) filter (where has_complete_row) as with_complete_row
from (select h.task_id, bool_or(h.update_action = 'Complete') as has_complete_row
      from cft_task_db.task_history h
      where h.created >= timestamp '2026-11-16 17:13:05' + interval '10 minutes'
        and h.created <  timestamp '2026-11-16 17:13:05' + interval '6 days'
      group by h.task_id
      having bool_or(h.update_action = 'Terminate' and h.termination_reason = 'completed'
                     and h.assignee is null)) closed;
```

Expect: `with_complete_row` is 0 or close to it. Writing no `Complete` row is then right. If most of
them have one, every rebuilt task with the issue `completer-unknown` lacks a `Complete` row, and its
report record has no completion date. Count them with REPORT table 4 and decide whether that is
acceptable.

### The assign table

How Task Management names an assign. "Old" is the assignee before, and only counts when the task was
`ASSIGNED`. "Assigner" is the `user` of the log line, "new" its `assignee`.

| Old | New | Action |
|---|---|---|
| nobody | the assigner | `Claim` |
| nobody | somebody else | `Assign` |
| the assigner | nobody | `Unclaim` |
| somebody else | nobody | `Unassign` |
| somebody else | the assigner | `UnassignClaim` |
| the assigner | somebody else | `UnclaimAssign` |
| somebody else | a third user | `UnassignAssign` |
| nobody | nobody | No row. Issue `assign-without-effect` |
| U | U again | No row. Issue `assign-without-effect` |

---

## Level 4. The trial result on the local replica

The plan can be perfect and the write still wrong. Here you look at what the trial APPLY left in the
local replica: the history as a whole, and the report records computed from it. The local replica sits
in the same database as the work schemas, so one query can read both. Everything runs on **WORK** unless
marked.

The rows the trial wrote have an `update_id` above 1,000,000,000. The rows it copied from the AAT
replica kept their own, far smaller ids.

**4.1 The write keeps its own rules.** One query, each line counts what breaks one rule.

```sql
-- expect 0 on every line
select 'a. audited row that is not in the history' as rule_broken, count(*) as violations
from task_history_restore.applied_row r
left join cft_task_db.task_history h using (update_id)
where h.update_id is null
union all
select 'b. trial row numbered like a replica row', count(*)
from task_history_restore.applied_row r
where r.update_id <= 1000000000
union all
select 'c. rows written differ from rows planned', count(*)
from task_history_restore.task_plan t
join task_history_restore.applied_task a using (task_id)
where t.status = 'APPLIED'
  and t.planned_rows <> (select count(*) from task_history_restore.applied_row r
                         where r.task_id = t.task_id)
union all
select 'd. applied task without a tasks row', count(*)
from task_history_restore.applied_task a
left join cft_task_db.tasks k using (task_id)
where k.task_id is null
union all
select 'e. created or updated task whose row is not the primary''s', count(*)
from task_history_restore.applied_task a
join task_history_restore.primary_task s using (task_id)
join cft_task_db.tasks k using (task_id)
where (a.seeded or a.synced)
  and (k.last_updated_timestamp <> (s.data ->> 'last_updated_timestamp')::timestamp
       or k.state is distinct from s.data ->> 'state'
       or k.assignee is distinct from s.data ->> 'assignee')
union all
select 'f. last history row is not the task''s last change', count(*)
from task_history_restore.applied_task a
join cft_task_db.tasks k using (task_id)
cross join lateral (select h.updated, h.update_action
                    from cft_task_db.task_history h
                    where h.task_id = k.task_id
                    order by h.updated desc, h.update_id desc
                    limit 1) last_row
where last_row.updated <> k.last_updated_timestamp
   or last_row.update_action is distinct from k.last_updated_action
union all
select 'g. history does not start with a creation row', count(*)
from task_history_restore.applied_task a
cross join lateral (select h.update_action, h.state
                    from cft_task_db.task_history h
                    where h.task_id = a.task_id
                    order by h.updated, h.update_id
                    limit 1) first_row
where not ((first_row.update_action = 'Configure' and first_row.state = 'UNASSIGNED')
        or (first_row.update_action = 'AutoAssign' and first_row.state = 'ASSIGNED'))
union all
select 'h. created task without a report record', count(*)
from task_history_restore.applied_task a
left join cft_task_db.reportable_task r using (task_id)
where a.seeded and r.task_id is null
union all
select 'i. task lost the report record it had', count(*)
from task_history_restore.applied_task a
left join cft_task_db.reportable_task r using (task_id)
where a.reportable_task_before is not null and r.task_id is null
union all
select 'j. row copied from a base row differs from it in other columns', count(*)
from task_history_restore.planned_row p
join task_history_restore.task_plan t on t.task_id = p.task_id and t.status = 'APPLIED'
join cft_task_db.task_history n
  on n.task_id = p.task_id and n.updated = p.updated and n.update_action = p.update_action
join task_history_restore.applied_row r on r.update_id = n.update_id and r.via = 'INSERT'
join cft_task_db.task_history b on b.update_id = p.base_update_id
where p.template = 'BASE'
  and (to_jsonb(n) - '{update_id,updated,updated_by,update_action,state,assignee,termination_reason,termination_process,last_reconfiguration_time,reconfigure_request_time,notes,has_warnings}'::text[])
   <> (to_jsonb(b) - '{update_id,updated,updated_by,update_action,state,assignee,termination_reason,termination_process,last_reconfiguration_time,reconfigure_request_time,notes,has_warnings}'::text[])
union all
select 'k. row built from the primary differs from it in other columns', count(*)
from task_history_restore.planned_row p
join task_history_restore.task_plan t on t.task_id = p.task_id and t.status = 'APPLIED'
join task_history_restore.primary_task s on s.task_id = p.task_id
join cft_task_db.task_history n
  on n.task_id = p.task_id and n.updated = p.updated and n.update_action = p.update_action
join task_history_restore.applied_row r on r.update_id = n.update_id
where p.template = 'SNAPSHOT'
  and (n.task_name, n.task_type, n.case_id, n.jurisdiction, n.location, n.role_category, n.work_type)
      is distinct from
      (s.data ->> 'task_name', s.data ->> 'task_type', s.data ->> 'case_id', s.data ->> 'jurisdiction',
       s.data ->> 'location', s.data ->> 'role_category', s.data ->> 'work_type')
union all
select 'l. more than one open assignment for a task', count(*)
from (select task_id from cft_task_db.task_assignments
      where assignment_end is null
        and task_id in (select task_id from task_history_restore.applied_task)
      group by task_id having count(*) > 1) tasks
order by 1;
```

Expect: 0 on every line. Three lines can be above 0 for a reason, so look at the tasks before you call
it a fault:

- **c** counts a task where replication delivered the primary's current row between PLAN and APPLY, and
  any task applied twice. It is exact only for the first APPLY after a PLAN.
- **f** and **g** also count tasks that were already wrong on the AAT replica before the tool touched
  them. For such a task, the rows that break the rule have an `update_id` below 1,000,000,000.

**4.2 No rebuilt row sits next to the real row it repeats.** This is the hunt for **extra** rows in the
real gap. It lists every row the trial inserted that has a real row of the same action within five
minutes.

```sql
select n.task_id, n.update_action,
       h.updated as real_time, n.updated as rebuilt_time, n.updated - h.updated as rebuilt_minus_real,
       h.updated_by as real_user, n.updated_by as rebuilt_user
from task_history_restore.applied_row r
join cft_task_db.task_history n on n.update_id = r.update_id
join cft_task_db.task_history h
  on h.task_id = n.task_id
 and h.update_action = n.update_action
 and h.update_id <> n.update_id
 and h.updated between n.updated - interval '5 minutes' and n.updated + interval '5 minutes'
where r.via = 'INSERT'
  and not exists (select 1 from task_history_restore.applied_row other where other.update_id = h.update_id)
order by abs(extract(epoch from (n.updated - h.updated)))
limit 50;
```

Expect: nothing, or only actions that really do repeat within minutes (`AddWarning`, a claim after an
unclaim by the same user). A line where `rebuilt_minus_real` is a negative minute or two, with the same
user, is one change written twice: the real row was stamped more than a minute after its request, which
is past `planning.match-tolerance`. Count them. A handful is the price of the one-minute rule. Many means
the tolerance is too short for this environment. Each doubled `Claim` or `Assign` also adds one to the
task's `number_of_reassignments`.

**4.3 Every App Insights record of an applied task is accounted for.** Step 4 of Level 3, for all
applied tasks at once.

```sql
select e.kind, count(*) as unexplained, min(e.task_id) as example
from task_history_restore.telemetry_event e
join task_history_restore.task_plan t using (task_id)
where t.status = 'APPLIED'
  and e.kind <> 'INITIATION'
  and e.event_time >= timestamp '2026-11-10 19:58:01'
  and e.event_time < case when t.on_replica then timestamp '2026-11-16 17:13:05'
                          else (select value::timestamp
                                from task_history_restore.setting where name = 'as_of') end
  and not exists (select 1 from task_history_restore.planned_row p
                  where p.task_id = e.task_id and p.updated = e.event_time)
  and not exists (select 1 from task_history_restore.plan_issue i
                  where i.task_id = e.task_id and i.event_time = e.event_time)
  and not exists (select 1 from task_history_restore.planned_row p
                  where p.task_id = e.task_id and p.snapshot_row
                    and p.updated >= e.event_time and p.updated <= e.event_time + interval '1 minute')
  and not exists (select 1 from cft_task_db.task_history h
                  where h.task_id = e.task_id
                    and h.updated >= e.event_time and h.updated <= e.event_time + interval '1 minute'
                    and not exists (select 1 from task_history_restore.applied_row r
                                    where r.update_id = h.update_id and r.via = 'INSERT'))
group by e.kind
order by unexplained desc;
```

Expect: nothing, or `RECONFIGURE` only (the second log line of one reconfiguration). Any other kind is a
record the plan dropped without saying why: open the example with [the file of one task](#32-the-file-of-one-task).

**4.4 What APPLY changed in the report records.** For tasks that had a report record before, this
counts, column by column, how many tasks now show another value.

```sql
select kv.key as report_column, count(*) as tasks_changed
from task_history_restore.applied_task a
join cft_task_db.reportable_task r using (task_id)
cross join lateral jsonb_each(to_jsonb(r)) kv
where a.reportable_task_before is not null
  and kv.value is distinct from a.reportable_task_before -> kv.key
group by kv.key
order by tasks_changed desc;
```

| Column | Expected |
|---|---|
| `update_id`, `report_refresh_time` | Change for every task. The record is deleted and built again |
| `state`, `state_label`, `assignee`, `updated`, `updated_by`, `update_action`, `last_updated_date` | Change for tasks whose last change was in the gap |
| `termination_reason`, `termination_process`, `termination_process_label`, `final_state_label`, `outcome`, `agent_name` | Change for tasks closed in the gap. `outcome` and `agent_name` can also be filled in for old tasks: an older report function left them empty |
| `completed_date`, `completed_date_time`, `handling_time`, `handling_time_days`, `processing_time`, `processing_time_days`, `is_within_sla`, `due_date_to_completed_diff_days`, `due_date_to_completed_diff_time` | Change for tasks completed in the gap |
| `first_assigned_date`, `first_assigned_date_time`, `wait_time`, `wait_time_days`, `number_of_reassignments` | Change for tasks claimed or assigned in the gap. First-assigned moves earlier. A later value is a finding |
| `due_date_time`, `due_date`, priorities, `notes`, `has_warnings`, names of case, region or location | Change only for tasks reconfigured or warned in the gap |
| `task_id`, `created`, `created_date`, `case_id`, `jurisdiction`, `case_type_id` | **Must not appear** |

To see the tasks behind one column, with the value before and after:

```sql
select a.task_id,
       a.reportable_task_before ->> 'first_assigned_date_time' as before_apply,
       to_jsonb(r) ->> 'first_assigned_date_time' as after_apply
from task_history_restore.applied_task a
join cft_task_db.reportable_task r using (task_id)
where a.reportable_task_before is not null
  and to_jsonb(r) -> 'first_assigned_date_time'
      is distinct from a.reportable_task_before -> 'first_assigned_date_time'
order by md5(a.task_id)
limit 10;
```

**4.5 The report record is what the history says.** The replica computes the record from the history.
This computes the three main values again, in plain SQL, and lists the tasks where they differ.

```sql
-- expect no rows
with by_hand as (
  select h.task_id,
         min(h.updated) filter (where h.assignee is not null and h.assignee <> '') as first_assigned,
         max(h.updated) filter (where h.update_action = 'Complete') as completed,
         greatest(count(*) filter (where h.update_action in
                    ('Claim', 'Assign', 'AutoAssign', 'UnassignAssign', 'UnassignClaim',
                     'UnclaimAssign', 'AutoUnassignAssign')) - 1, 0) as reassignments
  from cft_task_db.task_history h
  where h.task_id in (select task_id from task_history_restore.applied_task)
  group by h.task_id
)
select r.task_id,
       r.first_assigned_date_time, b.first_assigned,
       r.completed_date, b.completed::date as completed,
       r.number_of_reassignments, b.reassignments
from cft_task_db.reportable_task r
join by_hand b using (task_id)
where r.first_assigned_date_time is distinct from b.first_assigned
   or r.completed_date is distinct from b.completed::date
   or r.number_of_reassignments is distinct from b.reassignments
limit 50;
```

Each pair of columns shows the record's value, then the value worked out from the history.

**4.6 Rebuilt tasks look like healthy tasks.** The lives of the tasks the trial created, as shapes.
Run on **WORK**:

```sql
select shape, count(*) as tasks, round(100.0 * count(*) / sum(count(*)) over (), 1) as percent
from (select h.task_id, string_agg(h.update_action, ' > ' order by h.updated, h.update_id) as shape
      from cft_task_db.task_history h
      join task_history_restore.applied_task a using (task_id)
      where a.seeded
      group by h.task_id) lives
group by shape
order by tasks desc
limit 20;
```

The lives of tasks created in the six days after the gap, which replication delivered by itself. Run on
**REPLICA**:

```sql
select shape, count(*) as tasks, round(100.0 * count(*) / sum(count(*)) over (), 1) as percent
from (select h.task_id, string_agg(h.update_action, ' > ' order by h.updated, h.update_id) as shape
      from cft_task_db.task_history h
      where h.created >= timestamp '2026-11-16 17:13:05' + interval '10 minutes'
        and h.created <  timestamp '2026-11-16 17:13:05' + interval '6 days'
      group by h.task_id) lives
group by shape
order by tasks desc
limit 20;
```

Expect: the same shapes at the top of both lists, in about the same shares. The rebuilt tasks are a few
days older, so a few more of them are closed. Three more differences are expected, and each is a limit
you met in Level 2:

- Shapes without a `Claim` are more common in the rebuilt list (the sample dropped the claim).
- Shapes with a third `Configure` or a doubled later row are missing from the rebuilt list (rows that
  only repeat the row before them are not rebuilt).
- `AutoUnassign` and its relatives are missing (rebuilt as `Configure`).

A shape in the rebuilt list that never occurs in the healthy list is a finding. Open two of its tasks.

**4.7 One task, as the reports will see it.** For the tasks of Level 3. The history, old and new rows
together:

```sql
select h.updated, h.update_action, h.updated_by, h.state, h.assignee, h.termination_reason,
       coalesce(r.via, 'replica') as written_by, h.update_id
from cft_task_db.task_history h
left join task_history_restore.applied_row r using (update_id)
where h.task_id = '<task-id>'
order by h.updated, h.update_id;
```

`written_by` is `replica` for a row copied from AAT, `INSERT` for a row the tool inserted, `TRIGGER` for
the row the replica's own trigger wrote when the `tasks` row was created or brought up to date. Read it
top to bottom as the life of a task. It must make sense: created first, never assigned to two people at
once, nothing but `Terminate` after it was closed.

Its report record, next to what it was before:

```sql
select kv.key as report_column,
       a.reportable_task_before ->> kv.key as before_apply,
       kv.value #>> '{}' as after_apply
from task_history_restore.applied_task a
join cft_task_db.reportable_task r using (task_id)
cross join lateral jsonb_each(to_jsonb(r)) kv
where a.task_id = '<task-id>'
  and kv.key in ('state', 'assignee', 'update_action', 'updated', 'created',
                 'first_assigned_date_time', 'wait_time', 'number_of_reassignments',
                 'completed_date', 'handling_time', 'processing_time', 'is_within_sla',
                 'final_state_label', 'outcome', 'agent_name', 'termination_reason')
order by kv.key;
```

Work each value out from the history above and compare:

| Report column | By hand, from the history in time order |
|---|---|
| `state`, `assignee`, `update_action`, `updated` | The last row |
| `first_assigned_date_time` | `updated` of the first row that has an assignee |
| `wait_time` | `updated` of the first row with state `ASSIGNED`, minus `created`, in whole seconds. Empty if the task was never `ASSIGNED` |
| `number_of_reassignments` | The number of `Claim`, `Assign`, `AutoAssign`, `UnassignAssign`, `UnassignClaim`, `UnclaimAssign` and `AutoUnassignAssign` rows, minus one. Never below 0. The doubled `AutoAssign` creation row counts twice, as it does for healthy tasks |
| `completed_date` | The day of the last `Complete` row. `completed_date_time` holds that same day at midnight, not the time: the replica's function stores the date there, for healthy tasks as well |
| `handling_time` | `updated` of the last `Complete` row minus first assigned, in whole seconds |
| `processing_time` | `updated` of the last `Complete` row minus `created`, in whole seconds |
| `is_within_sla` | `Yes` when completed is not after `due_date_time` |
| `final_state_label` | `COMPLETED` after a `Complete` row, `USER_CANCELLED` after a `Cancel` row. Empty when the task only has a `Terminate` row |
| `outcome`, `agent_name` | `Completed` and who completed. `Cancelled` and who cancelled. For a task with only a `Terminate` row: `Cancelled` and the user of that row |

Its assignments:

```sql
select assignment_start, assignment_end, assignee, assignment_end_reason, assignment_id
from cft_task_db.task_assignments
where task_id = '<task-id>'
order by assignment_start;
```

One line per period somebody held the task. It starts at a `Claim`, `Assign` or `AutoAssign` row. It ends
at the next `Unclaim` (reason `UNCLAIMED`), `Unassign` (`UNASSIGNED`), reassignment (`REASSIGNED`),
`Complete` (`COMPLETED`), `Cancel` (`CANCELLED`) or `Terminate` (`TERMINATED`). A task whose claim was
dropped by the sample has no line at all.

**4.8 The copy in the local replica is faithful.** For two of your tasks that the replica has, run the
first query on **REPLICA** and the second on **WORK**.

```sql
select count(*) as history_rows, min(update_id) as first_id, max(update_id) as last_id, max(updated) as newest
from cft_task_db.task_history
where task_id = '<task-id>';
```

```sql
select count(*) as history_rows, min(update_id) as first_id, max(update_id) as last_id, max(updated) as newest
from cft_task_db.task_history
where task_id = '<task-id>' and update_id <= 1000000000;
```

Expect: the same four values, unless replication has delivered a new row since the trial.

---

## Level 5. ROLLBACK puts it back

ROLLBACK empties the audit, so remember what was applied before you run it. The helper table lives in a
schema of its own and the tool never looks at it. Everything runs on **WORK**.

**5.1 Before ROLLBACK, remember.**

```sql
create schema if not exists verify;
drop table if exists verify.before_rollback;
create table verify.before_rollback as
select a.task_id, a.seeded, a.synced, a.reportable_task_before, a.task_assignments_before,
       (select count(*) from cft_task_db.task_history h
        where h.task_id = a.task_id and h.update_id <= 1000000000) as replica_history_rows
from task_history_restore.applied_task a;
```

**5.2 Run ROLLBACK.**

```bash
./gradlew bootRun --args='--history-loader.command=ROLLBACK'
```

Expect the log line `Rolled back N tasks on the local replica …`, where N is the number of lines in
`verify.before_rollback`.

**5.3 After ROLLBACK, everything is as it was.**

```sql
-- expect 0 on every line
select 'a. the audit is not empty' as rule_broken,
       (select count(*) from task_history_restore.applied_task)
       + (select count(*) from task_history_restore.applied_row) as violations
union all
select 'b. a created task still has its tasks row', count(*)
from verify.before_rollback b join cft_task_db.tasks k using (task_id)
where b.seeded
union all
select 'c. a created task still has history', count(*)
from verify.before_rollback b join cft_task_db.task_history h using (task_id)
where b.seeded
union all
select 'd. a created task still has report records',
       (select count(*) from verify.before_rollback b
        join cft_task_db.reportable_task r using (task_id) where b.seeded)
       + (select count(*) from verify.before_rollback b
          join cft_task_db.task_assignments s using (task_id) where b.seeded)
union all
select 'e. an inserted row is left', count(*)
from verify.before_rollback b join cft_task_db.task_history h using (task_id)
where not b.seeded and not b.synced and h.update_id > 1000000000
union all
select 'f. a task has more or fewer replica rows than before', count(*)
from verify.before_rollback b
where not b.seeded
  and b.replica_history_rows <> (select count(*) from cft_task_db.task_history h
                                 where h.task_id = b.task_id and h.update_id <= 1000000000)
union all
select 'g. an updated task kept more than the row its update wrote', count(*)
from verify.before_rollback b
where b.synced and not b.seeded
  and (select count(*) from cft_task_db.task_history h
       where h.task_id = b.task_id and h.update_id > 1000000000) <> 1
union all
select 'h. a task lost the report record it had', count(*)
from verify.before_rollback b left join cft_task_db.reportable_task r using (task_id)
where not b.seeded and b.reportable_task_before is not null and r.task_id is null
order by 1;
```

Line g is by design: a `tasks` row that was brought up to date stays up to date, with the one history
row that update wrote. See [ROLLBACK](07-rollback.md).

**5.4 The report records are the old ones.**

```sql
select kv.key as report_column, count(*) as tasks_that_differ
from verify.before_rollback b
join cft_task_db.reportable_task r using (task_id)
cross join lateral jsonb_each(to_jsonb(r)) kv
where not b.seeded and not b.synced
  and b.reportable_task_before is not null
  and kv.value is distinct from b.reportable_task_before -> kv.key
group by kv.key
order by tasks_that_differ desc;
```

Expect: `report_refresh_time` only. `outcome` and `agent_name` may appear for old tasks, because
ROLLBACK runs the report function once and today's function fills them in. Anything else is a finding.

**5.5 Clean up, and plan again.**

```sql
drop schema verify cascade;
```

```bash
./gradlew bootRun --args='--history-loader.command=PLAN'
```

After the new PLAN, check 1.8 must give the numbers it gave before the trial, apart from what
replication delivered in between.

---

## Later, on the real replica

After the first `APPLY` with `apply.real-replica=true` and `apply.max-tasks=100`:

- Check 1.11, with `target` now `REPLICA`.
- Checks 4.1 to 4.5 need the history and the audit in one database, which they no longer are. Do 4.7 by
  hand instead for ten of the hundred tasks: take the `update_id`s from `applied_row` on **WORK** and read
  the history on **REPLICA**.
- Run PLAN again. Every task that was applied must now be `NOTHING_TO_DO`. A task that is `PLANNED`
  again has rows the plan does not recognise as its own, and a second APPLY would write them twice.

```sql
select t.status, count(*) as tasks
from task_history_restore.task_plan t
join task_history_restore.applied_task a using (task_id)
group by t.status;
```

## When a check fails

| Check | Most likely reason | Do |
|---|---|---|
| 1.2 far higher than 1.1 | The snapshot is old | SNAPSHOT, EXTRACT, PLAN again |
| 1.4 shows a hole, or 1.7 differs | EXTRACT stopped, or App Insights had not caught up | Run EXTRACT again. It loads only what is missing. If 1.7 still differs for an old hour, delete that hour's lines from `telemetry_chunk` and run EXTRACT again |
| 1.5 below ten minutes | EXTRACT ran right after SNAPSHOT | SNAPSHOT, wait ten minutes, EXTRACT, PLAN |
| 1.8 totals differ from the log | PLAN ran again since, or APPLY moved tasks on | Compare with the newest PLAN log line, and read `APPLIED` as `PLANNED` |
| 1.10 a | The gap dates in the queries are not the ones PLAN used | Check `application.yaml` and the run configuration |
| 1.10, any other line | A fault in PLAN | Keep the task ids. Do not APPLY to the replica |
| 2.1 many `extra` rows for one action | Requests that succeed without changing the task, or log lines written before Task Management decided | Open five with 2.3 and K1. Decide whether that action can be trusted |
| 2.1 `missed` far above the sample rate | Records are in App Insights but were not used | Open five with 2.3. The issue list says why |
| 4.1 c, f or g | Usually a task that was already odd on the replica | Look at the rows with small ids first |
| 4.2 many lines | Real rows are stamped later than one minute after the request | Discuss `planning.match-tolerance` |
| 4.4 a column that must not appear | The row template is wrong | A finding. Keep the task ids |
| 5.3 or 5.4 | A fault in ROLLBACK | A finding. Do not APPLY to the replica until it is understood |

## Sign-off sheet

Copy this into the ticket and fill it in.

| Level | Check | Result | Tasks looked at | Findings |
|---|---|---|---|---|
| 1 | 1.1 to 1.3 SNAPSHOT | | 3 | |
| 1 | 1.4 to 1.7 EXTRACT | | 2 hours | |
| 1 | 1.8 to 1.10 PLAN | | all | |
| 1 | 1.11 APPLY | | all | |
| 2 | 2.1 scoreboard: `extra` per action | | all | |
| 2 | 2.3 and 2.4: differences explained | | 12 | |
| 3 | Shapes covering 90% of tasks | | 2 per shape | |
| 3 | S1, S2, S3, S6, S7, S8, S13, S16 | | 2 each | |
| 3 | Other scenarios the plan contains | | 1 each | |
| 4 | 4.1 to 4.3 | | all | |
| 4 | 4.4 to 4.6 report records | | all | |
| 4 | 4.7 one task as the reports see it | | the Level 3 tasks | |
| 5 | 5.3 and 5.4 ROLLBACK | | all | |

A finding is anything this manual calls a fault, and any difference you could not explain. Limits listed
under "What is not rebuilt" in the [README](../README.md#what-is-not-rebuilt) are not findings, but
write down how often you met each.

---

Back to the [index](README.md)
