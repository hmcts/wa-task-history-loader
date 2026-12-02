package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.reform.wataskhistoryloader.apply.PlannedTask.HistoryRows;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.SettingRepository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * The work database's side of APPLY and ROLLBACK: the plan, made ready to send, and the audit of every task
 * the replica was changed for. ROLLBACK works from that audit alone.
 */
@Repository
class ApplyRepository {

    /** Tasks read from the work database at a time. */
    static final int PAGE_SIZE = 100;
    static final String CHANGED_SINCE_SNAPSHOT = "changed-since-snapshot";

    private static final String TASK_ID = "taskId";
    /** How a work area names the database it was applied to: the local replica, or the real one. */
    private static final String LOCAL = "LOCAL";
    private static final String REPLICA = "REPLICA";

    /**
     * Each planned history row becomes a document: the replica's row it copies, when its template is that
     * row, and the values laid over the copy. Those values are what the event changed; under them, a row not
     * copied from the replica takes the primary's whole row, and one that follows a warning its notes.
     */
    private static final String PLANNED_TASKS = """
        select t.task_id, t.on_replica, s.data as task_row,
               (s.data ->> 'last_updated_timestamp')::timestamp as snapshot_time,
               r.history_rows, r.history_row_count, r.snapshot_rows, r.snapshot_row_count
        from task_plan t
        join primary_task s on s.task_id = t.task_id
        cross join lateral (
          select coalesce(jsonb_agg(doc order by updated, plan_row_id) filter (where not snapshot_row), '[]')
                   as history_rows,
                 count(*) filter (where not snapshot_row) as history_row_count,
                 coalesce(jsonb_agg(doc order by updated, plan_row_id) filter (where snapshot_row), '[]')
                   as snapshot_rows,
                 count(*) filter (where snapshot_row) as snapshot_row_count
          from (select p.updated, p.plan_row_id, p.snapshot_row,
                       jsonb_build_object(
                         'base_update_id', case when p.template = 'BASE' then p.base_update_id end,
                         'values',
                         case when p.template = 'SNAPSHOT' then s.data
                              when p.snapshot_notes then jsonb_build_object(
                                'notes', s.data -> 'notes', 'has_warnings', s.data -> 'has_warnings')
                              else '{}'::jsonb end
                         || jsonb_build_object(
                              'task_id', p.task_id, 'state', p.state, 'assignee', p.assignee,
                              'termination_reason', p.termination_reason,
                              'termination_process', p.termination_process,
                              'last_reconfiguration_time', p.last_reconfiguration_time,
                              'reconfigure_request_time', p.reconfigure_request_time,
                              'updated_by', p.updated_by, 'updated', p.updated,
                              'update_action', p.update_action)) as doc
                from planned_row p
                where p.task_id = t.task_id) planned) r
        where t.status = 'PLANNED' and t.task_id > :after
        order by t.task_id
        limit :limit""";

    /**
     * Counts what {@link #PLANNED_TASKS} hands out, so it has the same join and the same filter.
     */
    private static final String COUNT_PLANNED = """
        select count(*)
        from task_plan t
        join primary_task s on s.task_id = t.task_id
        where t.status = 'PLANNED'""";

    private static final String APPLIED_TASKS = """
        select a.task_id, a.seeded, a.reportable_task_before, a.task_assignments_before,
               array(select r.update_id::bigint from applied_row r
                     where r.task_id = a.task_id and r.via = 'INSERT' order by r.update_id) as inserted_rows
        from applied_task a
        where a.task_id > :after
        order by a.task_id
        limit :limit""";

    private static final String HOLDS_APPLIED_WORK = """
        select exists (select 1 from applied_task)
            or exists (select 1 from task_plan where status = 'APPLIED')""";

    private final NamedParameterJdbcTemplate workJdbc;
    private final TransactionTemplate workTransaction;
    private final SettingRepository settings;

    ApplyRepository(@Qualifier("workJdbc") NamedParameterJdbcTemplate workJdbc,
                    @Qualifier("workTransaction") TransactionTemplate workTransaction,
                    SettingRepository settings) {
        this.workJdbc = workJdbc;
        this.workTransaction = workTransaction;
        this.settings = settings;
    }

    /**
     * Makes this work area serve the real replica or the local one, which APPLY and ROLLBACK do before they
     * change anything.
     *
     * <p>The audit holds update ids of the database APPLY wrote to. On the other database they are other
     * rows, and a rollback there would remove those. So a work area serves one of the two at a time, and
     * changes over only once nothing applied to the earlier one is left here. A work area that does not say
     * where it was applied dates from when the real replica was the only choice.
     */
    void claimFor(boolean realReplica) {
        String target = realReplica ? REPLICA : LOCAL;
        String earlier = settings.find(SettingRepository.APPLY_TARGET).orElse(REPLICA);
        if (!earlier.equals(target) && holdsAppliedWork()) {
            throw new IllegalStateException(
                "This work schema holds the plan and the audit of an APPLY to " + earlier + ", which mean nothing"
                    + " on " + target + ". Undo that one first (ROLLBACK with history-loader.apply.real-replica="
                    + REPLICA.equals(earlier) + ") and run PLAN again, or use another history-loader.work-schema.");
        }
        settings.put(SettingRepository.APPLY_TARGET, target);
    }

    private boolean holdsAppliedWork() {
        return Boolean.TRUE.equals(workJdbc.queryForObject(HOLDS_APPLIED_WORK, Map.of(), Boolean.class));
    }

    /**
     * How many tasks are waiting to be applied: what APPLY has ahead of it, unless it is told to stop sooner.
     */
    int countPlanned() {
        return count(COUNT_PLANNED);
    }

    /**
     * How many tasks the audit lists: what ROLLBACK has ahead of it.
     */
    int countApplied() {
        return count("select count(*) from applied_task");
    }

    private int count(String sql) {
        Integer count = workJdbc.queryForObject(sql, Map.of(), Integer.class);
        return count == null ? 0 : count;
    }

    List<PlannedTask> nextPlanned(String afterTaskId, int limit) {
        return workJdbc.query(PLANNED_TASKS, page(afterTaskId, limit), ApplyRepository::plannedTask);
    }

    List<AppliedTask> nextApplied(String afterTaskId, int limit) {
        return workJdbc.query(APPLIED_TASKS, page(afterTaskId, limit), ApplyRepository::appliedTask);
    }

    /**
     * Records what was changed for a task. Report records are kept from the first time only, so they stay
     * the ones the task had before this tool touched it however often it is applied.
     */
    void recordApplied(String taskId, ApplyResult result) {
        workTransaction.executeWithoutResult(status -> {
            workJdbc.update("""
                insert into applied_task
                  (task_id, seeded, synced, reportable_task_before, task_assignments_before)
                values
                  (:taskId, :seeded, :synced, cast(:reportableTask as jsonb), cast(:taskAssignments as jsonb))
                on conflict (task_id) do update
                  set applied_at = excluded.applied_at,
                      synced     = applied_task.synced or excluded.synced""",
                new MapSqlParameterSource()
                    .addValue(TASK_ID, taskId)
                    .addValue("seeded", result.outcome() == ApplyOutcome.SEEDED)
                    .addValue("synced", result.outcome() == ApplyOutcome.SYNCED)
                    .addValue("reportableTask", result.before().reportableTask(), Types.VARCHAR)
                    .addValue("taskAssignments", result.before().taskAssignments()));
            recordRows(taskId, result.insertedRows(), "INSERT");
            recordRows(taskId, result.triggerRows(), "TRIGGER");
            workJdbc.update("update task_plan set status = 'APPLIED' where task_id = :taskId", Map.of(TASK_ID, taskId));
        });
    }

    private void recordRows(String taskId, List<Long> updateIds, String via) {
        workJdbc.batchUpdate(
            "insert into applied_row (update_id, task_id, via) values (:updateId, :taskId, :via)",
            updateIds.stream()
                .map(updateId -> new MapSqlParameterSource()
                    .addValue("updateId", updateId).addValue(TASK_ID, taskId).addValue("via", via))
                .toArray(SqlParameterSource[]::new));
    }

    /**
     * Leaves a task for the next snapshot, because the primary has changed it since this one.
     */
    void defer(String taskId) {
        workJdbc.update("update task_plan set status = 'DEFERRED', detail = :reason where task_id = :taskId",
                        Map.of(TASK_ID, taskId, "reason", CHANGED_SINCE_SNAPSHOT));
    }

    void recordFailure(String taskId, String step, String message) {
        workJdbc.update("insert into apply_failure (task_id, step, message) values (:taskId, :step, :message)",
                        Map.of(TASK_ID, taskId, "step", step, "message", message));
    }

    /**
     * Removes a task from the audit once it has been rolled back.
     */
    void forget(String taskId) {
        workTransaction.executeWithoutResult(status -> {
            workJdbc.update("delete from applied_row where task_id = :taskId", Map.of(TASK_ID, taskId));
            workJdbc.update("delete from applied_task where task_id = :taskId", Map.of(TASK_ID, taskId));
        });
    }

    private static Map<String, Object> page(String afterTaskId, int limit) {
        return Map.of("after", afterTaskId, "limit", limit);
    }

    private static PlannedTask plannedTask(ResultSet row, int index) throws SQLException {
        return new PlannedTask(
            row.getString("task_id"), row.getBoolean("on_replica"),
            row.getObject("snapshot_time", LocalDateTime.class), row.getString("task_row"),
            new HistoryRows(row.getString("history_rows"), row.getInt("history_row_count")),
            new HistoryRows(row.getString("snapshot_rows"), row.getInt("snapshot_row_count")));
    }

    private static AppliedTask appliedTask(ResultSet row, int index) throws SQLException {
        return new AppliedTask(
            row.getString("task_id"), row.getBoolean("seeded"),
            List.of((Long[]) row.getArray("inserted_rows").getArray()),
            new ReportRecords(row.getString("reportable_task_before"), row.getString("task_assignments_before")));
    }
}
