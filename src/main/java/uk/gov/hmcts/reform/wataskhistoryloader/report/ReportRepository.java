package uk.gov.hmcts.reform.wataskhistoryloader.report;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import uk.gov.hmcts.reform.wataskhistoryloader.config.DataSourceConfiguration;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.PlanSettings;
import uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkTableCopier;

import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

import static uk.gov.hmcts.reform.wataskhistoryloader.schema.WorkTableCopier.literal;

/**
 * Read-only summaries of the work database, and the back-test comparison.
 */
@Repository
public class ReportRepository {

    /** Every real row a back-test can be scored against: nothing before the period was hidden from the plan. */
    private static final String REAL_HISTORY = """
        select task_id, update_id, update_action, updated, updated_by, state, assignee
        from cft_task_db.task_history
        where updated >= %s and updated < %s""";

    private static final String COMPARE = """
        with real_rows as (
          select h.task_id, h.update_action, h.updated, h.updated_by, h.state, h.assignee,
                 row_number() over (partition by h.task_id, h.update_action
                                    order by h.updated, h.update_id) as occurrence
          from real_history h
          join task_plan t on t.task_id = h.task_id
          where not t.on_replica or (h.updated >= :gapStart and h.updated < :gapEnd)
        ), rebuilt_rows as (
          select p.task_id, p.update_action, p.updated, p.updated_by, p.state, p.assignee,
                 row_number() over (partition by p.task_id, p.update_action
                                    order by p.updated, p.plan_row_id) as occurrence
          from planned_row p
        ), paired as (
          select update_action,
                 real_rows.updated is not null as is_real,
                 rebuilt_rows.updated is not null as is_rebuilt,
                 abs(extract(epoch from (rebuilt_rows.updated - real_rows.updated))) as time_error_s,
                 real_rows.updated_by is not distinct from rebuilt_rows.updated_by as same_user,
                 real_rows.state is not distinct from rebuilt_rows.state as same_state,
                 coalesce(real_rows.assignee, '') = coalesce(rebuilt_rows.assignee, '') as same_assignee
          from real_rows
          full outer join rebuilt_rows using (task_id, update_action, occurrence)
        )
        insert into backtest_result
          (update_action, real_rows, rebuilt_rows, matched_rows, median_time_error_s, p95_time_error_s,
           same_user_rows, same_state_rows, same_assignee_rows)
        select update_action,
               count(*) filter (where is_real),
               count(*) filter (where is_rebuilt),
               count(*) filter (where is_real and is_rebuilt),
               percentile_cont(0.5) within group (order by time_error_s) filter (where is_real and is_rebuilt),
               percentile_cont(0.95) within group (order by time_error_s) filter (where is_real and is_rebuilt),
               count(*) filter (where is_real and is_rebuilt and same_user),
               count(*) filter (where is_real and is_rebuilt and same_state),
               count(*) filter (where is_real and is_rebuilt and same_assignee)
        from paired
        group by update_action""";

    private final NamedParameterJdbcTemplate workJdbc;
    private final DataSource replica;
    private final WorkTableCopier copier;

    public ReportRepository(@Qualifier("workJdbc") NamedParameterJdbcTemplate workJdbc,
                            @Qualifier(DataSourceConfiguration.REPLICA) DataSource replica,
                            WorkTableCopier copier) {
        this.workJdbc = workJdbc;
        this.replica = replica;
        this.copier = copier;
    }

    public List<Map<String, Object>> tasksByOutcome() {
        return rows("""
            select status, on_replica, sync_task_row as copy_task_row, count(*) as tasks, sum(planned_rows) as rows
            from task_plan group by 1, 2, 3 order by 1, 2, 3""");
    }

    public List<Map<String, Object>> rowsByActionAndConfidence() {
        return rows("""
            select update_action, confidence, source, rule, count(*) as rows
            from planned_row group by 1, 2, 3, 4 order by 1, 2, 3, 4""");
    }

    public List<Map<String, Object>> issues() {
        return rows("""
            select issue, event_kind, count(*) as occurrences, count(distinct task_id) as tasks
            from plan_issue group by 1, 2 order by 3 desc""");
    }

    /**
     * App Insights keeps a sample; item_count says how many real records each kept record stands for.
     */
    public List<Map<String, Object>> telemetryCoverage() {
        return rows("""
            select kind, count(*) as stored, sum(item_count) as estimated_real,
                   round(100.0 * count(*) / nullif(sum(item_count), 0), 1) as stored_percent
            from telemetry_event group by 1 order by 1""");
    }

    public List<Map<String, Object>> applied() {
        return rows("""
            select (select count(*) from applied_task) as tasks,
                   (select count(*) from applied_task where seeded) as tasks_created,
                   (select count(*) from applied_task where synced) as tasks_updated,
                   (select count(*) from applied_row) as history_rows,
                   (select count(*) from apply_failure) as failures""");
    }

    /**
     * Copies the real history of the back-test period from the replica, pairs every rebuilt row with the
     * real row it stands for (same task, same action, same occurrence in time order) and stores how they
     * compare, one line per action.
     */
    public void compareWithRealHistory(PlanSettings settings) {
        copier.replace("real_history", replica,
                       REAL_HISTORY.formatted(literal(settings.gapStart()), literal(settings.asOf())));
        workJdbc.getJdbcOperations().execute("truncate backtest_result");
        workJdbc.update(COMPARE, Map.of("gapStart", settings.gapStart(), "gapEnd", settings.gapEnd()));
    }

    public List<Map<String, Object>> backtestResult() {
        return rows("""
            select update_action, real_rows, rebuilt_rows, matched_rows,
                   round(100.0 * matched_rows / nullif(real_rows, 0), 1) as recovered_percent,
                   round(100.0 * matched_rows / nullif(rebuilt_rows, 0), 1) as correct_percent,
                   round(median_time_error_s::numeric, 3) as median_time_error_s,
                   round(p95_time_error_s::numeric, 3) as p95_time_error_s,
                   round(100.0 * same_user_rows / nullif(matched_rows, 0), 1) as same_user_percent,
                   round(100.0 * same_state_rows / nullif(matched_rows, 0), 1) as same_state_percent,
                   round(100.0 * same_assignee_rows / nullif(matched_rows, 0), 1) as same_assignee_percent
            from backtest_result
            union all
            select 'ALL', sum(real_rows), sum(rebuilt_rows), sum(matched_rows),
                   round(100.0 * sum(matched_rows) / nullif(sum(real_rows), 0), 1),
                   round(100.0 * sum(matched_rows) / nullif(sum(rebuilt_rows), 0), 1),
                   null, null,
                   round(100.0 * sum(same_user_rows) / nullif(sum(matched_rows), 0), 1),
                   round(100.0 * sum(same_state_rows) / nullif(sum(matched_rows), 0), 1),
                   round(100.0 * sum(same_assignee_rows) / nullif(sum(matched_rows), 0), 1)
            from backtest_result
            order by 2 desc""");
    }

    private List<Map<String, Object>> rows(String sql) {
        return workJdbc.queryForList(sql, Map.of());
    }
}
