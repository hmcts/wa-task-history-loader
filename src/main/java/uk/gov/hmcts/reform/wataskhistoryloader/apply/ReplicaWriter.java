package uk.gov.hmcts.reform.wataskhistoryloader.apply;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.util.function.SingletonSupplier;
import uk.gov.hmcts.reform.wataskhistoryloader.apply.PlannedTask.HistoryRows;
import uk.gov.hmcts.reform.wataskhistoryloader.config.LoaderProperties.RebuildMode;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.SqlIdentifier;

import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The only class that changes replica data, and all it changes is rows of the replica's own cft_task_db
 * tables: it creates nothing there, not a schema, a table or a function. Rows arrive as JSON documents from
 * the work database and the replica turns them into rows of its own tables, so their columns never pass
 * through this code.
 *
 * <p>It writes to the target of the run: the replica, or in a trial the local replica, which holds the same
 * tables and the same rows for the tasks being applied.
 *
 * <p>Both operations run inside the caller's transaction on the target and leave the commit to it.
 */
@Repository
class ReplicaWriter {

    /** The columns task_history has on top of a tasks row. */
    private static final Set<String> HISTORY_ONLY_COLUMNS =
        Set.of("update_id", "updated", "updated_by", "update_action");

    private static final String TASK_ID = "taskId";
    private static final String ROWS = "rows";

    /** True when the replica's row is older than the snapshot of the primary. No row: the replica lacks the task. */
    private static final String LOCK_TASK = """
        select coalesce(last_updated_timestamp < :snapshotTime, true)
        from cft_task_db.tasks where task_id = :taskId for update""";

    private static final String REPORT_RECORDS = """
        select (select to_jsonb(r) from cft_task_db.reportable_task r where r.task_id = :taskId) as reportable_task,
               (select coalesce(jsonb_agg(to_jsonb(a) order by a.assignment_id), '[]')
                from cft_task_db.task_assignments a where a.task_id = :taskId) as task_assignments""";

    /**
     * Each planned row is the replica's row it copies, when it copies one, with the planned values laid over
     * it. A row whose original has gone is left out, which the caller notices from the number inserted.
     */
    private static final String INSERT_HISTORY = """
        insert into cft_task_db.task_history (%1$s)
        select %1$s
        from (select planned.position, coalesce(to_jsonb(base), '{}') || (planned.doc -> 'values') as doc
              from jsonb_array_elements(cast(:rows as jsonb)) with ordinality as planned(doc, position)
              left join cft_task_db.task_history base
                on base.update_id = (planned.doc ->> 'base_update_id')::integer
              where planned.doc ->> 'base_update_id' is null or base.update_id is not null) history_row
        cross join lateral jsonb_populate_record(null::cft_task_db.task_history, history_row.doc) as filled
        order by history_row.position
        returning update_id""";

    private static final String HISTORY_HAS_ANY_OF = """
        select exists (
          select 1
          from jsonb_array_elements(cast(:rows as jsonb)) as planned(doc)
          join cft_task_db.task_history h
            on h.task_id = planned.doc -> 'values' ->> 'task_id'
           and h.updated = (planned.doc -> 'values' ->> 'updated')::timestamp
           and h.update_action = planned.doc -> 'values' ->> 'update_action')""";

    private static final String INSERT_TASK = """
        insert into cft_task_db.tasks (%1$s)
        select %1$s from jsonb_populate_record(null::cft_task_db.tasks, cast(:taskRow as jsonb))""";

    /** Columns the primary's row does not have keep the value the replica has for them. */
    private static final String UPDATE_TASK = """
        update cft_task_db.tasks t
        set (%1$s) = (select %1$s from jsonb_populate_record(t, cast(:taskRow as jsonb)))
        where t.task_id = :taskId""";

    private final NamedParameterJdbcTemplate targetJdbc;
    private final Supplier<Statements> statements = SingletonSupplier.of(this::buildStatements);

    ReplicaWriter(@Qualifier("targetJdbc") NamedParameterJdbcTemplate targetJdbc) {
        this.targetJdbc = targetJdbc;
    }

    private enum ReplicaRow {
        MISSING, BEHIND, CURRENT
    }

    /** The statements that name columns, built once from the columns the replica's tables have. */
    private record Statements(String insertHistory, String insertTask, String updateTask) {
    }

    /**
     * Reads the columns of the replica's tables. APPLY and ROLLBACK ask for this first, so that a replica
     * that cannot be reached, or does not look as expected, stops the run before any task is touched.
     */
    void checkReplica() {
        statements.get();
    }

    /**
     * Restores one task's history and report records.
     */
    ApplyResult apply(PlannedTask task, RebuildMode rebuildMode) {
        String taskId = task.taskId();
        ReplicaRow row = lock(task);
        if ((row != ReplicaRow.MISSING) != task.onReplica()) {
            return ApplyResult.skipped();
        }

        ReportRecords before = reportRecords(taskId);
        if (rebuildMode == RebuildMode.REPLACE) {
            // The report functions keep the first values they see (first assigned, wait time). Values taken
            // from an incomplete history would survive a plain re-run, so the records are built from nothing.
            deleteReportRecords(taskId);
        }

        List<Long> inserted = new ArrayList<>(insertHistory(task.historyRows()));
        List<Long> writtenByTriggers = List.of();
        ApplyOutcome outcome = outcomeFor(task, row);
        if (outcome == ApplyOutcome.INSERTED) {
            if (!task.snapshotRows().isEmpty() && !historyHasAnyOf(task.snapshotRows())) {
                // Replication has moved the replica's row on since the plan was made, so the primary's row
                // of that time is now an ordinary missing history row.
                inserted.addAll(insertHistory(task.snapshotRows()));
            }
            rebuildReportRecords(taskId);
        } else {
            // Copying the tasks row makes the replica's own triggers write the last history row and build
            // the report records, exactly as replication would have.
            long lastBefore = lastUpdateId(taskId);
            if (outcome == ApplyOutcome.SEEDED) {
                targetJdbc.update(statements.get().insertTask(), Map.of("taskRow", task.taskRow()));
            } else {
                targetJdbc.update(statements.get().updateTask(), Map.of(TASK_ID, taskId, "taskRow", task.taskRow()));
            }
            writtenByTriggers = updateIdsAfter(taskId, lastBefore);
        }

        if ((before.hasReportableTask() || outcome == ApplyOutcome.SEEDED) && !hasReportableTask(taskId)) {
            throw new IllegalStateException(
                "the report record could not be rebuilt: the history does not start with a creation row");
        }
        return new ApplyResult(outcome, inserted, writtenByTriggers, before);
    }

    /**
     * Takes one task back to how it was before APPLY first touched it.
     */
    void rollback(AppliedTask applied) {
        String taskId = applied.taskId();
        Map<String, String> task = Map.of(TASK_ID, taskId);
        targetJdbc.queryForList("select 1 from cft_task_db.tasks where task_id = :taskId for update", task);

        if (applied.seeded()) {
            // The replica had nothing for this task. Deleting the row fires the delete triggers, which write
            // one more history row and touch the report records, so those are cleared afterwards.
            targetJdbc.update("delete from cft_task_db.tasks where task_id = :taskId", task);
            targetJdbc.update("delete from cft_task_db.task_history where task_id = :taskId", task);
        } else if (!applied.insertedRows().isEmpty()) {
            // A task row that was brought up to date stays up to date, and so does the history row its
            // update wrote: that row is the real record of the task's current state.
            targetJdbc.update("delete from cft_task_db.task_history where update_id in (:updateIds)",
                               Map.of("updateIds", applied.insertedRows()));
        }

        deleteReportRecords(taskId);
        restoreReportRecords(applied.before());
        if (!applied.seeded()) {
            // Bring the restored records up to date with changes replication delivered since they were saved.
            rebuildReportRecords(taskId);
        }
    }

    /**
     * Replication's apply worker locks a task's row before its triggers write history and report records,
     * so holding the row keeps the two from interleaving on this task.
     */
    private ReplicaRow lock(PlannedTask task) {
        List<Boolean> behind = targetJdbc.queryForList(
            LOCK_TASK, Map.of(TASK_ID, task.taskId(), "snapshotTime", task.snapshotTime()), Boolean.class);
        if (behind.isEmpty()) {
            return ReplicaRow.MISSING;
        }
        return behind.getFirst() ? ReplicaRow.BEHIND : ReplicaRow.CURRENT;
    }

    /**
     * The primary's current row reaches the replica by copying the tasks row where the replica lacks that row
     * or is behind on it, and as an ordinary history row where the replica's row is already as new.
     */
    private static ApplyOutcome outcomeFor(PlannedTask task, ReplicaRow row) {
        if (task.snapshotRows().isEmpty() || row == ReplicaRow.CURRENT) {
            return ApplyOutcome.INSERTED;
        }
        return row == ReplicaRow.MISSING ? ApplyOutcome.SEEDED : ApplyOutcome.SYNCED;
    }

    private List<Long> insertHistory(HistoryRows rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<Long> updateIds = targetJdbc.queryForList(
            statements.get().insertHistory(), Map.of(ROWS, rows.json()), Long.class);
        if (updateIds.size() != rows.count()) {
            throw new IllegalStateException("the history row the plan copies from no longer exists");
        }
        return updateIds;
    }

    private boolean historyHasAnyOf(HistoryRows rows) {
        return Boolean.TRUE.equals(
            targetJdbc.queryForObject(HISTORY_HAS_ANY_OF, Map.of(ROWS, rows.json()), Boolean.class));
    }

    private long lastUpdateId(String taskId) {
        Long last = targetJdbc.queryForObject(
            "select coalesce(max(update_id), 0) from cft_task_db.task_history where task_id = :taskId",
            Map.of(TASK_ID, taskId), Long.class);
        return last == null ? 0 : last;
    }

    private List<Long> updateIdsAfter(String taskId, long updateId) {
        return targetJdbc.queryForList("""
            select update_id from cft_task_db.task_history
            where task_id = :taskId and update_id > :updateId order by update_id""",
            Map.of(TASK_ID, taskId, "updateId", updateId), Long.class);
    }

    private ReportRecords reportRecords(String taskId) {
        return targetJdbc.queryForObject(
            REPORT_RECORDS, Map.of(TASK_ID, taskId),
            (row, index) -> new ReportRecords(row.getString("reportable_task"), row.getString("task_assignments")));
    }

    private boolean hasReportableTask(String taskId) {
        return Boolean.TRUE.equals(targetJdbc.queryForObject(
            "select exists (select 1 from cft_task_db.reportable_task where task_id = :taskId)",
            Map.of(TASK_ID, taskId), Boolean.class));
    }

    private void deleteReportRecords(String taskId) {
        targetJdbc.update("delete from cft_task_db.reportable_task where task_id = :taskId", Map.of(TASK_ID, taskId));
        targetJdbc.update("delete from cft_task_db.task_assignments where task_id = :taskId", Map.of(TASK_ID, taskId));
    }

    private void restoreReportRecords(ReportRecords records) {
        if (records.hasReportableTask()) {
            targetJdbc.update("""
                insert into cft_task_db.reportable_task
                select * from jsonb_populate_record(null::cft_task_db.reportable_task, cast(:row as jsonb))""",
                Map.of("row", records.reportableTask()));
        }
        targetJdbc.update("""
            insert into cft_task_db.task_assignments
            select * from jsonb_populate_recordset(null::cft_task_db.task_assignments, cast(:rows as jsonb))""",
            Map.of(ROWS, records.taskAssignments()));
    }

    /** With the replica's own functions, the ones its triggers call. */
    private void rebuildReportRecords(String taskId) {
        Map<String, String> task = Map.of(TASK_ID, taskId);
        targetJdbc.execute("select cft_task_db.add_reportable_task(:taskId)", task, PreparedStatement::execute);
        targetJdbc.execute("select cft_task_db.add_task_assignments(:taskId)", task, PreparedStatement::execute);
    }

    private Statements buildStatements() {
        List<String> taskColumns = columns("tasks");
        List<String> historyColumns = columns("task_history");
        List<String> unknown = historyColumns.stream()
            .filter(column -> !HISTORY_ONLY_COLUMNS.contains(column) && !taskColumns.contains(column))
            .toList();
        if (!unknown.isEmpty()) {
            throw new IllegalStateException(
                "task_history has columns that tasks does not, so they cannot be copied from a task row: " + unknown);
        }
        return new Statements(
            INSERT_HISTORY.formatted(SqlIdentifier.quoteAll(without(historyColumns, "update_id"))),
            INSERT_TASK.formatted(SqlIdentifier.quoteAll(taskColumns)),
            UPDATE_TASK.formatted(SqlIdentifier.quoteAll(without(taskColumns, "task_id"))));
    }

    private List<String> columns(String table) {
        return targetJdbc.queryForList("""
            select column_name from information_schema.columns
            where table_schema = 'cft_task_db' and table_name = :table
            order by ordinal_position""", Map.of("table", table), String.class);
    }

    private static List<String> without(List<String> columns, String excluded) {
        return columns.stream().filter(column -> !excluded.equals(column)).toList();
    }
}
