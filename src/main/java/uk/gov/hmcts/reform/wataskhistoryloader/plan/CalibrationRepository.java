package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.Calibration;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Learns, from intact history, the facts the plan cannot read anywhere else: which user id Task Management
 * itself writes, and how long two routine steps usually take.
 */
@Repository
public class CalibrationRepository {

    private static final String SYSTEM_USERS = """
        select distinct on (update_action) update_action, updated_by
        from (select update_action, updated_by, count(*) as row_count
              from cft_task_db.task_history
              where updated >= :from and updated < :to
                and update_action in ('Configure', 'AutoAssign', 'AddWarning', 'MarkForReconfigure')
                and updated_by is not null
              group by update_action, updated_by) users
        order by update_action, row_count desc""";

    private static final String CREATION_LAG_SECONDS = """
        select extract(epoch from percentile_cont(0.5) within group (order by first_updated - created))
        from (select distinct on (task_id) updated as first_updated, created
              from cft_task_db.task_history
              where created >= :from and created < :to
              order by task_id, updated, update_id) first_rows
        where first_updated >= created""";

    private static final String COMPLETION_LAG_SECONDS = """
        select extract(epoch from percentile_cont(0.5) within group (order by terminated.updated - completed.updated))
        from cft_task_db.task_history terminated
        join cft_task_db.task_history completed
          on completed.task_id = terminated.task_id
         and completed.update_action = 'Complete'
         and completed.updated <= terminated.updated
        where terminated.update_action = 'Terminate'
          and terminated.updated >= :from and terminated.updated < :to""";

    private final NamedParameterJdbcTemplate replicaJdbc;

    public CalibrationRepository(@Qualifier("replicaJdbc") NamedParameterJdbcTemplate replicaJdbc) {
        this.replicaJdbc = replicaJdbc;
    }

    /**
     * Calibrates on the history written in [from, to). A delay that cannot be measured there, because the
     * period holds no such rows, falls back to the given default.
     */
    public Calibration calibrate(LocalDateTime from, LocalDateTime to,
                                 Duration defaultCreationLag, Duration defaultCompletionLag) {
        Map<String, LocalDateTime> window = Map.of("from", from, "to", to);

        Map<String, String> systemUsers = new HashMap<>();
        replicaJdbc.query(SYSTEM_USERS, window,
                          row -> {
                              systemUsers.put(row.getString("update_action"), row.getString("updated_by"));
                          });

        return new Calibration(Map.copyOf(systemUsers),
                               seconds(CREATION_LAG_SECONDS, window, defaultCreationLag),
                               seconds(COMPLETION_LAG_SECONDS, window, defaultCompletionLag));
    }

    private Duration seconds(String sql, Map<String, LocalDateTime> window, Duration fallback) {
        List<Double> measured = replicaJdbc.queryForList(sql, window, Double.class);
        Double value = measured.isEmpty() ? null : measured.getFirst();
        return value == null ? fallback : Duration.ofMillis(Math.round(value * 1000));
    }
}
