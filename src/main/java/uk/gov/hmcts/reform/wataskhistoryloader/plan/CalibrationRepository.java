package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.Calibration;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * Learns, from intact history, what the plan cannot read anywhere else: which user id Task Management itself
 * writes for each of its own actions.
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

    private final NamedParameterJdbcTemplate replicaJdbc;

    public CalibrationRepository(@Qualifier("replicaJdbc") NamedParameterJdbcTemplate replicaJdbc) {
        this.replicaJdbc = replicaJdbc;
    }

    /**
     * Calibrates on the history written in [from, to): for each action, the user who wrote it most often.
     */
    public Calibration calibrate(LocalDateTime from, LocalDateTime to) {
        Map<String, String> systemUsers = new HashMap<>();
        replicaJdbc.query(SYSTEM_USERS, Map.of("from", from, "to", to),
                          row -> {
                              systemUsers.put(row.getString("update_action"), row.getString("updated_by"));
                          });
        return new Calibration(Map.copyOf(systemUsers));
    }
}
