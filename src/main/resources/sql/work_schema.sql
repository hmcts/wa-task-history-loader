-- Working tables of the task history loader. They live in the work database on the operator's machine,
-- never on the replica, so the whole work area can be inspected with plain SQL before anything is applied
-- and thrown away afterwards. Tables are created in the work schema the connection is set to.
--
-- Whole rows of the task tables are kept as JSON. The databases that own those tables turn them into
-- JSON and back, so this schema does not have to follow their columns.

create table if not exists setting (
  name  text primary key,
  value text not null
);

-- One row per App Insights time slice already loaded, so an interrupted extract resumes where it stopped.
create table if not exists telemetry_chunk (
  stream      text      not null,
  chunk_start timestamp not null,
  chunk_end   timestamp not null,
  rows_loaded integer   not null,
  loaded_at   timestamp not null default (now() at time zone 'utc'),
  primary key (stream, chunk_start, chunk_end)
);

-- One row per successful task request or log line found in App Insights.
create table if not exists telemetry_event (
  kind         text      not null,
  item_id      text      not null,
  task_id      text      not null,
  event_time   timestamp not null,
  actor        text,
  assignee     text,
  operation_id text,
  item_count   integer   not null default 1,
  primary key (kind, item_id)
);
create index if not exists telemetry_event_task_idx on telemetry_event (task_id, event_time);

-- The current row of every affected task, read from the primary (or, in a back-test, rebuilt from the
-- replica's history). data is the whole tasks row.
create table if not exists primary_task (
  task_id text primary key,
  data    jsonb not null
);

-- For CHECK: the state of every task the primary has changed since the gap started, and the time of that
-- task's last change. Rewritten by every CHECK run.
create table if not exists primary_task_state (
  task_id      text primary key,
  state        text,
  last_updated timestamp not null
);

-- What the plan decided for each task. Rewritten by every PLAN run.
create table if not exists task_plan (
  task_id       text primary key,
  on_replica    boolean not null,
  status        text    not null,
  planned_rows  integer not null,
  detail        text
);

-- The history rows to insert. Rewritten by every PLAN run.
create table if not exists planned_row (
  plan_row_id               bigserial primary key,
  task_id                   text      not null,
  updated                   timestamp not null,
  update_action             text      not null,
  updated_by                text,
  state                     text,
  assignee                  text,
  termination_reason        text,
  termination_process       text,
  last_reconfiguration_time timestamp,
  reconfigure_request_time  timestamp,
  template                  text      not null,
  base_update_id            integer,
  snapshot_notes            boolean   not null default false,
  snapshot_row              boolean   not null default false,
  confidence                text      not null,
  rule                      text      not null
);
create index if not exists planned_row_task_idx on planned_row (task_id, updated);

-- Columns an earlier version of the tool kept in the plan. A work area that version built is brought in
-- line here. Nothing is lost: the next PLAN run rewrites both tables.
alter table task_plan drop column if exists sync_task_row;
alter table planned_row drop column if exists source;

-- Evidence the plan could not use, with the reason. Why a task could not be planned is in task_plan.detail.
create table if not exists plan_issue (
  task_id    text not null,
  issue      text not null,
  event_kind text,
  event_time timestamp
);
create index if not exists plan_issue_task_idx on plan_issue (task_id);

-- Audit of what APPLY changed on the replica. Kept across PLAN runs; ROLLBACK works from these tables.
-- The two "before" columns hold the task's report records as they were before APPLY first touched it:
-- its reportable_task row, if it had one, and its task_assignments rows as an array.
create table if not exists applied_task (
  task_id                 text primary key,
  applied_at              timestamp not null default (now() at time zone 'utc'),
  seeded                  boolean   not null,
  synced                  boolean   not null,
  reportable_task_before  jsonb,
  task_assignments_before jsonb     not null
);

-- An earlier version of the tool could rebuild report records in two ways and noted here which one it used.
-- Nothing read the note, ROLLBACK included, so a work area that version built loses only that.
alter table applied_task drop column if exists rebuild_mode;

create table if not exists applied_row (
  update_id integer primary key,
  task_id   text not null,
  via       text not null
);
create index if not exists applied_row_task_idx on applied_row (task_id);

create table if not exists apply_failure (
  task_id   text      not null,
  failed_at timestamp not null default (now() at time zone 'utc'),
  step      text      not null,
  message   text      not null
);

-- The replica's real history rows of a back-test period, copied here to compare the plan with.
create table if not exists real_history (
  task_id       text    not null,
  update_id     integer not null,
  update_action text,
  updated       timestamp,
  updated_by    text,
  state         text,
  assignee      text
);
create index if not exists real_history_task_idx on real_history (task_id);

-- Accuracy of the last back-test, one row per action.
create table if not exists backtest_result (
  update_action        text primary key,
  real_rows            bigint not null,
  rebuilt_rows         bigint not null,
  matched_rows         bigint not null,
  median_time_error_s  double precision,
  p95_time_error_s     double precision,
  same_user_rows       bigint not null,
  same_state_rows      bigint not null,
  same_assignee_rows   bigint not null
);
