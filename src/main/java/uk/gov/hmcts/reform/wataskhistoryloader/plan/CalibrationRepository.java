package uk.gov.hmcts.reform.wataskhistoryloader.plan;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import uk.gov.hmcts.reform.wataskhistoryloader.plan.model.Calibration;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * Learns, from intact history, what the plan cannot read anywhere else: the user id Task Management itself
 * writes. Only Task Management's system user writes Configure rows, so they are enough to find it.
 */
@Repository
public class CalibrationRepository {

    private static final String SYSTEM_USER = """
        select updated_by
        from cft_task_db.task_history
        where updated >= :from and updated < :to
          and update_action = 'Configure'
          and updated_by is not null
        group by updated_by
        order by count(*) desc, updated_by
        limit 1""";

    private final NamedParameterJdbcTemplate replicaJdbc;

    public CalibrationRepository(@Qualifier("replicaJdbc") NamedParameterJdbcTemplate replicaJdbc) {
        this.replicaJdbc = replicaJdbc;
    }

    /**
     * Calibrates on the history written in [from, to): the user who wrote the most Configure rows.
     */
    public Calibration calibrate(LocalDateTime from, LocalDateTime to) {
        List<String> users = replicaJdbc.queryForList(SYSTEM_USER, Map.of("from", from, "to", to), String.class);
        return new Calibration(users.isEmpty() ? null : users.getFirst());
    }
}
