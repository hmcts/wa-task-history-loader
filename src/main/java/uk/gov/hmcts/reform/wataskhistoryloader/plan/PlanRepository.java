package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.stereotype.Repository;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.Mode;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.HistoryRow;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanIssue;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanSettings;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlannedRow;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskEvidence;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskPlan;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.TaskSnapshot;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryEvent;
import uk.gov.hmcts.reform.wataskhistoryloader.telemetry.TelemetryKind;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the evidence the plan needs, from the replica's own tables and from the work database, and stores the
 * plan in the work database. The replica is only read.
 */
@Repository
public class PlanRepository {

    private static final String IDS = "ids";

    private static final String EXISTING_ROWS = """
        with latest_before as (
          select distinct on (task_id) update_id
          from cft_task_db.task_history
          where task_id in (:ids) and updated < :gapStart
          order by task_id, updated desc, update_id desc)
        select task_id, update_id, updated, update_action, updated_by, state, assignee, termination_reason,
               termination_process, last_reconfiguration_time, reconfigure_request_time
        from cft_task_db.task_history
        where task_id in (:ids)
          and (updated >= :gapStart or update_id in (select update_id from latest_before))
        order by task_id, updated, update_id""";

    /** The fields the plan reasons about, read out of each task's row as the snapshot stored it. */
    private static final String SNAPSHOTS = """
        select s.task_id, t.*
        from primary_task s
        cross join lateral jsonb_to_record(s.data) as t(
          created timestamp, state text, assignee text, auto_assigned boolean, termination_reason text,
          termination_process text, last_updated_timestamp timestamp, last_updated_user text,
          last_updated_action text, last_reconfiguration_time timestamp, reconfigure_request_time timestamp)
        where s.task_id in (:ids)""";

    private final NamedParameterJdbcTemplate replicaJdbc;
    private final NamedParameterJdbcTemplate workJdbc;

    public PlanRepository(@Qualifier("replicaJdbc") NamedParameterJdbcTemplate replicaJdbc,
                          @Qualifier("workJdbc") NamedParameterJdbcTemplate workJdbc) {
        this.replicaJdbc = replicaJdbc;
        this.workJdbc = workJdbc;
    }

    /**
     * Removes the previous plan. What was already applied is recorded elsewhere and stays.
     */
    public void clearPlan() {
        workJdbc.getJdbcOperations().execute("truncate planned_row, task_plan, plan_issue restart identity");
    }

    public List<String> nextTaskIds(String afterTaskId, int limit) {
        return workJdbc.queryForList(
            "select task_id from primary_task where task_id > :after order by task_id limit :limit",
            Map.of("after", afterTaskId, "limit", limit), String.class);
    }

    /**
     * Gathers everything known about the given tasks.
     *
     * <p>In a back-test the replica's real history plays both the replica and the truth: rows inside the
     * gap are hidden, and a task whose history starts inside the gap is treated as one the replica never saw.
     */
    public Map<String, TaskEvidence> loadEvidence(List<String> taskIds, PlanSettings settings, Mode mode) {
        Map<String, TaskSnapshot> snapshots = snapshots(taskIds);
        Map<String, List<HistoryRow>> history = existingRows(taskIds, settings);
        Map<String, List<TelemetryEvent>> telemetry = telemetry(taskIds, settings);
        Map<String, LocalDateTime> replicaRows = mode == Mode.RESTORE ? replicaTaskRows(taskIds) : Map.of();

        Map<String, TaskEvidence> evidence = new HashMap<>();
        for (String taskId : taskIds) {
            List<HistoryRow> rows = history.getOrDefault(taskId, List.of());
            List<TelemetryEvent> events = telemetry.getOrDefault(taskId, List.of());
            TaskSnapshot snapshot = snapshots.get(taskId);
            evidence.put(taskId, mode == Mode.RESTORE
                ? new TaskEvidence(snapshot, replicaRows.containsKey(taskId), replicaRows.get(taskId), rows, events)
                : backtestEvidence(snapshot, rows, events, settings));
        }
        return evidence;
    }

    private static TaskEvidence backtestEvidence(TaskSnapshot snapshot, List<HistoryRow> realRows,
                                                 List<TelemetryEvent> events, PlanSettings settings) {
        boolean existedBeforeGap = realRows.stream().anyMatch(row -> row.updated().isBefore(settings.gapStart()));
        if (!existedBeforeGap) {
            return new TaskEvidence(snapshot, false, null, List.of(), events);
        }
        List<HistoryRow> visible = realRows.stream()
            .filter(row -> row.updated().isBefore(settings.asOf()))
            .filter(row -> row.updated().isBefore(settings.gapStart()) || !row.updated().isBefore(settings.gapEnd()))
            .toList();
        LocalDateTime replicaRowUpdated = visible.stream()
            .map(HistoryRow::updated)
            .max(Comparator.naturalOrder())
            .orElse(null);
        return new TaskEvidence(snapshot, true, replicaRowUpdated, visible, events);
    }

    private Map<String, TaskSnapshot> snapshots(List<String> taskIds) {
        Map<String, TaskSnapshot> snapshots = new HashMap<>();
        workJdbc.query(
            SNAPSHOTS, Map.of(IDS, taskIds),
            row -> {
                snapshots.put(row.getString("task_id"), new TaskSnapshot(
                    row.getString("task_id"), time(row, "created"), row.getString("state"),
                    row.getString("assignee"), row.getBoolean("auto_assigned"),
                    row.getString("termination_reason"), row.getString("termination_process"),
                    time(row, "last_updated_timestamp"), row.getString("last_updated_user"),
                    row.getString("last_updated_action"), time(row, "last_reconfiguration_time"),
                    time(row, "reconfigure_request_time")));
            });
        return snapshots;
    }

    private Map<String, LocalDateTime> replicaTaskRows(List<String> taskIds) {
        Map<String, LocalDateTime> updated = new HashMap<>();
        replicaJdbc.query(
            "select task_id, last_updated_timestamp from cft_task_db.tasks where task_id in (:ids)",
            Map.of(IDS, taskIds),
            row -> {
                updated.put(row.getString("task_id"), time(row, "last_updated_timestamp"));
            });
        return updated;
    }

    private Map<String, List<HistoryRow>> existingRows(List<String> taskIds, PlanSettings settings) {
        Map<String, List<HistoryRow>> rows = new HashMap<>();
        replicaJdbc.query(
            EXISTING_ROWS, Map.of(IDS, taskIds, "gapStart", settings.gapStart()),
            row -> {
                rows.computeIfAbsent(row.getString("task_id"), taskId -> new ArrayList<>()).add(new HistoryRow(
                    row.getLong("update_id"), time(row, "updated"), row.getString("update_action"),
                    row.getString("updated_by"), row.getString("state"), row.getString("assignee"),
                    row.getString("termination_reason"), row.getString("termination_process"),
                    time(row, "last_reconfiguration_time"), time(row, "reconfigure_request_time")));
            });
        return rows;
    }

    private Map<String, List<TelemetryEvent>> telemetry(List<String> taskIds, PlanSettings settings) {
        Map<String, List<TelemetryEvent>> events = new HashMap<>();
        workJdbc.query("""
            select kind, item_id, task_id, event_time, duration_ms, actor, assignee, operation_id, item_count
            from telemetry_event
            where task_id in (:ids) and event_time < :asOf
            order by task_id, event_time""",
            Map.of(IDS, taskIds, "asOf", settings.asOf()),
            row -> {
                events.computeIfAbsent(row.getString("task_id"), taskId -> new ArrayList<>()).add(new TelemetryEvent(
                    TelemetryKind.valueOf(row.getString("kind")), row.getString("item_id"),
                    row.getString("task_id"), time(row, "event_time"), row.getObject("duration_ms", Double.class),
                    row.getString("actor"), row.getString("assignee"), row.getString("operation_id"),
                    row.getInt("item_count")));
            });
        return events;
    }

    public void save(List<TaskPlan> plans) {
        workJdbc.batchUpdate("""
            insert into task_plan (task_id, on_replica, status, sync_task_row, planned_rows, detail)
            values (:taskId, :onReplica, :status, :syncTaskRow, :plannedRows, :detail)""",
            plans.stream().map(PlanRepository::taskPlanParameters).toArray(SqlParameterSource[]::new));

        workJdbc.batchUpdate("""
            insert into planned_row
              (task_id, updated, update_action, updated_by, state, assignee, termination_reason,
               termination_process, last_reconfiguration_time, reconfigure_request_time, template,
               base_update_id, snapshot_notes, snapshot_row, source, confidence, rule)
            values
              (:taskId, :updated, :action, :updatedBy, :state, :assignee, :terminationReason,
               :terminationProcess, :lastReconfigurationTime, :reconfigureRequestTime, :template,
               :baseUpdateId, :snapshotNotes, :snapshotRow, :source, :confidence, :rule)""",
            plans.stream().flatMap(plan -> plan.rows().stream())
                .map(PlanRepository::plannedRowParameters).toArray(SqlParameterSource[]::new));

        workJdbc.batchUpdate("""
            insert into plan_issue (task_id, issue, event_kind, event_time)
            values (:taskId, :issue, :eventKind, :eventTime)""",
            plans.stream().flatMap(plan -> plan.issues().stream())
                .map(PlanRepository::issueParameters).toArray(SqlParameterSource[]::new));
    }

    private static SqlParameterSource taskPlanParameters(TaskPlan plan) {
        return new MapSqlParameterSource()
            .addValue("taskId", plan.taskId())
            .addValue("onReplica", plan.onReplica())
            .addValue("status", plan.status().name())
            .addValue("syncTaskRow", plan.syncTaskRow())
            .addValue("plannedRows", plan.rows().size())
            .addValue("detail", plan.detail());
    }

    private static SqlParameterSource plannedRowParameters(PlannedRow row) {
        return new MapSqlParameterSource()
            .addValue("taskId", row.taskId())
            .addValue("updated", row.updated())
            .addValue("action", row.action())
            .addValue("updatedBy", row.updatedBy())
            .addValue("state", row.state())
            .addValue("assignee", row.assignee())
            .addValue("terminationReason", row.terminationReason())
            .addValue("terminationProcess", row.terminationProcess())
            .addValue("lastReconfigurationTime", row.lastReconfigurationTime())
            .addValue("reconfigureRequestTime", row.reconfigureRequestTime())
            .addValue("template", row.template().name())
            .addValue("baseUpdateId", row.baseUpdateId())
            .addValue("snapshotNotes", row.snapshotNotes())
            .addValue("snapshotRow", row.snapshotRow())
            .addValue("source", row.source().name())
            .addValue("confidence", row.confidence().name())
            .addValue("rule", row.rule());
    }

    private static SqlParameterSource issueParameters(PlanIssue issue) {
        return new MapSqlParameterSource()
            .addValue("taskId", issue.taskId())
            .addValue("issue", issue.issue())
            .addValue("eventKind", issue.eventKind())
            .addValue("eventTime", issue.eventTime());
    }

    private static LocalDateTime time(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toLocalDateTime();
    }
}
